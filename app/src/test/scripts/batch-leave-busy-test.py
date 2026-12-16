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
coordinator = (manager / "domain/batch/BatchPatchCoordinator.kt").read_text(encoding="utf-8")
models = (manager / "domain/batch/BatchPatchModels.kt").read_text(encoding="utf-8")
commit = coordinator[coordinator.index("    suspend fun attachSource("):coordinator.index("    @Synchronized\n    fun installAll(")]
commit = commit.replace("app.universal.patch.manager.ui.model.SelectedApp", "SelectedApp")
policy = models[models.index("internal fun BatchPatchItem.acceptsAttachment("):models.index("internal fun reorderBatchItems(")]
actions = vm[vm.index("    fun cancelAndLeave("):vm.index("    private fun resetPlanState()")]
picker = vm[vm.index("    private fun attachmentItem("):vm.index("    fun requestLocalSelection(")]
picker += vm[vm.index("    fun onApkPicked("):vm.index("    private fun cancelPluginAction()")]
attachment = vm[vm.index("    private suspend fun copyToWorkspace(uri:"):vm.index("    private suspend fun syncManualQueueEntry(")]
split = ns["ROOT"] / "shared/merger/src/main/java/app/universal/patch/manager/patcher/split"
versions = tomllib.loads((ns["ROOT"] / "gradle/libs.versions.toml").read_text())["versions"]
deps = ns["deps"] + [ns["artifact"]("com.github.MorpheApp", "ARSCLib", versions["arsclib"]["strictly"])]
fixture = """
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
sealed class SelectedApp {
    data class Local(val file: File, val packageName: String = "test.splits", val version: String = "",
                     val temporary: Boolean = false, val versionCode: Long = 1L): SelectedApp()
    class Download : SelectedApp()
    class Search : SelectedApp()
}
enum class BatchItemState { READY, NEEDS_APK }
enum class BatchPhase { PREFLIGHT, RUNNING }
class BatchPatchItem(val input: SelectedApp?, val state: BatchItemState = BatchItemState.READY) {
    val key = "entry#2"; val canAttachInput = true; val packageName = "test.splits"
}
data class BatchRunState(val phase: BatchPhase, val items: List<BatchPatchItem>)
""" + policy + """
class Coordinator {
    var busy = true; fun cancel() {}; fun clear() = !busy
    val mutableState = MutableStateFlow<BatchRunState?>(null)
    var current: BatchPatchItem?
        get() = mutableState.value?.items?.single()
        set(item) {
            mutableState.value = BatchRunState(if (busy) BatchPhase.RUNNING else BatchPhase.PREFLIGHT, listOfNotNull(item))
        }
    val resolver = this
    var nextState = BatchItemState.READY
    var rejectLocal = false
    fun reattach(target: BatchPatchItem, input: SelectedApp) =
        if (rejectLocal) BatchPatchItem(null, BatchItemState.NEEDS_APK) else BatchPatchItem(input, nextState)
    var failReconcile = false
    fun reconcileOptionInputs() { check(!failReconcile) { "reconcile failed" } }
""" + commit + """
}
object Log { fun e(tag: String, msg: String, error: Exception) {} }
object R { object string { const val failed_to_load_apk = "failed" } }
class Uri(val file: File)
data class DownloadedApp(val file: File, val packageName: String = "test.splits", val version: String = "1.0")
object OpenableColumns { const val DISPLAY_NAME = "name" }
class Cursor(val file: File) : java.io.Closeable {
    fun getColumnIndex(name: String) = 0
    fun moveToFirst() = true
    fun getString(index: Int) = file.name
    override fun close() {}
}
class Screen {
    val coordinator = Coordinator()
    val state = coordinator.mutableState
    val fs = this; lateinit var uiTempDir: File; val tempDir get() = uiTempDir
    val pm = PM(); lateinit var candidate: File
    val downloadedAppRepository = this
    fun getApkFileForApp(item: DownloadedApp) = item.file
    fun get(pkg: String, version: String, markUsed: Boolean) { check(markUsed) }
    val contentResolver = this
    fun query(uri: Uri, vararg args: Any?) = Cursor(uri.file)
    fun openInputStream(uri: Uri) = uri.file.inputStream()
    var resets = 0; var deletes = 0; var departures = 0
    var attachTarget: String? = "original"
    val viewModelScope = this
    fun launch(block: suspend CoroutineScope.() -> Unit) { runBlocking(block = block) }
    fun cancelPluginAction() {}
    fun resetPlanState() { resets++ }
    fun cleanupOwnedWorkspaceFiles() { deletes++ }
    val app = this; val TAG = "fixture"; var failSave = false
    val messages = mutableListOf<String>()
    fun getString(s: String) = s; fun toast(s: String) { messages += s }
    val owned = mutableSetOf<File>()
    val released = mutableListOf<File>()
    fun ownWorkspaceFile(file: File) { check(owned.add(file)); candidate = file }
    fun deleteOwnedFile(file: File) { released += file; owned.remove(file); file.delete() }
    fun deleteOwnedInput(input: SelectedApp?, except: File?) {
        if (input is SelectedApp.Local && input.file != except) input.file.delete()
    }
    var queued: BatchPatchItem? = null
    suspend fun syncManualQueueEntry(item: BatchPatchItem, copied: File?) {
        if (failSave) error("copy failed")
        queued = item
    }
    suspend fun attach(target: BatchPatchItem, source: SelectedApp) =
        finishAttachment(target, coordinator.attachSource(target, source))
    suspend fun finish(old: BatchPatchItem, new: BatchPatchItem?, copied: File) = finishAttachment(old, new, copied)
""" + actions + picker + attachment + """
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
            pick()
            val accepted = requireNotNull(s.queued)
            val input = accepted.input as SelectedApp.Local
            check(s.coordinator.current === accepted && s.messages.isEmpty())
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
            check(dir.listFiles()!!.toSet() == setOf(source, input.file))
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

fun main() = runBlocking {
    wrapperAttachment()
    truncatedSplitPreservesBatchInput()
    cancelledInspectionReleasesCopyWithoutToast()
    reconciliationFailureKeepsPublishedApk()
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
}
"""
with tempfile.TemporaryDirectory(prefix="batch-busy-") as directory:
    src, classes = Path(directory)/"Main.kt", Path(directory)/"classes"
    src.write_text(fixture, encoding="utf-8")
    java, cp = ns["JAVA"], ns["cp"]
    subprocess.run([java, "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", cp(deps), "-d", classes, src,
                    *split_sources(manager, Path(directory)), split / "SplitApkFiles.kt", split / "SplitManifestInspector.kt"],
                   check=True, timeout=90)
    subprocess.run([java, "-cp", cp([classes] + deps), "MainKt"], check=True)
