"""Exercise batch cleanup when a live operation refuses to clear or an attachment cannot be retained."""
from pathlib import Path
from runpy import run_path
import subprocess
import tempfile
import tomllib

split_sources = run_path(str(Path(__file__).with_name("local-apk-input-test.py")))["split_sources"]
base = Path(__file__).with_name("bundle-ui-issues-test.py")
ns = {"__file__": str(base)}
exec(base.read_text().split('(ROOT / "build").mkdir')[0], ns)
manager = ns["ROOT"] / "app/src/main/java/app/universal/patch/manager"
vm = (manager / "ui/viewmodel/BatchPatcherViewModel.kt").read_text(encoding="utf-8")
screen = (manager / "ui/screen/BatchPatcherScreen.kt").read_text(encoding="utf-8")
activity = (manager / "MainActivity.kt").read_text(encoding="utf-8")
create_queue = activity.split("onBatchQueueClick = {", 1)[1].split("navController.navigate(", 1)[0]
exit_selector = activity.split("val manualEntries by manualBatchQueue.entries", 1)[1].split(
    "onBackClick = {", 1)[1].split("navController.popBackStack()", 1)[0]
# Run the destination's initializer and Attach callback against a retained store.
entry = screen.split("fun BatchPatcherScreen(", 1)[1].split(") {\n", 1)[1].split("    val state by", 1)[0]
entry = entry.replace("BatchPatcherViewModel.", "Screen.")
attach = screen.split("onAttach = {", 1)[1].split("},", 1)[0]
dialog = screen[screen.index("    if (showLoadingOverlay || viewModel.applyingAttachment)"):
                screen.index("    } else if (showStorageDialog && useCustomFilePicker)")]
coordinator = (manager / "domain/batch/BatchPatchCoordinator.kt").read_text(encoding="utf-8")
models = (manager / "domain/batch/BatchPatchModels.kt").read_text(encoding="utf-8")
commit = coordinator[coordinator.index("    suspend fun attachSource("):coordinator.index("    @Synchronized\n    fun installAll(")]
commit = commit.replace("app.universal.patch.manager.ui.model.SelectedApp", "SelectedApp")
policy = models[models.index("internal fun BatchPatchItem.acceptsAttachment("):models.index("internal fun reorderBatchItems(")]
review = vm[vm.index("    private var initialized ="):vm.index("    private val ownedWorkspacePaths")]
review += vm[vm.index("    fun canOpenPlan("):vm.index("    fun ensurePlan(")]
review += vm[vm.index("    fun ensureManualPlan("):vm.index("    private fun attachmentItem(")]
review += vm[vm.index("    private fun resetPlanState()"):vm.index("    private suspend fun copyToWorkspace(uri:")]
review = review.replace("private fun resetPlanState() {", "private fun resetPlanState() { resets++")
requests = models[models.index("enum class BatchPhase"):models.index("internal fun batchResultStore(")]
requests += models[models.index("enum class BatchQueueOrigin"):models.index("data class BatchRunState(")]
requests += models[models.index("internal fun BatchRunState.matchesRequest("):models.index("internal fun BatchRunState.canInstallBatchItem(")]
requests += models[models.index("internal fun matchesBatchResultSession("):models.index("@Serializable\ndata class BatchResultItemSnapshot(")]
requests += vm[vm.index("internal fun handleBatchPlanRequestResult("):vm.index("internal fun isCurrentBatchPluginAction(")]
actions = vm[vm.index("    fun start()"):vm.index("    fun install(key:")]
actions += vm[vm.index("    fun cancelAndLeave("):vm.index("    private fun resetPlanState()")]
picker = vm[vm.index("    private fun attachmentItem("):vm.index("    fun requestLocalSelection(")]
picker += vm[vm.index("    fun onApkPicked("):vm.index("    private fun cancelPluginAction()")]
attachment = vm[vm.index("    private suspend fun copyToWorkspace(uri:"):vm.index("    private fun ownWorkspaceFile(")]
# Keep the original failure and delay controls for non-manual cases only.
attachment = attachment.replace("        if (expectedEntry == null) return !ownsManualQueue", """        if (!ownsManualQueue) {
            queueSave?.pause()
            if (failSave) error("copy failed")
            queued = item
            return true
        }
        if (expectedEntry == null) return !ownsManualQueue""")
queue = (manager / "domain/batch/ManualBatchPatchQueue.kt").read_text(encoding="utf-8")
queue = queue[queue.index("data class ManualBatchPatchEntry("):]
split = ns["ROOT"] / "shared/merger/src/main/java/app/universal/patch/manager/patcher/split"
versions = tomllib.loads((ns["ROOT"] / "gradle/libs.versions.toml").read_text())["versions"]
deps = ns["deps"] + [ns["artifact"]("com.github.MorpheApp", "ARSCLib", versions["arsclib"]["strictly"])]
repository = (manager / "domain/repository/DownloadedAppRepository.kt").read_text(encoding="utf-8")
usage = repository[repository.index("    suspend fun markUsedIfCurrent("):repository.index("    suspend fun getLatest(")]
selector = (manager / "ui/viewmodel/AppSelectorViewModel.kt").read_text(encoding="utf-8")
promotion = selector[selector.index("internal suspend fun File.promoteApprovedInput"):selector.index("class AppSelectorViewModel(")]
ownership = vm[vm.index("    private fun ownWorkspaceFile("):vm.index("    private fun deleteOwnedInput(")]
options = (manager / "domain/repository/PatchOptionInputManager.kt").read_text(encoding="utf-8")
options = options[options.index("internal fun collectStringValues("):]
options = options.replace("internal class PendingPatch", "class PendingPatch").replace(
    "internal data class PendingInputTransfer", "data class PendingInputTransfer")
# Replay result observers against the finished state without starting unrelated request collectors.
finished = vm[vm.index("    init {", vm.index("    private val cleanupScope")) + len("    init {"):
              vm.index("        viewModelScope.launch {\n            coordinator.activityRequests")]
finished = finished.replace("state.collect", "state.take(1).collect")
stock = coordinator[coordinator.index("    private fun stockSourceCandidates("):
                    coordinator.index("    private fun verifiedStandaloneStockCandidates(")]
cleanup = vm[vm.index("    private fun cleanupOwnedWorkspaceFiles()"):vm.index("    private fun canonicalPath(")]
fixture = """
import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import java.util.UUID
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

typealias PatchSelection = Map<Int, Set<String>>
typealias Options = Map<String, String>
class PatchProfilePayload { class SignatureWorkflow }
class DownloadPatchScope
class Filesystem(val uiTempDir: File)
private fun MutableSet<String>.addPayload(payload: PatchProfilePayload) = Unit
""" + options + """
class PatchOptionInputManager {
    fun pendingInputsIn(value: Any?) = emptySet<String>()
    fun pendingInputOwnership() = PendingPatchOptionInputOwnership()
}
""" + queue + """
""" + promotion + """
fun <T> mutableStateOf(initial: T) = kotlin.properties.Delegates.observable(initial) { _, _, _ -> }
class Gate {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    suspend fun pause() { entered.complete(Unit); release.await() }
}
sealed class SelectedApp {
    open val packageName: String = "test.splits"
    data class Local(val file: File, override val packageName: String = "test.splits", val version: String = "",
                     val temporary: Boolean = false, val versionCode: Long = 1L): SelectedApp()
    class Download : SelectedApp()
    class Search : SelectedApp()
}
enum class BatchItemState { READY, NEEDS_APK, SUCCEEDED }
""" + requests + """
fun isUserBatchSelectionAllowed(count: Int) = count >= 2
class BatchPatchItem(val input: SelectedApp?, val state: BatchItemState = BatchItemState.READY,
                     val selection: PatchSelection = mapOf(1 to setOf("patch")), val key: String = "entry#2") {
    var saving = false
    var patchedFile: File? = null
    var repatchSource: File? = null
    val needsSaveBeforeLeaving get() = patchedFile?.isFile == true
    var options: Options = emptyMap()
    val requestOptions get() = options
    val repatchSourcePath get() = repatchSource?.path
    val useMount = false; val preserveOnAttach = true
    val signatureWorkflow = null; val sourceEntryKey = null; val pendingMorpheOptions = null; val downloadScope = null
    val canAttachInput = true; val packageName = input?.packageName ?: "test.splits"
}
data class BatchRunState(val phase: BatchPhase, val items: List<BatchPatchItem>,
                         val requestId: String? = null, val scheduled: Boolean = false,
                         val queueOrigin: BatchQueueOrigin = BatchQueueOrigin.PLANNED,
                         val progress: Float = 0f, val resultBeforeRetry: BatchRunState? = null) {
    val unsavedPatchedItems get() = items.filter(BatchPatchItem::needsSaveBeforeLeaving)
}
fun BatchRunState.canStartBatchPatch() = phase == BatchPhase.PREFLIGHT && items.any { it.state == BatchItemState.READY }
""" + models[models.index("internal fun MutableStateFlow<BatchRunState?>.claimBatchStart()"):
             models.index("internal fun BatchRunState.resultForSaveAndLeave()")] + """
""" + policy + """
class Coordinator {
    var busy = true; fun cancel() {}; fun clear(): Boolean {
        if (busy) return false
        mutableState.value?.unsavedPatchedItems?.forEach { it.patchedFile?.delete() }
        mutableState.value?.items?.forEach { it.repatchSource?.delete() }
        mutableState.value = null
        return true
    }
    internal fun restoreLastResult(key: BatchPlanRequestKey) = false
    fun showUnavailableResult(packages: List<String>, message: String): Nothing = error(message)
    fun planManual(entries: List<ManualBatchPatchEntry>, requestId: String?): Boolean {
        mutableState.value = BatchRunState(BatchPhase.PREFLIGHT,
            entries.map { BatchPatchItem(it.input, selection = it.selection, key = it.key).also { item -> item.options = it.options } },
            requestId, queueOrigin = BatchQueueOrigin.LIVE_MANUAL)
        return true
    }
    val mutableState = MutableStateFlow<BatchRunState?>(null)
    var current: BatchPatchItem?
        get() = mutableState.value?.items?.single()
        set(item) {
            mutableState.value = BatchRunState(if (busy) BatchPhase.RUNNING else BatchPhase.PREFLIGHT, listOfNotNull(item))
        }
    val resolver = this
    var nextState = BatchItemState.READY
    var rejectLocal = false
    var started: BatchPatchItem? = null
    fun start() { mutableState.claimBatchStart()?.let { started = it.items.first() } }
    var resolution: Gate? = null
    suspend fun reattach(target: BatchPatchItem, input: SelectedApp): BatchPatchItem {
        resolution?.let { withContext(Dispatchers.IO) { it.pause() } }
        return if (rejectLocal) BatchPatchItem(null, BatchItemState.NEEDS_APK) else BatchPatchItem(input, nextState)
    }
    var failReconcile = false
    fun reconcileOptionInputs() { check(!failReconcile) { "reconcile failed" } }
""" + commit + """
}
object Log { fun e(tag: String, msg: String, error: Exception) {} }
object R { object string { const val failed_to_load_apk = "failed"; const val cancel = "cancel"
    const val patcher_already_running = "busy"; const val batch_patch_minimum_apps = "minimum"
    const val batch_patch_result_unavailable = "unavailable" } }
class Uri(val file: File)
data class DownloadedApp(val file: File, val packageName: String = "test.splits", val version: String = "1.0") {
    val directory get() = file.parentFile
}
object OpenableColumns { const val DISPLAY_NAME = "name" }
class Cursor(val file: File) : java.io.Closeable {
    fun getColumnIndex(name: String) = 0
    fun moveToFirst() = true
    fun getString(index: Int) = file.name
    override fun close() {}
}
typealias BatchPatcherViewModel = Screen
open class ViewModel { open fun onCleared() {} }
private class Destination {
    private var retained: ViewModel? = null
    @Suppress("UNCHECKED_CAST")
    fun <T : ViewModel> destinationViewModel(create: () -> T): T =
        (retained ?: create().also { retained = it }) as T
    fun compose(viewModel: Screen): (BatchPatchItem) -> Unit {
""" + entry + """
        return { item ->
""" + attach + """
        }
    }
    fun pop() { retained?.onCleared(); retained = null }
}
private fun Screen.requestAttach(key: String) {
    Destination().compose(this)(requireNotNull(coordinator.current).also { check(it.key == key) })
}
class Screen {
    val architectureCheck = this
    var warning: Gate? = null
    var acceptArchitecture = true
    val inspected = mutableListOf<File>()
    suspend fun confirm(file: File): Boolean {
        check(file.isFile)
        inspected += file
        warning?.pause()
        return acceptArchitecture
    }
    val coordinator = Coordinator()
    val state = coordinator.mutableState
    val fs = this; lateinit var uiTempDir: File; val tempDir get() = uiTempDir.resolve("ephemeral").apply { mkdirs() }
    fun restart() {
        tempDir.apply {
""" + (manager / "data/platform/Filesystem.kt").read_text().split(
    '    val tempDir: File = app.getDir("ephemeral", Context.MODE_PRIVATE).apply {', 1)[1].split('    /**', 1)[0] + """
    }
    val pm = PM(); val candidate get() = (owned + released).single()
    val downloadedAppRepository = this
    var lookup: Gate? = null
    suspend fun getApkFileForApp(item: DownloadedApp): File {
        lookup?.pause()
        val source = SharedApkFiles.resolve(item.file)
        if (resolvedSource == null) {
            resolvedSource = source
            guardedLookup = CacheCleanupGuard.isCacheInUse
        }
        return source
    }
    var resolvedSource: File? = null
    var guardedLookup = false
    var guardedCopy = false
    private fun File.inputStream(): InputStream {
        if (this == resolvedSource) guardedCopy = CacheCleanupGuard.isCacheInUse
        return java.io.FileInputStream(this)
    }
    var usageWrites = 0
    var usageWrite: Gate? = null
    var currentDownload: DownloadedApp? = null
    private val dao = this
    suspend fun markUsedIfCurrent(pkg: String, version: String, directory: File): Int {
        val row = currentDownload
        if (row != null && (row.packageName != pkg || row.version != version || row.directory != directory)) return 0
        recordUsage()
        return 1
    }
    suspend fun get(pkg: String, version: String, markUsed: Boolean) {
        check(markUsed)
        recordUsage()
    }
    private suspend fun recordUsage() {
        usageWrites++
        usageWrite?.pause() // Room has committed but the caller has not resumed.
    }
""" + usage + """
    val contentResolver = this
    fun query(uri: Uri, vararg args: Any?) = Cursor(uri.file)
    fun openInputStream(uri: Uri) = uri.file.inputStream()
    var resets = 0; var deletes = 0; var departures = 0
    var attachTarget: String? = "original"
    val viewModelScope = this
    var scope: CoroutineScope? = null
    var work: Job? = null
    fun launch(block: suspend CoroutineScope.() -> Unit) {
        val asyncScope = scope
        if (asyncScope == null) runBlocking(block = block)
        else work = asyncScope.launch(start = CoroutineStart.UNDISPATCHED, block = block)
    }
    var pluginAction: Any? = null
    fun cancelPluginAction() { pluginAction = null }
    """ + review + """
    fun observeFinished() {
""" + finished + """
    }
    fun findOriginalAppFiles(packageName: String, version: String, versionCode: Long) = emptyList<File>()
    fun stockBytes(item: BatchPatchItem) = stockSourceCandidates(item, item.packageName, "1.0", 1L)
        .firstOrNull(File::isFile)?.readBytes()
""" + stock + cleanup.replace("cleanupOwnedWorkspaceFiles() {", "cleanupOwnedWorkspaceFiles() { deletes++") + """
    val app = this; val TAG = "fixture"; var failSave = false
    val messages = mutableListOf<String>()
    fun getString(s: String) = s; fun toast(s: String) { messages += s }
    private val ownedWorkspacePaths = mutableSetOf<String>()
    fun canonicalPath(file: File) = file.canonicalPath
    val owned get() = ownedWorkspacePaths.map(::File)
    val released = mutableListOf<File>()
""" + ownership + """
    fun deleteOwnedFile(file: File) { released += file; ownedWorkspacePaths.remove(canonicalPath(file)); file.delete() }
    fun deleteOwnedInput(input: SelectedApp?, except: File? = null) {
        if (input is SelectedApp.Local && input.file != except) input.file.delete()
    }
    var queueSave: Gate? = null
    var queued: BatchPatchItem? = null
    var beforeQueueCopy: (() -> Unit)? = null
    val manualQueue = ManualBatchPatchQueue(
        { beforeQueueCopy?.invoke(); uiTempDir.resolve("queue") },
        { value -> collectStringValues(value).filterTo(mutableSetOf()) { File(it).isFile } },
        PendingPatchOptionInputOwnership(onRelease = { paths -> paths.forEach { check(File(it).delete()) } })
    )
    suspend fun attach(target: BatchPatchItem, source: SelectedApp) =
        finishAttachment(target, coordinator.attachSource(target, source), null)
    suspend fun finish(old: BatchPatchItem, new: BatchPatchItem?, copied: File) = finishAttachment(old, new, null, copied)
""" + actions + picker + attachment + """
}

private class DialogProbe(val viewModel: Screen) {
    var visible = "selector"
    var cancel: (() -> Unit)? = null
    fun stringResource(id: String) = id
    fun TransparentLoadingDialog(cancelButtonText: String? = null, onCancel: (() -> Unit)? = null) {
        visible = "loading"
        if (cancelButtonText == R.string.cancel) cancel = onCancel
    }
    fun ApkArchitectureDialog(warning: String) { visible = warning }
    fun render(warning: String? = null): DialogProbe {
        val showLoadingOverlay = false
""" + dialog + """
        }
        return this
    }
}

private fun wrapperAttachment() {
    for (route in listOf("file", "uri", "download")) {
        val dir = Files.createTempDirectory("batch-wrapper-").toFile()
        try {
            val source = dir.resolve("source.apk"); bundle(source)
            val original = source.readBytes()
            val s = Screen(); s.uiTempDir = dir; s.coordinator.busy = false
            s.coordinator.current = BatchPatchItem(null)
            fun pick() {
                s.requestAttach(s.coordinator.current!!.key)
                when (route) {
                    "file" -> s.onApkFilePicked(source)
                    "uri" -> s.onApkPicked(Uri(source))
                    else -> s.selectDownloadedApp(DownloadedApp(source))
                }
            }
            val before = s.coordinator.current
            s.acceptArchitecture = false
            pick()
            check(s.inspected.single().extension == "apks")
            check(s.usageWrites == 0) { "Rejected $route changed download history" }
            check(s.coordinator.current === before && s.queued == null && s.messages.isEmpty())
            check(s.owned.isEmpty() && dir.listFiles()!!.filter { it != s.tempDir } == listOf(source) && s.tempDir.listFiles()!!.isEmpty())
            check(source.readBytes().contentEquals(original))
            s.acceptArchitecture = true
            pick()
            val accepted = requireNotNull(s.queued)
            val input = accepted.input as SelectedApp.Local
            check(s.coordinator.current === accepted && s.messages.isEmpty())
            check(s.inspected.size == 2 && !s.inspected.last().exists())
            s.restart()
            check(input.file.parentFile == s.uiTempDir)
            check(s.usageWrites == if (route == "download") 1 else 0)
            check(input.file == s.owned.single() && input.file.extension == "apks")
            check(input.file.readBytes().contentEquals(original) && input.packageName == "test.splits")
            if (route == "download") check(input.version == "1.0")
            // A different outer app must not be silently replaced with its matching payload.
            s.pm.outer = PackageInfo("other.app"); pick()
            check(s.messages == listOf("failed"))
            s.pm.outer = null; s.coordinator.rejectLocal = true; pick()
            check(s.coordinator.current === accepted && s.queued === accepted)
            s.coordinator.rejectLocal = false; s.failSave = true; pick()
            check(s.messages == listOf("failed", "failed", "failed"))
            check(s.coordinator.current === accepted && s.queued === accepted && s.owned.single() == input.file)
            check(dir.listFiles()!!.filter { it != s.tempDir }.toSet() == setOf(source, input.file))
            check(source.readBytes().contentEquals(original) && input.file.readBytes().contentEquals(original))
        } finally { dir.deleteRecursively() }
    }
}

private fun withBatchPicker(truncated: Boolean, verify: (Screen, BatchPatchItem, () -> Unit) -> Unit) {
    for (viaUri in listOf(false, true)) {
        val dir = Files.createTempDirectory("batch-picker-").toFile()
        try {
            val source = dir.resolve("source.apks")
            val config = apk("config.en")
            bundle(source, root = null, config = if (truncated) config.copyOf(8) else config)
            val original = source.readBytes()
            val previous = dir.resolve("old.apk").apply { writeText("previous") }
            val old = BatchPatchItem(SelectedApp.Local(previous))
            val s = Screen(); s.uiTempDir = dir; s.coordinator.busy = false
            s.coordinator.current = old; s.queued = old; s.requestAttach(old.key)
            verify(s, old) {
                if (viaUri) s.onApkPicked(Uri(source)) else s.onApkFilePicked(source)
            }
            val copy = s.candidate
            check(copy != source && copy != previous && copy.extension == "apks")
            check(source.readBytes().contentEquals(original) && previous.readText() == "previous")
        } finally { dir.deleteRecursively() }
    }
}

private fun truncatedSplitPreservesBatchInput() = withBatchPicker(truncated = true) { s, old, pick ->
    pick()
    val copy = s.candidate
    check(s.coordinator.current === old && s.queued === old)
    check(s.messages == listOf(R.string.failed_to_load_apk))
    check(s.released == listOf(copy) && !copy.exists() && s.owned.isEmpty())
}

private fun cancelledInspectionReleasesCopyWithoutToast() = withBatchPicker(truncated = false) { s, old, pick ->
    s.pm.cancelInspection = true
    check(runCatching { pick() }.exceptionOrNull() is CancellationException)
    val copy = s.candidate
    check(s.coordinator.current === old && s.queued === old && s.messages.isEmpty())
    check(s.released == listOf(copy) && !copy.exists() && s.owned.isEmpty())
}

private fun reconciliationFailureKeepsPublishedApk() = withBatchPicker(truncated = false) { s, _, pick ->
    s.coordinator.failReconcile = true
    pick()
    val copy = s.candidate
    check((s.coordinator.current?.input as? SelectedApp.Local)?.file == copy)
    check(s.messages == listOf(R.string.failed_to_load_apk))
    check(s.released.isEmpty() && copy in s.owned && copy.isFile)
}

private suspend fun replacementBlocksStartUntilQueueSaved() = withTimeout(10000) {
    for (rollback in listOf(false, true)) {
        val dir = Files.createTempDirectory("batch-replacement-").toFile()
        val resolve = Gate(); val save = Gate()
        try {
            val source = dir.resolve("source.apk"); bundle(source)
            val previous = dir.resolve("previous.apk"); bundle(previous)
            val old = BatchPatchItem(SelectedApp.Local(previous))
            val s = Screen(); s.scope = this; s.uiTempDir = dir; s.failSave = rollback
            val coordinator = s.coordinator
            coordinator.busy = false; coordinator.current = old; s.queued = old
            coordinator.resolution = resolve; s.queueSave = save
            val entry = Destination()
            entry.compose(s)(old); s.onApkFilePicked(source)
            val pick = requireNotNull(s.work)
            fun attemptActions(stage: String) {
                check(s.applyingAttachment && s.attachTarget == old.key)
                val dialog = DialogProbe(s).render()
                check(dialog.visible == "loading" && dialog.cancel == null)
                s.selectDownloadedApp(DownloadedApp(source))
                check(s.work === pick && s.usageWrites == 0)
                s.start()
                check(coordinator.started == null) { "Start claimed a row during $stage" }
                s.dismissAttachSelector(); s.clear(); s.leave { s.departures++ }
                check(pick.isActive && s.deletes == 0 && s.resets == 0 && s.departures == 0)
                check(previous.isFile && s.owned.single().isFile && s.queued === old)
            }
            resolve.entered.await()
            check(coordinator.current === old)
            entry.pop()
            attemptActions("source resolution")
            resolve.release.complete(Unit); save.entered.await()
            val replacement = requireNotNull(coordinator.current)
            check(replacement !== old)
            attemptActions("manual queue sync")
            save.release.complete(Unit); pick.join()
            check(!pick.isCancelled && !s.applyingAttachment && s.attachTarget == null && source.isFile)
            val expected = if (rollback) old else replacement
            check(s.queued === expected && coordinator.current === expected)
            check(previous.exists() == rollback && s.owned.isEmpty() == rollback)
            check((expected.input as SelectedApp.Local).file.isFile)
            s.start(); check(coordinator.started === expected)
        } finally {
            resolve.release.complete(Unit); save.release.complete(Unit); dir.deleteRecursively()
        }
    }
}

private suspend fun dismissBeforeReplacementKeepsReadyInput() = withTimeout(10000) {
    val dir = Files.createTempDirectory("batch-dismiss-").toFile()
    val warning = Gate()
    try {
        val source = dir.resolve("source.apk"); bundle(source)
        val previous = dir.resolve("previous.apk"); bundle(previous)
        val old = BatchPatchItem(SelectedApp.Local(previous))
        val s = Screen(); s.scope = this; s.uiTempDir = dir; s.warning = warning
        s.coordinator.busy = false; s.coordinator.current = old; s.queued = old
        s.requestAttach(old.key); s.selectDownloadedApp(DownloadedApp(source))
        val pick = requireNotNull(s.work)
        warning.entered.await()
        check(!s.applyingAttachment)
        check(DialogProbe(s).render("warning").visible == "warning")
        s.start(); check(s.coordinator.started == null)
        s.dismissAttachSelector(); pick.join()
        check(pick.isCancelled && s.attachTarget == null && s.messages.isEmpty())
        check(s.queued === old && s.usageWrites == 0 && s.owned.isEmpty())
        check(dir.listFiles()!!.filter { it != s.tempDir }.toSet() == setOf(source, previous))
        s.start(); check(s.coordinator.started === old)
    } finally { warning.release.complete(Unit); dir.deleteRecursively() }
}

private fun popBeforePickerResult() {
    val s = Screen(); s.coordinator.busy = false
    val old = BatchPatchItem(null); s.coordinator.current = old
    val entry = Destination(); entry.compose(s)(old)
    entry.pop()
    s.onApkPicked(Uri(File("late.apk")))
    check(s.attachTarget == null && s.messages.isEmpty()) { "Popped selector accepted a late pick" }
    val next = Destination(); next.compose(s)(old)
    val plugin = Any(); s.pluginAction = plugin
    next.pop()
    check(s.pluginAction === plugin && s.attachTarget == old.key)
}

private suspend fun popDuringArchitectureWarning(clear: Boolean) = withTimeout(10000) {
    val dir = Files.createTempDirectory("batch-pop-").toFile()
    val warning = Gate()
    try {
        val source = dir.resolve("source.apk"); bundle(source)
        val previous = dir.resolve("previous.apk"); bundle(previous)
        val old = BatchPatchItem(SelectedApp.Local(previous))
        val s = Screen(); s.scope = this; s.uiTempDir = dir; s.warning = warning
        s.coordinator.busy = false; s.coordinator.current = old; s.queued = old
        val stale = Destination(); stale.compose(s)(old)
        val entry = Destination(); entry.compose(s)(old)
        s.selectDownloadedApp(DownloadedApp(source))
        val pick = requireNotNull(s.work)
        warning.entered.await()
        val staged = s.inspected.single()
        stale.pop()
        entry.compose(s) // Configuration change retains the back stack entry.
        s.start(); s.clear()
        check(pick.isActive && staged.isFile && s.inspectingAttachment && s.attachTarget == old.key)
        check(s.coordinator.started == null && s.resets == 0)
        entry.pop()
        check(pick.isCancelled) { "Popping the batch destination left ABI approval pending" }
        pick.join(); warning.release.complete(Unit)
        check(!staged.exists() && s.owned.isEmpty() && !s.inspectingAttachment && s.attachTarget == null)
        check(s.usageWrites == 0 && s.messages.isEmpty() && s.coordinator.current === old && s.queued === old)
        check(previous.isFile && source.isFile)
        if (clear) { s.clear(); check(s.resets == 1 && s.deletes == 1) }
        else { s.start(); check(s.coordinator.started === old) }
    } finally { warning.release.complete(Unit); dir.deleteRecursively() }
}

private suspend fun restartWhileApprovingWrappedSplit() = withTimeout(10000) {
    val dir = Files.createTempDirectory("batch-interrupt-").toFile()
    val warning = Gate()
    try {
        val source = dir.resolve("source.apk"); bundle(source)
        val previous = dir.resolve("previous.apk").apply { writeText("old") }
        val old = BatchPatchItem(SelectedApp.Local(previous))
        val s = Screen(); s.scope = this; s.uiTempDir = dir; s.warning = warning
        s.coordinator.busy = false; s.coordinator.current = old; s.queued = old
        s.requestAttach(old.key); s.onApkPicked(Uri(source))
        val attempt = requireNotNull(s.work)
        warning.entered.await()
        val pending = s.inspected.single()
        check(pending.extension == "apks" && pending.readBytes().contentEquals(source.readBytes()))
        // Do not dismiss the warning or cancel the coroutine before checking the disk.
        s.restart()
        check(!pending.exists()) { "unapproved split survived restart: $pending" }
        check(s.queued === old && previous.readText() == "old" && source.isFile)
        attempt.cancelAndJoin()
    } finally { dir.deleteRecursively() }
}

private suspend fun inspectionBlocksSecondPickAndAllowsCancel() = withTimeout(10000) {
    val dir = Files.createTempDirectory("batch-inspect-").toFile()
    val lookup = Gate()
    try {
        val first = dir.resolve("first.apk"); bundle(first)
        val second = dir.resolve("second.apk"); bundle(second)
        val old = BatchPatchItem(null)
        val s = Screen(); s.scope = this; s.uiTempDir = dir; s.lookup = lookup
        s.coordinator.busy = false; s.coordinator.current = old; s.queued = old
        s.requestAttach(old.key)
        check(DialogProbe(s).render().visible == "selector")
        s.selectDownloadedApp(DownloadedApp(first))
        val pick = requireNotNull(s.work)
        lookup.entered.await()
        val dialog = DialogProbe(s).render()
        check(dialog.visible == "loading") { "Selector still interactive while resolving picked APK" }
        // A callback already queued before the selector disappeared must not start another copy.
        s.onApkFilePicked(second); s.start()
        check(s.work === pick && s.coordinator.started == null && s.inspected.isEmpty())
        requireNotNull(dialog.cancel).invoke(); pick.join()
        check(pick.isCancelled && s.attachTarget == null && s.usageWrites == 0 && s.messages.isEmpty())
        check(s.coordinator.current === old && s.queued === old && s.owned.isEmpty())
        check(dir.listFiles()!!.filter { it != s.tempDir }.toSet() == setOf(first, second))
        s.requestAttach(old.key)
        check(DialogProbe(s).render().visible == "selector")
        s.onApkFilePicked(second); requireNotNull(s.work).join()
        check(s.queued !== old && s.coordinator.current === s.queued && s.usageWrites == 0)
        check(!s.inspected.single().exists() && s.owned.single().isFile)
    } finally { lookup.release.complete(Unit); dir.deleteRecursively() }
}

private suspend fun committedUsageBlocksDismissAndStart() = withTimeout(10000) {
    val dir = Files.createTempDirectory("batch-usage-").toFile()
    val write = Gate()
    try {
        val source = dir.resolve("source.apk"); bundle(source)
        val previous = dir.resolve("previous.apk"); bundle(previous)
        val old = BatchPatchItem(SelectedApp.Local(previous))
        val s = Screen(); s.scope = this; s.uiTempDir = dir; s.usageWrite = write
        s.coordinator.busy = false; s.coordinator.current = old; s.queued = old
        s.requestAttach(old.key); s.selectDownloadedApp(DownloadedApp(source))
        val pick = requireNotNull(s.work)
        write.entered.await()
        val copy = s.owned.single()
        check(!s.inspected.single().exists() && copy.parentFile == s.uiTempDir && s.usageWrites == 1)
        val dialog = DialogProbe(s).render()
        s.dismissAttachSelector(); s.start(); s.onApkFilePicked(source)
        check(pick.isActive && s.work === pick && s.attachTarget == old.key) {
            "Dismiss cancelled attachment after download usage committed"
        }
        check(s.applyingAttachment && !s.inspectingAttachment && dialog.visible == "loading" && dialog.cancel == null)
        check(s.coordinator.started == null && s.coordinator.current === old && s.queued === old)
        check(previous.isFile && copy.isFile)
        write.release.complete(Unit); pick.join()
        check(!pick.isCancelled && s.attachTarget == null && !s.applyingAttachment && !s.inspectingAttachment)
        val replacement = requireNotNull(s.queued)
        check(s.coordinator.current === replacement && (replacement.input as SelectedApp.Local).file == copy)
        check(!previous.exists() && source.isFile && copy.isFile && s.owned.single() == copy)
        check(s.usageWrites == 1 && s.messages.isEmpty())
        s.start(); check(s.coordinator.started === replacement)
    } finally { write.release.complete(Unit); dir.deleteRecursively() }
}

private suspend fun savedDownloadDuringApproval(mode: String) = withTimeout(10000) {
    val dir = Files.createTempDirectory("batch-saved-").toFile()
    val warning = Gate()
    try {
        val downloads = dir.resolve("downloads")
        val owner = downloads.resolve("original").apply { mkdirs() }.resolve("base.apk")
        val bytes = apk(); owner.writeBytes(bytes)
        val previous = dir.resolve("previous.apk").apply { writeBytes(bytes) }
        val old = BatchPatchItem(SelectedApp.Local(previous))
        val s = Screen(); s.scope = this; s.warning = warning
        s.uiTempDir = dir.resolve("workspace").apply { mkdir() }
        s.pm.outer = PackageInfo("test.splits", "1.0")
        s.coordinator.busy = false; s.coordinator.current = old; s.queued = old
        val download = DownloadedApp(owner); s.currentDownload = download
        s.requestAttach(old.key); s.selectDownloadedApp(download)
        val pick = requireNotNull(s.work)
        warning.entered.await()
        val inspected = s.inspected.single()
        check(inspected.readBytes().contentEquals(bytes) && s.usageWrites == 0)
        check(!CacheCleanupGuard.isCacheInUse && s.inspectingAttachment)
        check(inspected.parentFile == s.tempDir)
        val identity = Files.createLink(dir.resolve("identity").toPath(), inspected.toPath())
        when (mode) {
            "replacement" -> {
                // Leave identical old bytes readable. Only the directory distinguishes these rows.
                val other = downloads.resolve("new").apply { mkdir() }.resolve(owner.name)
                s.currentDownload = download.copy(file = owner.copyTo(other))
            }
            "changed" -> owner.writeBytes(bytes.clone().apply { this[lastIndex] = 1 })
            "dedup" -> {
                checkNotNull(CacheCleanupGuard.runIfIdle { SharedApkFiles.deduplicate(emptyList(), downloads) })
                check(SharedApkFiles.resolve(owner) != owner)
            }
        }
        warning.release.complete(Unit); pick.join()
        check(!CacheCleanupGuard.isCacheInUse && !s.applyingAttachment && !s.inspectingAttachment)
        if (mode == "replacement" || mode == "changed") {
            check(s.usageWrites == 0 && s.coordinator.current === old && s.queued === old) { "Approved stale $mode" }
            check(s.messages == listOf("failed") && previous.isFile && owner.isFile)
            check(s.owned.isEmpty() && s.uiTempDir.walk().none { it.isFile })
            s.start(); check(s.coordinator.started === old)
        } else {
            check(s.usageWrites == 1 && s.messages.isEmpty())
            val accepted = requireNotNull(s.queued)
            val retained = (accepted.input as SelectedApp.Local).file
            s.restart()
            check(!inspected.exists() && accepted === s.coordinator.current && !previous.exists())
            check(Files.isSameFile(identity, retained.toPath())) { "approved bytes recopied" }
            if (mode == "retained") check(owner.delete())
            check(retained.isFile && retained.readBytes().contentEquals(bytes)) { "Approved bytes lost after $mode" }
            check(retained == s.owned.single() && retained.parentFile == s.uiTempDir)
            check(s.guardedLookup && s.guardedCopy) { "Download lookup or copy raced cleanup" }
            s.start(); check(s.coordinator.started === accepted)
        }
    } finally { warning.release.complete(Unit); dir.deleteRecursively() }
}

private suspend fun pooledManualAttachment() = withTimeout(10000) {
    val dir = Files.createTempDirectory("batch-reference-").toFile()
    val warning = Gate()
    try {
        val source = dir.resolve("wrapped.apks"); bundle(source, root = manifest("wrapper"))
        val downloads = dir.resolve("downloads").apply { mkdir() }
        val owner = downloads.resolve("picked.apk")
        SharedApkFiles.copy(source, owner, listOf(downloads))
        val blob = SharedApkFiles.resolve(owner)
        val s = Screen(); s.scope = this; s.uiTempDir = dir; s.warning = warning
        s.pm.outer = PackageInfo("test.splits")
        s.coordinator.busy = false; s.coordinator.current = BatchPatchItem(null)
        s.requestAttach(s.coordinator.current!!.key); s.onApkFilePicked(owner)
        val attempt = requireNotNull(s.work)
        warning.entered.await()
        check(owner.delete())
        checkNotNull(CacheCleanupGuard.runIfIdle { SharedApkFiles.deduplicate(emptyList(), downloads) })
        check(!blob.exists())
        check(s.inspected.single().readBytes().contentEquals(source.readBytes())) { "batch inspected a disposable reference" }
        warning.release.complete(Unit); attempt.join(); s.restart()
        val input = (s.queued!!.input as SelectedApp.Local).file
        check(input.extension == "apks" && input.readBytes().contentEquals(source.readBytes()))
        check(s.usageWrites == 0 && s.resolvedSource == null)
    } finally { warning.release.complete(Unit); dir.deleteRecursively() }
}

private suspend fun manualQueueDuringCommit(stage: String) = withTimeout(10000) {
    val dir = Files.createTempDirectory("batch-queue-").toFile()
    val gate = Gate(); val releaseCopy = CountDownLatch(1)
    try {
        val source = dir.resolve("source.apk")
        if (stage == "stock") source.writeBytes(apk()) else bundle(source)
        val previous = dir.resolve("previous.apk").apply { writeText("previous") }
        val old = BatchPatchItem(SelectedApp.Local(previous))
        val s = Screen(); s.scope = this; s.uiTempDir = dir
        s.coordinator.busy = false
        if (stage == "stock") s.pm.outer = PackageInfo("test.splits", "1.0")
        val queue = s.manualQueue
        suspend fun submit(file: File) {
            queue.upsert(SelectedApp.Local(file, temporary = true), old.selection, emptyMap(), false, key = old.key)
        }
        submit(previous)
        queue.upsert(SelectedApp.Search(), mapOf(2 to setOf("other")), emptyMap(), false, key = "other")
        s.ensureManualPlan(listOf("test.splits"), requestId = "commit")
        s.state.value = s.state.value!!.copy(items = listOf(old))
        when (stage) {
            "usage", "reuse" -> s.usageWrite = gate
            "resolve", "retain", "stock" -> s.coordinator.resolution = gate
            "copy", "remove" -> s.beforeQueueCopy = {
                gate.entered.complete(Unit)
                check(releaseCopy.await(8, TimeUnit.SECONDS))
            }
        }
        val entry = Destination(); entry.compose(s)(old); s.selectDownloadedApp(DownloadedApp(source))
        val pick = requireNotNull(s.work)
        gate.entered.await()
        if (stage != "retain" && stage != "stock") {
            check(s.applyingAttachment && s.usageWrites == 1 && s.owned.single().isFile)
            entry.pop()
            check(pick.isActive)
            s.beforeQueueCopy = null
            if (stage == "remove") queue.remove(old.key) else queue.clear()
            if (stage != "usage") submit(dir.resolve("new.apk").apply { writeText("new") })
            if (stage == "reuse") {
                queue.upsert(SelectedApp.Search(), mapOf(2 to setOf("other")), emptyMap(), false, key = "other")
                val names = listOf("test.splits", "test.splits")
                val id = s.requestIdForPlan(names, manualQueue = true)
                check(!s.canOpenPlan(names, manualQueue = true, requestId = id))
                check(s.messages.remove("busy") && s.resets == 0 && s.deletes == 0 && pick.isActive)
            }
        }
        val before = queue.snapshot().singleOrNull { it.key == old.key }
        gate.release.complete(Unit); releaseCopy.countDown(); pick.join()
        check(!s.applyingAttachment && !pick.isCancelled && source.isFile && s.usageWrites == 1)
        val after = queue.snapshot().singleOrNull { it.key == old.key }
        val queuedFile = (after?.input as? SelectedApp.Local)?.file
        if (stage == "retain" || stage == "stock") {
            val accepted = (s.coordinator.current!!.input as SelectedApp.Local).file
            check(accepted == s.owned.single() && accepted != queuedFile && !previous.exists())
            check(queuedFile!!.readBytes().contentEquals(source.readBytes()))
            s.start(); check(s.coordinator.started === s.coordinator.current)
            if (stage == "stock") {
                val bytes = source.readBytes()
                check(source.delete())
                queue.clear()
                val result = BatchPatchItem(s.coordinator.started!!.input, BatchItemState.SUCCEEDED)
                s.state.value = s.state.value!!.copy(phase = BatchPhase.FINISHED, items = listOf(result))
                s.scope = null
                s.observeFinished()
                check(s.stockBytes(result)?.contentEquals(bytes) == true) { "Root Mount lost the approved APK" }
                s.leave { s.departures++ }
                check(s.departures == 1 && !accepted.exists() && !queuedFile.exists() && s.owned.isEmpty())
                return@withTimeout
            }
        } else {
            check(s.messages.isEmpty())
            check(after === before) { "stale attachment replaced the queue during $stage" }
            check(s.coordinator.current === old && previous.readText() == "previous") { "missing rollback during $stage" }
            check(s.owned.isEmpty() && !s.released.single().exists())
            if (stage != "usage") check(queuedFile!!.readText() == "new")
        }
        check(dir.resolve("queue").listFiles()!!.toList() == listOfNotNull(queuedFile))
    } finally { gate.release.complete(Unit); releaseCopy.countDown(); dir.deleteRecursively() }
}

private fun backFromReview(viewModel: Screen): Boolean {
    val state = viewModel.state.value
    val phase = state?.phase
    val isActive = false
    var showCancelConfirmation = false
    var showSaveBeforeLeaving = false
    val onBackClick: () -> Unit = { viewModel.departures++ }
""" + screen[screen.index("    val requestBack = {"):screen.index("    InterceptBackHandler(onBack = requestBack)")] + """
    requestBack()
    return showSaveBeforeLeaving
}

private fun clearFromActivity(manualBatchQueue: ManualBatchPatchQueue, dashboard: Boolean) {
    val args = object { val batchQueue = true }
    if (dashboard) {
""" + create_queue.strip() + """
    } else {
""" + exit_selector.strip() + """
    }
}

private suspend fun manualReviewAfterPop(mode: String) {
    val dir = Files.createTempDirectory("batch-review-").toFile()
    try {
        val s = Screen(); s.uiTempDir = dir; s.coordinator.busy = false; s.attachTarget = null
        val queue = s.manualQueue
        val packages = listOf("test.splits", "other.app")
        suspend fun enqueue(label: String) {
            for (pkg in packages) {
                val file = dir.resolve("$label-$pkg.apk").apply { writeText(label) }
                check(queue.upsert(SelectedApp.Local(file, pkg, temporary = true),
                    mapOf(1 to setOf(label)), if (mode.startsWith("running-option")) {
                        val option = dir.resolve("$label-$pkg.bin").apply { writeText("option-$label-$pkg") }
                        mapOf("file" to option.absolutePath)
                    } else emptyMap(), false))
                check(file.delete()) // The picker or saved download no longer owns a usable source.
            }
        }
        fun review(): String {
            val id = s.requestIdForPlan(packages, manualQueue = true)
            check(s.canOpenPlan(packages, manualQueue = true, requestId = id)) { "review refused" }
            s.ensureManualPlan(packages, requestId = id)
            return id
        }
        enqueue("old")
        val firstId = review()
        val old = s.state.value!!.items.first()
        val running = mode.startsWith("running-")
        if (running) {
            s.start()
            check(s.coordinator.started === old && s.state.value!!.phase == BatchPhase.RUNNING)
            s.coordinator.busy = true
        }
        val destination = Destination(); destination.compose(s); destination.pop()
        if (mode == "unchanged") {
            queue.updateConfiguration(old.key, mapOf(1 to setOf("edited")), emptyMap(), true, null)
            val edited = BatchPatchItem(old.input, selection = queue.snapshot().first().selection, key = old.key)
            s.state.value = s.state.value!!.copy(items = listOf(edited, s.state.value!!.items.last()))
            check(review() == firstId && s.state.value!!.items.first() === edited && s.resets == 0)
            s.start(); check(s.coordinator.started === edited)
            return
        }
        val output = dir.resolve("sibling.apk")
        val repatch = dir.resolve("repatch.apk")
        if (running) {
            val later = (s.state.value!!.items.last().input as SelectedApp.Local).file
            when (mode) {
                "running-upsert", "running-option-reuse" -> enqueue("replacement")
                "running-remove" -> queue.remove(packages.last())
                else -> clearFromActivity(queue, dashboard = mode == "running-dashboard")
            }
            if (mode == "running-dashboard" || mode == "running-back") check(queue.snapshot().isEmpty())
            enqueue("new")
            val replacement = queue.snapshot()
            check(review() == firstId && s.state.value!!.items.first() === old && s.resets == 0)
            s.clear() // Busy coordinator refuses cleanup.
            val bytes = runCatching { later.inputStream().use { it.readBytes() } }.getOrNull()
            check(bytes?.decodeToString() == "old") { "later worker lost approved bytes: $bytes" }
            val option = s.state.value!!.items.last().options["file"]?.let(::File)
            if (mode.startsWith("running-option")) {
                check(option != null && option.isFile && option.inputStream().use { it.readBytes() }.decodeToString() ==
                    "option-old-other.app") { "later worker lost its option input" }
            }
            s.coordinator.busy = false
            s.state.value = s.state.value!!.copy(phase = BatchPhase.FINISHED)
            s.leave { s.departures++ }
            if (option != null) {
                check(!option.exists()) { "old option leaked" }
                check(File(replacement.last().options.getValue("file")).readText() == "option-new-other.app")
            }
            check(!later.exists() && !(old.input as SelectedApp.Local).file.exists())
            check(s.departures == 1 && queue.snapshot() == replacement)
            check(replacement.all { (it.input as SelectedApp.Local).file.readText() == "new" })
            check(review() != firstId)
            s.start()
            check((s.state.value!!.items.last().input as SelectedApp.Local).file.readText() == "new")
            return
        }
        if (mode == "scheduled") {
            old.patchedFile = output.apply { writeText("automatic") }
            s.state.value = s.state.value!!.copy(phase = BatchPhase.FINISHED,
                scheduled = true, queueOrigin = BatchQueueOrigin.PLANNED)
            check(review() != firstId && s.state.value!!.phase == BatchPhase.PREFLIGHT && s.resets == 1)
            return
        }
        val finishedResult = mode.startsWith("finished-")
        val protected = finishedResult || mode.startsWith("retry-") || mode.startsWith("unsaved-")
        if (protected) {
            val sibling = s.state.value!!.items.last()
            sibling.repatchSource = repatch.apply { writeText("source") }
            if (!mode.startsWith("retry-saved")) sibling.patchedFile = output.apply { writeText("patched") }
            if (finishedResult) s.state.value = s.state.value!!.copy(phase = BatchPhase.FINISHED,
                queueOrigin = if (mode.startsWith("finished-planned")) BatchQueueOrigin.PLANNED
                    else BatchQueueOrigin.LIVE_MANUAL)
            if (mode.startsWith("retry-")) {
                val finished = s.state.value!!.copy(phase = BatchPhase.FINISHED)
                s.state.value = finished.copy(phase = BatchPhase.PREFLIGHT, resultBeforeRetry = finished)
                if (mode == "retry-current") {
                    check(review() == firstId)
                    s.start(); check(s.coordinator.started === old)
                    return
                }
            }
        }
        if (mode != "finished-current") {
            clearFromActivity(queue, dashboard = mode.endsWith("open"))
            enqueue("new")
        }
        if (mode != "finished-current") check(!(old.input as SelectedApp.Local).file.exists())
        val fresh = queue.snapshot()
        if (protected) {
            val before = s.state.value!!
            val id = s.requestIdForPlan(packages, manualQueue = true)
            val unsaved = output.isFile
            fun intact() {
                check(repatch.isFile && repatch.readText() == "source" &&
                    (!unsaved || output.isFile && output.readText() == "patched")) {
                    "implicit clear: apk=${output.exists()} repatch=${repatch.exists()}"
                }
                check(s.state.value === before && s.resets == 0 && s.deletes == 0)
            }
            if (mode.endsWith("open")) {
                check(s.canOpenPlan(packages, manualQueue = true, requestId = id)) { "cannot return to resolve result" }
                intact()
            }
            s.ensureManualPlan(packages, requestId = id)
            intact()
            s.ensureManualPlan(packages, requestId = firstId, startImmediately = true)
            s.start(); Destination().compose(s)(old)
            check(s.coordinator.started == null && s.attachTarget == null)
            intact()
            check(backFromReview(s) == unsaved)
            if (unsaved) {
                intact()
                if (mode == "finished-save" || mode == "finished-planned-save-open") {
                    val saved = output.copyTo(dir.resolve("saved.apk"))
                    check(output.delete())
                    s.leave { s.departures++ }
                    check(saved.readText() == "patched")
                } else s.leave { s.departures++ } // Confirm Leave in the save dialog.
            }
            check(s.departures == 1 && !output.exists() && !repatch.exists())
            check(review() != firstId && s.state.value!!.items.map { it.input } == fresh.map { it.input })
        } else when (mode) {
            "attach" -> {
                Destination().compose(s)(old)
                check(s.attachTarget == null) { "stale review captured replacement entry" }
            }
            "immediate" -> {
                s.ensureManualPlan(packages, startImmediately = true, requestId = firstId)
                check(s.coordinator.started == null) { "old request started a different queue" }
            }
            "start" -> {
                s.start()
                check(s.coordinator.started == null) { "started deleted APK" }
            }
            "busy", "saving", "planning" -> {
                when (mode) {
                    "busy" -> s.coordinator.busy = true
                    "saving" -> old.saving = true
                    else -> s.state.value = s.state.value!!.copy(phase = BatchPhase.PLANNING, items = emptyList())
                }
                val before = s.state.value
                val id = s.requestIdForPlan(packages, manualQueue = true)
                check(!s.canOpenPlan(packages, manualQueue = true, requestId = id)) { "busy review admitted" }
                s.ensureManualPlan(packages, requestId = id)
                check(s.state.value === before && s.resets == 0 && s.deletes == 0)
            }
            else -> {
                if (mode == "direct") s.ensureManualPlan(packages, requestId = firstId)
                else check(review() != firstId) { "review reused stale request id" }
                val items = s.state.value!!.items
                check(items.map { it.input } == fresh.map { it.input }) { "review reused stale inputs" }
                check(items.map { it.selection } == fresh.map { it.selection })
                s.start(); check(s.coordinator.started === items.first())
            }
        }
        val expected = if (mode == "finished-current") "old" else "new"
        check(queue.snapshot() == fresh && fresh.all { (it.input as SelectedApp.Local).file.readText() == expected })
    } finally { dir.deleteRecursively() }
}

fun main() = runBlocking {
    val reviewFailures = listOf("unchanged", "running-dashboard", "running-back", "running-upsert",
        "scheduled", "running-option-clear", "running-option-reuse", "finished-planned-open", "finished-planned-save-open",
        "running-remove", "finished-open", "finished-direct", "finished-save", "finished-current", "review", "direct", "attach", "start", "busy", "saving",
        "planning", "immediate", "retry-current", "retry-open", "retry-direct", "retry-saved-open",
        "retry-saved-direct", "unsaved-open", "unsaved-direct").filter { mode ->
        try {
            manualReviewAfterPop(mode)
            println("PASS manualReviewAfterPop $mode")
            false
        } catch (error: IllegalStateException) {
            println("FAIL manualReviewAfterPop $mode: $error")
            true
        }
    }
    val stale = listOf("usage", "resolve", "copy", "reuse", "remove", "retain", "stock").filter { stage ->
        try {
            manualQueueDuringCommit(stage)
            println("PASS manualQueueDuringCommit $stage")
            false
        } catch (error: IllegalStateException) {
            println("FAIL manualQueueDuringCommit $stage: $error")
            true
        }
    }
    dismissBeforeReplacementKeepsReadyInput()
    replacementBlocksStartUntilQueueSaved()
    restartWhileApprovingWrappedSplit()
    println("PASS restartWhileApprovingWrappedSplit")
    inspectionBlocksSecondPickAndAllowsCancel()
    wrapperAttachment()
    truncatedSplitPreservesBatchInput()
    cancelledInspectionReleasesCopyWithoutToast()
    reconciliationFailureKeepsPublishedApk()
    committedUsageBlocksDismissAndStart()
    println("PASS committedUsageBlocksDismissAndStart")
    val failures = listOf("replacement", "changed", "dedup", "retained").filter { mode ->
        try {
            savedDownloadDuringApproval(mode)
            println("PASS savedDownloadDuringApproval $mode")
            false
        } catch (error: IllegalStateException) {
            println("FAIL savedDownloadDuringApproval $mode: $error")
            true
        }
    }
    check(failures.isEmpty()) { failures }
    pooledManualAttachment()
    println("PASS pooledManualAttachment")
    popBeforePickerResult()
    println("PASS popBeforePickerResult")
    for (clear in listOf(false, true)) {
        popDuringArchitectureWarning(clear)
        println("PASS popDuringArchitectureWarning clear=$clear")
    }
    for (source in listOf(SelectedApp.Download(), SelectedApp.Search())) {
        val s = Screen(); s.coordinator.busy = false
        val file = File.createTempFile("attached", ".apk")
        try {
            val old = BatchPatchItem(SelectedApp.Local(file))
            s.coordinator.current = old; s.queued = old
            s.coordinator.nextState = BatchItemState.NEEDS_APK
            s.attach(old, source)
            check(s.coordinator.current === old && s.queued === old && file.isFile) {
                "A metadata-only result displaced the APK needed by the queue or a retry"
            }
            s.coordinator.nextState = BatchItemState.READY
            s.attach(old, source)
            check(s.coordinator.current === s.queued && s.queued?.input === source && !file.exists())
        } finally { file.delete() }
    }
    for (moved in listOf(false, true)) {
        val s = Screen(); s.failSave = true; s.coordinator.busy = moved
        val oldFile = File.createTempFile("old", ".apk"); val copy = File.createTempFile("new", ".apk")
        try {
            val old = BatchPatchItem(SelectedApp.Local(oldFile)); val new = BatchPatchItem(SelectedApp.Local(copy))
            s.coordinator.current = new
            s.finish(old, new, copy)
            check(oldFile.isFile) { "Failed queue save deleted the previous input" }
            check(s.coordinator.current === if (moved) new else old)
            check(copy.exists() == moved) { "New input must stay with its current owner" }
        } finally { oldFile.delete(); copy.delete() }
    }
    for (action in listOf<(Screen) -> Unit>({ it.clear() }, { s -> s.leave { s.departures++ } },
            { s -> s.cancelAndLeave { s.departures++ } })) {
        val s = Screen(); action(s)
        check(s.resets == 0 && s.deletes == 0 && s.departures == 0) { "Denied clear discarded a live batch" }
        s.coordinator.busy = false; action(s)
        check(s.resets == 1 && s.deletes == 1)
    }
    check(stale.isEmpty() && reviewFailures.isEmpty()) { stale + reviewFailures }
}
"""
with tempfile.TemporaryDirectory(prefix="batch-busy-") as directory:
    src, classes = Path(directory)/"Main.kt", Path(directory)/"classes"
    src.write_text(fixture, encoding="utf-8")
    java, cp = ns["JAVA"], ns["cp"]
    subprocess.run([java, "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", cp(deps), "-d", classes, src,
                    manager / "data/platform/SharedApkFiles.kt", manager / "domain/storage/CacheCleanupGuard.kt",
                    *split_sources(manager, Path(directory)), split / "SplitApkFiles.kt", split / "SplitManifestInspector.kt"],
                   check=True, timeout=90)
    runs = []
    for flags in ([], ["-ea"]):
        runs.append(subprocess.run([java, *flags, f"-Djava.io.tmpdir={directory}", "-cp", cp([classes] + deps),
                                    "MainKt"], timeout=60))
    for run in runs:
        run.check_returncode()
