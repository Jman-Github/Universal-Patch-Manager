"""Exercise the production single-run restore branch without running a worker or installer."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
source = (ROOT / "app/src/main/java/app/universal/patch/manager/ui/viewmodel/PatcherViewModel.kt").read_text(encoding="utf-8")
startup_end = source.index("\n    }", source.index("    private fun checkCompletedOutput(")) + len("\n    }")
startup = source[source.index("        val existingId = patcherWorkerId?.uuid"):startup_end]
auto_install = source[source.index("    fun maybeAutoInstall()"):source.index("    private fun automaticInstallerToken(")]
# The fixture supplies restored values; also guard their producer and saved-state lifetime.
terminal = source.split("WorkInfo.State.SUCCEEDED -> {")[-1].split("WorkInfo.State.FAILED ->")[0]
assert terminal.index("workerCompleted = true") < terminal.index("patcherWorkerId = null")
for field in ("workerCompleted", "completedPatchHadFailures", "signatureWorkflowCompleted"):
    assert f"var {field} by savedStateHandle.saveable" in source

for outcome in ("FAILED", "CANCELLED"):
    observed = source[source.index("    private fun observeWorker("):]
    branch = observed.split(f"WorkInfo.State.{outcome} -> {{", 1)[1]
    assert branch.index(f"stoppedWorkerState = WorkInfo.State.{outcome}") < branch.index("patcherWorkerId = null")
assert "stoppedWorkerState: WorkInfo.State? by savedStateHandle.saveableVar()" in source
assert "stoppedWorkerState = null" in source.split("private suspend fun startWorkerNow()", 1)[1].split("signatureWorkflowJob?.cancel()", 1)[0]

manager = ROOT / "app/src/main/java/app/universal/patch/manager"
application = (manager / "ManagerApplication.kt").read_text(encoding="utf-8")
created = application[application.index("private var firstActivityCreated"):application.index("override fun onActivityStarted")]
export = source[source.index("    private enum class PathExport"):source.index("    fun exportToPath(")]
screen = (manager / "ui/screen/PatcherScreen.kt").read_text(encoding="utf-8")
assert "private var installInProgress by mutableStateOf(false)" in source
for flag, kind in (("exportInProgress", "APK"), ("logExportInProgress", "LOG")):
    assert f"if (viewModel.{flag})" in screen and f"= launchPathExport(PathExport.{kind})" in source

repo = (manager / "domain/repository/PatchBundleRepository.kt").read_text(encoding="utf-8")
scope_flow = repo[repo.index("    fun scopedBundleInfoFlow("):repo.index("    val patchCountsFlow =")]
gather = source[source.index("    private suspend fun gatherScopedBundles("):source.index("    private suspend fun refreshPatcherInformationMetadata(")]
capture = source[source.index("        downloadedFormFactor = null"):source.index("        val eligible = eligiblePreflightBundles(scopedBundles)")]
assert "downloadedFormFactor: String? by savedStateHandle.saveableVar()" in source

engine_gate = source[source.index("    enum class EngineConflict"):source.index("        // A scoped reset can select")]
assert "prepareSplitSelectionOrStartWorker(chooseSplitApks)" in source.split("private suspend fun runPreflightCheck(", 1)[1]
conflict, missing = screen.split("viewModel.engineConflict?.let", 1)[1].split("viewModel.missingPatchWarning", 1)
for dialog in (conflict, missing):
    assert "onReviewSelection(" in dialog and "viewModel.reviewOptionsSnapshot()" in dialog
review_options = source[source.index("    fun reviewOptionsSnapshot()"):source.index("    private fun restoreRunConfiguration(")]
assert "val runOptions = appliedOptions.copyRows()" in source

fixture = """
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.properties.Delegates

sealed class SelectedApp(val version: String? = "1", val versionCode: Long? = 1L) {
    class Download : SelectedApp()
    class Search : SelectedApp()
    class Installed : SelectedApp()
    class Local(pkg: String, version: String, val file: File, temporary: Boolean, versionCode: Long?) : SelectedApp(version, versionCode)
}
class PatchBundleInfo {
    class Scoped(val uid: Int, val formFactor: String?, val version: String?, val code: Long?)
    fun splitsBuildsOf(pkg: String) = true
    fun forPackage(pkg: String, version: String?, versionCode: Long?, factor: String?) = Scoped(1, factor, version, versionCode)
}
object MorpheRuntimeBridge { fun apkFormFactor(apk: File) = apk.takeIf { it.isFile }?.readText() }
class DownloadScope(val inputFile: File, var downloadedFormFactor: String? = null,
                    var downloadedVersion: String? = null, var downloadedVersionCode: Long? = null) {
    class Info(val versionName: String, val code: Long)
    class Prepared(val packageInfo: Info?)
    var preparedInput: Prepared? = Prepared(Info("2", 22L))
    val pm get() = this
    fun getVersionCode(info: Info) = info.code
    val input = DownloadInput()
    class DownloadInput(val selectedApp: SelectedApp = SelectedApp.Search())
    val packageName = "test.app"
    val enabledBundlesInfoFlow = flowOf(mapOf(1 to PatchBundleInfo()))
    val patchBundleRepository get() = this
    val app get() = this
    val packageManager get() = this
    val sourceDir = "unused"
    fun getApplicationInfo(pkg: String, flags: Int) = this
    fun awaitReady() {}
""" + scope_flow + gather + """
    suspend fun preflight() {
        val downloading = true
""" + capture + """
    }
    suspend fun save() = gatherScopedBundles().getValue(1).formFactor
    suspend fun version() = gatherScopedBundles().getValue(1).let { it.version to it.code }
}
fun <T> mutableStateOf(initial: T) = Delegates.observable(initial) { _, _, _ -> }
typealias Options = Map<Int, Map<String, Map<String, Any?>>>
class EngineGate {
    class Input(val options: Options)
    val input = Input(mapOf(1 to mapOf(
        "phone" to mapOf("file" to "pending/input.png"), "hidden" to mapOf("color" to "red"),
        "tv" to mapOf("color" to "blue")
    )))
    var appliedOptions: Options = mapOf(1 to input.options.getValue(1).filterKeys { it == "tv" })
""" + review_options + """
    val patchBundleRepository get() = this
    var appliedSelection = mapOf(1 to setOf("phone"))
    var started = 0
    suspend fun selectionHasMixedBundleTypes(selection: Map<Int, Set<String>>) =
        1 in selection && selection.keys.any { it != 1 }
    suspend fun selectionHasMixedRevancedPatcherVersions(selection: Map<Int, Set<String>>) =
        2 in selection && 3 in selection
""" + engine_gate + """
        started++
    }
    suspend fun verify() {
        // TV defaults add a ReVanced source that was absent from the original phone request.
        appliedSelection = mapOf(1 to setOf("tv"), 2 to setOf("v21"))
        prepareSplitSelectionOrStartWorker(false)
        check(engineConflict == EngineConflict.BUNDLE_TYPES && started == 0)
        val review = reviewOptionsSnapshot()
        check(review == input.options && review[1] !== input.options[1])
        check(appliedOptions.copyRows().getValue(1).keys == setOf("tv"))
        appliedOptions = emptyMap()
        appliedSelection = mapOf(2 to setOf("v21"), 3 to setOf("v22"))
        prepareSplitSelectionOrStartWorker(true)
        check(engineConflict == EngineConflict.REVANCED_VERSIONS && started == 0)
        check(reviewOptionsSnapshot() == review && appliedOptions.isEmpty())
        appliedSelection = mapOf(1 to setOf("tv"))
        prepareSplitSelectionOrStartWorker(false)
        check(engineConflict == null && started == 1)
    }
}
class ExportOwner {
    private val viewModelScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
""" + export + """
    fun apk(write: suspend () -> Unit) = launchPathExport(PathExport.APK, write)
    fun log(write: suspend () -> Unit) = launchPathExport(PathExport.LOG, write)
}
open class Activity
class MainActivity : Activity()
class Bundle
interface Callbacks { fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) }
object AppForeground { fun onMainTaskOpened() {} }
object Log { fun d(tag: String, msg: String) {} }
object SplitMergeNotification { fun clear(app: ManagerApplication) {} }
class ManagerApplication(val output: File) {
    val tag = "test"
    fun onFreshProcessStart() { output.delete() }
    val callbacks: Callbacks = object : Callbacks {
""" + created + """
    }
}
class Cell<T>(var value: T)
class WorkId(val uuid: Int)
object WorkInfo { enum class State { FAILED, CANCELLED } }
class Input(val injectSignatureMetadata: Boolean = false)
object R { object string {
    val tools_signature_metadata_injector_cancelled = "interrupted"
    val patcher_signature_workflow_output_missing = "missing output"
} }
object app { fun getString(s: String) = s }
enum class State { FAILED, COMPLETED }
enum class StepId { ExecutePatch, WriteAPK }
data class Step(val id: StepId, val state: State, val message: String? = null) {
    fun withState(state: State, message: String, progress: Any?) = copy(state = state, message = message)
}
data class SignatureMetadataWorkflowProgress(val completed: Boolean = false, val error: String? = null)
object viewModelScope { fun launch(block: () -> Unit) = block() }
class Screen(val outputFile: File, val workerCompleted: Boolean = true, val patcherWorkerId: WorkId? = null,
             val stoppedWorkerState: WorkInfo.State? = null, val input: Input = Input(), val signatureWorkflowCompleted: Boolean = false,
             val signatureWorkflowFailure: String? = null) {
    var starts = 0; var monitors = 0; var observes = 0; var installs = 0; var exports = 0
    var replayWorkerProgressSnapshots = false; var autoInstallTriggered = false; var forceKeepLocalInput = false
    var supportsRootMount = true; var supportsRootMountModeOverride = false
    val version: String? = null; val versionCode: Long? = null
    val patchedSourceVersionName: String? = "1.2"; val patchedSourceVersionCode: Long? = 12L
    var informationAppVersion = version; var informationAppVersionCode = versionCode
    val steps = mutableListOf(Step(StepId.ExecutePatch, State.FAILED), Step(StepId.WriteAPK, State.COMPLETED))
    val mutableSignatureWorkflowProgress = Cell(SignatureMetadataWorkflowProgress())
    val _patcherSucceeded = Cell<Boolean?>(null)
    var reconciled = false
    private val progressState = object { fun reconcileProgressStateAfterSuccess() { reconciled = true } }
    fun refreshPatcherInformationMetadata(bundles: Unit) {}; fun gatherScopedBundles() {}
    fun startPatchingTaskMonitor() { monitors++ }; fun observeWorker(id: Int) { observes++ }
    fun runPreflightCheck() { starts++ }; fun launchPrePatchPreparation(check: () -> Unit) = check()
    fun refreshExportMetadata() { exports++ }; fun automaticInstallerToken(): Int? = 1
    fun installWithToken(token: Int, automatic: Boolean) { installs++ }
    init {
""" + startup + auto_install + """
}
fun main(args: Array<String>) {
    val dir = File(args.single())
    runBlocking {
        val apk = File(dir, "temporary.apk").apply { writeText("TV") }
        val run = DownloadScope(apk)
        EngineGate().verify()
        run.preflight()
        check(apk.delete())
        check(run.save() == "TV")
        check(run.version() == ("2" to 22L))
        val restored = DownloadScope(apk, run.downloadedFormFactor, run.downloadedVersion, run.downloadedVersionCode)
        check(restored.save() == "TV")
        check(restored.version() == ("2" to 22L))
        apk.writeText("MOBILE")
        restored.preparedInput = DownloadScope.Prepared(DownloadScope.Info("2", 23L))
        restored.preflight()
        check(restored.version() == ("2" to 23L))
        check(apk.delete())
        check(restored.save() == "MOBILE")
    }
    val output = File(dir, "output.apk").apply { writeText("worker output") }
    val report = File(dir, "patch-warnings.json").apply { writeText("report") }
    val cold = File(dir, "old-output").apply { writeText("old") }
    ManagerApplication(cold).callbacks.onActivityCreated(MainActivity(), null)
    check(!cold.exists()) // a genuinely fresh main task still cleans up
    cold.writeText("stale APK")
    ManagerApplication(cold).callbacks.apply {
        onActivityCreated(Activity(), null)
        check(cold.exists()) // a proxy cannot decide whether the main task will restore
        onActivityCreated(MainActivity(), null)
        check(!cold.exists()) { "A proxy consumed the fresh main task's cleanup" }
    }
    ManagerApplication(output).callbacks.apply {
        onActivityCreated(Activity(), null) // installer proxy starts before the restored main activity
        onActivityCreated(MainActivity(), Bundle())
        onActivityCreated(MainActivity(), null) // only the first main activity decides cleanup
    }
    check(output.readText() == "worker output")
    runBlocking {
        val owner = ExportOwner()
        val completed = CompletableDeferred<Unit>()
        var writes = 0
        val job = owner.apk { writes++; completed.await() }
        check(owner.exportInProgress && !owner.logExportInProgress)
        owner.apk { writes++ }.join()
        check(writes == 1 && !ExportOwner().exportInProgress)
        completed.complete(Unit); job.join()
        check(!owner.exportInProgress)
        val log = owner.log { awaitCancellation() }
        check(owner.logExportInProgress)
        log.cancelAndJoin(); check(!owner.logExportInProgress)
    }
    fun restored(screen: Screen, success: Boolean) {
        check(screen._patcherSucceeded.value == success)
        if (success) screen.maybeAutoInstall() // PatcherScreen's LaunchedEffect
        check(screen.starts == 0 && screen.monitors == 0 && screen.observes == 0 && screen.installs == 0)
        check(screen.exports == (if (success) 1 else 0))
        check(screen.informationAppVersion == "1.2" && screen.informationAppVersionCode == 12L)
        check(screen.steps.first().state == State.FAILED && report.readText() == "report")
    }
    for (outcome in WorkInfo.State.entries) {
        val s = Screen(output, workerCompleted = false, stoppedWorkerState = outcome)
        check(s.starts == 0 && s.monitors == 0 && s.observes == 0 && s.installs == 0 && s.exports == 0) {
            "Restoring $outcome must not submit another worker or expose stale output"
        }
        check(s._patcherSucceeded.value == if (outcome == WorkInfo.State.FAILED) false else null)
        check(s.forceKeepLocalInput == (outcome == WorkInfo.State.FAILED))
    }
    check(Screen(output, workerCompleted = false).starts == 1)
    Screen(output, workerCompleted = false, patcherWorkerId = WorkId(1)).also {
        check(it.observes == 1 && it.starts == 0 && it.monitors == 1)
    }
    Screen(output).also { restored(it, true); check(it.reconciled) }
    Screen(output, input = Input(true), signatureWorkflowCompleted = true).also {
        restored(it, true); check(it.mutableSignatureWorkflowProgress.value == SignatureMetadataWorkflowProgress(completed = true))
    }
    for (error in listOf(null, "could not sign")) {
        Screen(output, input = Input(true), signatureWorkflowFailure = error).also {
            restored(it, false); check(it.mutableSignatureWorkflowProgress.value.error == (error ?: "interrupted"))
        }
    }
    for (file in listOf(File(dir, "missing"), File(dir, "empty").apply { createNewFile() })) {
        Screen(file).also {
            restored(it, false); check(it.steps.last().message == "missing output" && !it.supportsRootMount)
        }
    }
}
"""

helpers = {"__file__": str(Path(__file__).with_name("bundle-ui-issues-test.py"))}
exec(Path(helpers["__file__"]).read_text().split('(ROOT / "build").mkdir')[0], helpers)
java, cp, deps = (helpers[key] for key in ("JAVA", "cp", "deps"))
with tempfile.TemporaryDirectory(prefix="patcher-result-restoration-") as work:
    test = Path(work) / "Test.kt"
    test.write_text(fixture, encoding="utf-8")
    classes = Path(work) / "classes"
    subprocess.run([java, "-cp", cp(helpers["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(deps),
                    "-d", classes, test], check=True, timeout=90)
    subprocess.run([java, "-cp", cp([classes] + deps), "TestKt", work], check=True, timeout=30)
print("Patcher result restoration checks passed")
