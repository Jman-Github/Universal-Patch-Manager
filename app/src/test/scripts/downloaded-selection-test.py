"""Run the downloaded picker against controlled cleanup, replacement and approval boundaries."""
from pathlib import Path
import runpy
import sqlite3
import subprocess
import tempfile
import tomllib

base = Path(__file__).with_name("bundle-ui-issues-test.py")
ns = {"__file__": str(base)}
exec(base.read_text().split('(ROOT / "build").mkdir')[0], ns)
root = ns["ROOT"]
manager = root / "app/src/main/java/app/universal/patch/manager"


def section(path, start, end):
    text = (manager / path).read_text(encoding="utf8")
    i = text.index(start)
    return text[i:text.index(end, i)]


vm = "ui/viewmodel/SelectedAppInfoViewModel.kt"
screen = "ui/screen/SelectedAppInfoScreen.kt"
label = section(screen, "is SelectedApp.Local ->", "\n                        },")
params = section(vm, "return Patcher.ViewModelParams(", "    fun needsMatchingBuild(")
source_arg = params.split("selectedApp = ", 1)[1].split(",\n", 1)[0]

patcher = "ui/viewmodel/PatcherViewModel.kt"
worker_input = section(patcher, "        val selectedForRun = when", "        val resolvedPreparedInput = preparedInput")
callback = section(patcher, "            setInputFile = ", ",\n            handleStartActivityRequest =").split(" = ", 1)[1]
back = section(patcher, "    fun onBack(cleanupLocalInput: Boolean)", "    fun isDeviceRooted()")
activity = (manager / "MainActivity.kt").read_text(encoding="utf8")
for route in ("onBackClick = { app ->", "onReviewSelection = { app, selection, options, missing ->"):
    body = activity.split("PatcherScreen(", 1)[1].split(route, 1)[1].split("\n                },", 1)[0]
    assert "leavePatcher(cleanupLocalInput = false)" in body and "selectedAppInfoVm.updateSelectedApp(app)" in body

preparing = section(screen, "            val preparing = ", "            val loadingLabel")
enabled = section(screen, "                enabled = !preparing", ",\n                onClick")
launch_guard = section(screen, "    val launchPatchFlow: () -> Unit = launch@{", "        checkingPatch = true")
summary = section(screen, "                showPatchSummaryDialog = false\n", "\n            }")

fixture = r"""
import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.data.platform.PatchWorkspaceCleanup
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import java.io.*
import app.universal.patch.manager.domain.repository.DownloadedAppFiles
import java.util.zip.*
import kotlinx.coroutines.flow.*
import app.universal.patch.manager.ui.viewmodel.ApkArchitectureCheck
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import java.util.UUID
import app.universal.patch.manager.domain.storage.PatcherWorkspaceGate
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.*

""" + section("ui/viewmodel/AppSelectorViewModel.kt", "internal suspend fun File.promoteApprovedInput(", "class AppSelectorViewModel(").replace(
    "onMoved(target)", "onMoved(target); afterMove(target)"
) + r"""
private var afterMove: suspend (File) -> Unit = {}
private object Log { fun w(tag: String, text: String, error: Throwable) {}; fun e(tag: String, text: String, error: Throwable) {} }
private object R { object string { const val failed_to_load_apk = 1; const val apk_source_local = 2; const val apk_source_downloaded = 3; const val save = 4; const val patch = 5 } }
private data class DownloadedApp(val directory: File, val packageName: String = "pkg", val version: String = "1")
sealed interface SelectedApp {
    object Search : SelectedApp { operator fun invoke(pkg: String, version: String) = this }
    object Download : SelectedApp
    data class Local(val packageName: String, val version: String, val file: File, val temporary: Boolean,
                     val versionCode: Long? = null, val resolved: Boolean = true) : SelectedApp
}
""" + section(vm, "internal object ApprovedLocalInputs", "internal fun selectionRecommendedVersion(") + r"""
private class Preview(val root: File, val mode: String) {
    private val downloadedAppRepository = this
    private val pm = this
    private val TAG = "preview"
    private val tag = TAG
    private val app = object { val version: String? = "1"; val packageName = "pkg" }
    private val download = DownloadedApp(root)
    private val owner = root.resolve("base.apk")
    private var reads = 0
    private fun get(pkg: String, version: String): DownloadedApp? = download
    private fun getLatest(pkg: String): DownloadedApp? = download
    private fun getApkFileForApp(row: DownloadedApp): File {
        reads++
        if (mode == "preview-cancel") throw CancellationException("cancel preview")
        return SharedApkFiles.resolve(row.directory.resolve("base.apk"))
    }
    private fun getPackageInfo(pkg: String) = "installed"
    private data class PackageInfoResolution(val name: String)
    private fun resolveLocalPackageInfo(file: File) = PackageInfoResolution(file.readText())
    private suspend fun preview() = withContext(Dispatchers.IO) {
""" + section(vm, "                    val version = app.version\n                    val downloaded = when", "\n                }\n                else -> PackageInfoResolution(null)") + r"""
    }
    suspend fun verify() {
        owner.writeText("UPM_SHARED_APK_V1\n" + root.resolve("invalid.apk").canonicalPath)
        if (mode == "preview-cancel") {
            check(runCatching { preview() }.exceptionOrNull() is CancellationException && reads == 1)
            return
        }
        if (mode == "preview-invalid-shared") {
            check(preview().name == "installed" && reads == 1)
            check(owner.readText().startsWith("UPM_SHARED_APK_V1"))
        }
        owner.writeText("replacement")
        check(preview().name == "replacement")
    }
}
private class Input(val selectedApp: SelectedApp)
private object PatcherWorker { const val UNIQUE_WORK_NAME = "patching" }
private class Run(val input: Input, val tempDir: File, val dispatcher: CoroutineDispatcher) {
""" + section(patcher, "    private val selectedApp = input.selectedApp", "    val packageName = selectedApp.packageName") + r"""
    var inputFile: File? = null
    private var privateWorkerCopy: File? = null
    var forceKeepLocalInput = false
    val fs = this
    val workerRepository = this
    val workManager = this
    val uuid = UUID.randomUUID()
    var patcherWorkerId: Run? = this
    val cancelled = CompletableDeferred<Unit>()
    val finished = CompletableDeferred<Unit>()
    var leavingScreen = false
    var prePatchPreparationJob: Job? = null
    var workerLaunchJob: Job? = null
    var signatureWorkflowJob: Job? = null
    var installPreparationJob: Job? = null
    var patchedRepatchSourcePath: String? = null
    fun clearPendingActivityInteractions() {}
    fun clearPatchingNotification() {}
    fun stopPatchingTaskMonitor() {}
    fun cleanupPreparedInput() {}
    fun deleteRepatchInputStagingFile(path: String?) {}
    fun cancelUniqueWork(name: String, expectedId: UUID) = cancelled.complete(Unit)
    fun cancelWorkById(id: UUID): Nothing = error("unknown worker")
    suspend fun awaitWorkToFinish(workId: UUID) { finished.await() }
    fun updateSplitStepRequirement(file: File, needsSplitOverride: Boolean, merged: Boolean) {}
    fun clearScreen() {
""" + section(patcher, "        if (!leavingScreen && approvedLocalInput != null)", "        app.unregisterReceiver").replace(
    "Dispatchers.Main.immediate", "dispatcher"
) + r"""
    }
    data class DownloadResult(val file: File, val needsSplit: Boolean, val merged: Boolean = false)
    var preparedInput: DownloadResult? = null
    var prePatchDownloadProgress: Any? = null
    var preparedInputIncludesDownload = false
    fun resolveInputBeforePatching(): DownloadResult = error("unexpected download")
    fun prepareSplit() {
        val localInput = selectedApp as? SelectedApp.Local
""" + section(patcher, "        val resolvedInput = preparedInput ?: localInput", "        val resolvedSplitEntryNames =") + r"""
    }
    var copies = 0
    fun File.copyTo(target: File, overwrite: Boolean): File {
        copies++
        return target.apply { writeBytes(this@copyTo.readBytes()) }
    }
    suspend fun receive(split: Boolean) {
""" + worker_input + r"""
        val receive: suspend (File, Boolean, Boolean) -> Unit = """ + callback.replace("Dispatchers.Main", "dispatcher") + r"""
        val args = object { val setInputFile = receive }
        val SplitApkPreparer = object { fun isSplitArchive(file: File) = split }
        val result = when (val selectedApp = selectedForRun) {
""" + section("patcher/worker/PatcherWorker.kt", "                is SelectedApp.Local -> {\n                    val file = SharedApkFiles.resolve(selectedApp.file)",
              "                is SelectedApp.Installed ->") + r"""
            else -> error("not local")
        }
        check(result.file.isFile && result.needsSplit == split)
    }
""" + section(patcher, "    val currentSelectedApp:", "    fun currentSelectionSnapshot()") + section(
    patcher, "    private fun hasTemporaryLocalInput()", "    private suspend fun awaitWorkToFinish("
) + back.replace("Dispatchers.Main.immediate", "dispatcher") + r"""
}
private open class ViewModel { open fun onCleared() {} }
private typealias PatchSelection = Map<Int, Set<String>>
private typealias Options = Map<Int, Map<String, Map<String, String>>>
private typealias PatchProfilePayload = String
private annotation class Parcelize
private interface Parcelable
private sealed interface SelectionState {
    data class Customized(val patchSelection: PatchSelection, val fromRecord: Boolean = false,
                          val unsavedRecommendation: Boolean = false) : SelectionState
    object Default : SelectionState
}
private class Scoped(val uid: Int = 1)
private class PickerSelectionEdit(
    private val edits: PatchSelection?, private val bundles: List<Scoped>, resetBundles: Set<Int>,
    resetOptionPatches: PatchSelection, initialSelection: PatchSelection?,
    previousState: SelectionState.Customized?, previousBuilds: PatchSelection
) {
""" + section("ui/viewmodel/PickerOptions.kt", "    private val recommendation =", "    // Room can contain") + r"""
    private val preserveStoredKeys: PatchSelection = emptyMap()
""" + section("ui/viewmodel/PickerOptions.kt", "    fun applyTo(previous:", "    suspend fun persist(") + r"""
    fun updatedBuilds(previous: PatchSelection) = mapOf(1 to setOf("phone"))
    fun remainingPendingOptions(payload: PatchProfilePayload?) = payload
    val optionResetScopes = emptySet<Pair<Int, String?>>()
}
private val originalPatches = mapOf(1 to setOf("original"))
private val chosenPatches = mapOf(1 to setOf("chosen"))
private fun values(patch: String, value: String): Options = mapOf(1 to mapOf(patch to mapOf("required" to value)))
private class Configuration {
    val selectionForLaunch = originalPatches
    val options = values("original", "profile")
    val pendingOptions = "deferred"
    val storedOptions = "original preview"
    val missingBundles = setOf(2)
    val changedBundles = setOf(3)
}
private class PatchProfile(val revision: Int, val autoPatch: Boolean = true, val apkPath: String = "lost.apk",
                           val installerToken: String? = null, val autoInstall: Boolean = false)
private class InstallerManager {
    enum class Token { AutoSaved, RootPlayStore, Internal, None }
    fun parseToken(value: String) = Token.valueOf(value)
    fun primaryIsMount() = false
}
private object Patcher {
    data class ViewModelParams(val selectedApp: SelectedApp, val profileInstallerToken: String?,
                               val autoInstall: Boolean, val useMount: Boolean)
}
""" + section("domain/installer/InstallerManager.kt", "internal fun installerTokenMatchesPatchMode(",
              "internal fun shouldUseConfiguredInstallerWithoutPrompt(").replace("internal fun", "private fun") + (
    manager / "domain/installer/ProfileInstallerPreference.kt"
).read_text().split("\n", 1)[1] + section(vm, "internal fun initialPickerMount(", "internal fun SelectionState.downloadPatchScope(") + r"""
private class Picker(
    val root: File, val mode: String, val viewModelScope: CoroutineScope,
    private val savedStateHandle: MutableMap<String, String?> = mutableMapOf(),
    private val saved: MutableMap<String, Any?> = mutableMapOf()
) : ViewModel() {
    val storageInputDir = root.resolve("temp").apply { mkdir() }
    val splitWorkspace = root.resolve("ephemeral").apply { mkdir() }
    fun restart() {
        splitWorkspace.apply {
""" + section("data/platform/Filesystem.kt", '    val tempDir: File = app.getDir("ephemeral", Context.MODE_PRIVATE).apply {',
              '    /**').split('.apply {', 1)[1] + r"""
    }
    val original = DownloadedApp(root.resolve("original").apply { mkdir() }, if (mode.startsWith("batch-split-") || mode.startsWith("saved-split-") || mode == "shared-package-match") "test.splits" else "pkg")
    val packageName = original.packageName
    val profileId: Int? = 1.takeIf { mode.startsWith("profile-restore-") || mode.startsWith("saved-split-submit-") }
    val owner = original.directory.resolve(if (mode.startsWith("apk-") || "-apk-" in mode) "base.apk" else "base.apks").apply { if (!exists()) writeText("foreign") }
    var row = original
    val downloadedAppRepository = this
    val pm = PM().apply { outer = PackageInfo("pkg") }
    val architectureCheck = this
    private val abi = ApkArchitectureCheck(splitWorkspace, listOf("arm64-v8a"))
    var lastUsed = 7
    private val dao = object {
        fun get(packageName: String, version: String): DownloadedApp? = row
        fun markUsed(packageName: String, version: String) { if (mode == "late") replace(); marked += row }
        suspend fun markUsedIfCurrent(packageName: String, version: String, directory: File): Int {
            if (mode == "late") replace()
            if (directory != row.directory) return 0
            lastUsed++
            marked += row
            if (mode.startsWith("commit-")) {
                committed.complete(Unit)
                resumeUsage.await()
            }
            return 1
        }
    }
    val marked = mutableListOf<DownloadedApp>()
    private val input = object {
        val app: SelectedApp = if (profileId == null || mode.endsWith("initial")) SelectedApp.Search
            else SelectedApp.Local(packageName, "1", root.resolve("lost.apk"), false)
        val useMount: Boolean? = false.takeIf { mode.endsWith("-route") }
        val patches: PatchSelection? = null
        val requiresSourceSelection = app is SelectedApp.Search
    }
    // Restore only saveable properties. The chooser itself must be initialized by the new picker.
    private fun <T> MutableMap<String, String?>.saveable(init: () -> kotlin.properties.ReadWriteProperty<Any?, T>) =
        object : kotlin.properties.ReadWriteProperty<Any?, T> {
            val initial = init()
            @Suppress("UNCHECKED_CAST")
            override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): T =
                saved.getOrPut(property.name) { initial.getValue(thisRef, property) } as T
            override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: T) {
                saved[property.name] = value
            }
        }
""" + section(vm, "    private var requiresSourceSelection", "    private val inputSelectionPayload") + section(
    vm, "    private var autoLaunchProfilePatcher", "    private val allowUniversalFlow"
) + section(vm, "    private var _selectedApp by", "    private val selectedAppState") + r"""
    private val selectedAppState = kotlinx.coroutines.flow.MutableStateFlow(_selectedApp)
    private val pendingOptionInputOwnership = this
    fun releaseAll() {}
    private val racing = mode.startsWith("saved-split-submit-")
    private val previewRead = CompletableDeferred<PackageInfo>()
    private val resumePreview = CompletableDeferred<Unit>()
    private val submitRead = CompletableDeferred<File>()
    private val resumeSubmit = CompletableDeferred<Unit>()
    private var previewJob: Job? = null
    private data class PackageInfoResolution(val packageInfo: PackageInfo?)
    private var selectedAppInfo: PackageInfo? = null
    private fun invalidateSelectedAppInfo() {
        if (racing && previewJob == null && (selectedApp as? SelectedApp.Local)?.let(::isDownloadedSource) == true) {
            previewJob = previewLocal()
        }
    }
    private suspend fun resolveLocalPackageInfo(file: File, preview: Lazy<File>?): PackageInfoResolution {
        val info = checkNotNull(pm.getPreviewInputInfo(file) { checkNotNull(preview).value })
        previewRead.complete(info)
        resumePreview.await()
        return PackageInfoResolution(info)
    }
    // Run the local preview's actual target check, publication, cleanup and metadata update.
""" + section(vm, "    private fun invalidateSelectedAppInfo() =", "                is SelectedApp.Installed ->").replace(
    "invalidateSelectedAppInfo()", "previewLocal()"
) + r"""
                else -> error("expected local input")
            }
""" + section(vm, "            if (selectedApp != appToResolve) {", "            if (\n                unresolvedLocal?.resolved") + section(vm, "            val previousCleanup = preparedApkCleanup", "            selectedAppInfoLabelOverride =") + section(
    vm, "            // Keep the displayed base readable", "                is SelectedApp.Download -> {"
) + r"""
                else -> error("expected local input")
            }
        }
    }
    private var preparedApkCleanup: (() -> Unit)? = null
    val committed = CompletableDeferred<Unit>()
    val resumeUsage = CompletableDeferred<Unit>()
    val storageSelectionChannel = kotlinx.coroutines.channels.Channel<Unit>(1)
    private fun <T> mutableStateOf(value: T) = kotlin.properties.Delegates.observable(value) { _, _, _ -> }
""" + section(vm, "    private var sourcePick:", "    var activePluginAction") + r"""
    var activePluginAction: String? = null
    val pick get() = checkNotNull(sourcePick)
    fun stringResource(id: Int) = id
    fun label(app: SelectedApp): Int {
        val vm = this
        return when (app) {
            """ + label + r"""
            else -> error("not local")
        }
    }
    suspend fun submit(target: SelectedApp): SelectedApp = """ + source_arg + r"""
""" + section(vm, "    private val temporaryLocalCleanupPaths", "    private val storageSelectionChannel") + section(
    vm, "    var selectedApp\n", "    var options: Options"
) + section(vm, "    fun showSourceSelector()", "    fun handleStorageResult(") + section(
    vm, "    init {\n        trackApprovedInput(_selectedApp)", "    internal suspend fun awaitPatchConfiguration("
) + section(vm, "    fun updateSelectedApp(", "    fun shouldAutoLaunchProfile()") + r"""
""" + section(vm, "    var showSourceSelector by", "    private var sourcePick:") + section(
    vm, "    fun shouldAutoLaunchProfile()", "    data class ProfileLaunchState("
) + section(vm, "    internal class ProfileSourceRequired", "    suspend fun getPatcherParams()") + r"""
    val app = this; val TAG = "picker"
    var errors = 0
    fun toast(text: String) { errors++ }
    fun getString(id: Int) = id.toString()
    var inspected = CompletableDeferred<String>()
    var decision = CompletableDeferred<Boolean>()
    suspend fun confirm(file: File): Boolean {
        if (mode.startsWith("saved-split-")) {
            inspected.complete(file.absolutePath)
            return abi.confirm(file)
        }
        inspected.complete(file.readText())
        return decision.await()
    }
    fun replace() {
        row = DownloadedApp(root.resolve("other").apply { mkdir() })
        row.directory.resolve(owner.name).writeText("different")
        check(owner.delete())
    }
    fun pool() {
        val blob = root.resolve("app_shared-apks").apply { mkdir() }.resolve("a".repeat(64) + ".apks")
        owner.copyTo(blob)
        owner.writeText("UPM_SHARED_APK_V1\n" + blob.canonicalPath)
    }
    fun getApkFileForApp(download: DownloadedApp): File {
        val source = SharedApkFiles.resolve(download.directory.resolve(owner.name))
        if (mode == "dedup" && owner.readText() == "foreign") CacheCleanupGuard.runIfIdle { pool() }
        return source
    }
""" + section("domain/repository/DownloadedAppRepository.kt", "    suspend fun get(packageName:",
              "    suspend fun getLatest(") + section(
    "ui/viewmodel/SelectedAppInfoViewModel.kt", "    fun selectDownloadedApp(", "    private fun validateBundleRecommendation("
) + r"""
    val bundleRepository = this
    var verdict = ""
    val isAllowed get() = verdict == "allowed"
    val missingBuild get() = "missing".takeIf { verdict == it }
    val canContinueWithUniversalFallback get() = verdict == "fallback"
    val suggestedVersion = "2"
    val suggestedVersionCodes = setOf(2L)
    val requiresUniversalPatchesEnabled = true
    fun assessVersionSelection(pkg: String, version: String, code: Long?, local: SelectedApp.Local) = this
    fun noPatchesForBuild(build: String?) = build
    fun clearBundleVersionOverride() {}
""" + section(vm, "    var nonSuggestedVersionDialogSubject", "    var showSourceSelector") + section(
    vm, "    private suspend fun handleSelectedStorageApk(", "    private suspend fun loadLocalApk("
) + r"""
    fun warningAction(accept: Boolean) {
        val vm = this
        fun UniversalFallbackVersionDialog(onContinue: () -> Unit, onDismiss: () -> Unit) {
            if (accept) onContinue() else onDismiss()
        }
        fun NonSuggestedVersionDialog(suggestedVersion: String?, suggestedVersionCodes: Set<Long>,
                                      requiresUniversalPatchesEnabled: Boolean, onDismiss: () -> Unit) = onDismiss()
""" + section(screen, "    vm.universalFallbackDialogSubject?.let", "    val scrollBehavior =") + r"""
    }
    fun actionEnabled(batchQueueMode: Boolean): Boolean {
        val vm = this
        val checkingPatch = false; val submittingPatch = false; val bundlesLoading = false
        val enabled: Boolean
""" + preparing + enabled + r"""
        check(actionLabel == if (batchQueueMode) R.string.save else R.string.patch)
        var launched = false
""" + launch_guard + r"""
            launched = true
        }
        launchPatchFlow()
        var showPatchSummaryDialog = true
        var confirmed = false
        fun onPatchClick() { confirmed = true }
""" + summary + r"""
        check(enabled == launched && enabled == confirmed) { "inconsistent submit controls" }
        return enabled
    }
    suspend fun promotionRace() {
        val (_, kind, source, action) = mode.split("-")
        if (source == "download") choose() else {
            selectedApp = SelectedApp.Local("pkg", "1", root.resolve("local.apk").apply { writeText("local") }, true)
        }
        val prior = current()
        showSourceSelector = false
        val staged = prior.copy(file = splitWorkspace.resolve("new.apk").apply { writeText(kind) })
        trackTemporaryLocalCleanup(staged)
        verdict = kind
        decision = CompletableDeferred(true)
        val moved = CompletableDeferred<File>()
        val resume = CompletableDeferred<Unit>()
        afterMove = { moved.complete(it); resume.await() }
        try {
            if (kind == "fallback") {
                handleSelectedStorageApk(staged)
                warningAction(true)
                check(universalFallbackDialogSubject == null && !actionEnabled(action == "save"))
            } else launchSourcePick { handleSelectedStorageApk(staged) }
            val job = pick
            val file = withTimeout(5000) { moved.await() }
            check(current() == prior && file.readText() == kind && !staged.file.exists())
            val enabled = actionEnabled(action == "save")
            val submitted = try { submit(prior) } catch (_: CancellationException) { null }
            check(submitted == null && !enabled && job.isActive) {
                "submitted=${submitted != null} enabled=$enabled cancelled=${job.isCancelled}"
            }
            showSourceSelector(); directChoice(SelectedApp.Download); requestLocalSelection()
            selectDownloadedApp(original); dismissSourceSelector()
            check(!showSourceSelector && sourcePick === job && job.isActive && current() == prior)
            check(storageSelectionChannel.tryReceive().isFailure)
            if (action == "cancel") job.cancel()
            resume.complete(Unit); job.join()
            check(errors == 0 && actionEnabled(action == "save"))
            if (action == "cancel") {
                check(job.isCancelled && !file.exists() && current() == prior && prior.file.isFile)
            } else {
                check(!job.isCancelled && current().file == file && file.readText() == kind)
                if (source == "download") check(!prior.file.exists())
                check(runCatching { submit(prior) }.exceptionOrNull() is CancellationException)
            }
            check(viewModelScope.async { submit(current()) }.await() == current())
        } finally {
            afterMove = {}; resume.complete(Unit); sourcePick?.cancelAndJoin(); onCleared()
        }
        check(storageInputDir.listFiles()!!.isEmpty() && !prior.file.exists() && owner.readText() == "foreign")
    }
    suspend fun storageWarning() {
        choose()
        val prior = current()
        suspend fun stage(kind: String): SelectedApp.Local? {
            verdict = kind
            val staged = prior.copy(file = File.createTempFile("pick-", ".apk", splitWorkspace))
            staged.file.writeText(kind)
            trackTemporaryLocalCleanup(staged)
            inspected = CompletableDeferred(); decision = CompletableDeferred(true)
            handleSelectedStorageApk(staged)
            check(inspected.await() == kind)
            val pending = if (kind == "fallback") universalFallbackDialogSubject else nonSuggestedVersionDialogSubject
            if (kind == "fallback" || kind == "version") {
                check(pending != null && pending.file.readText() == kind)
                check(pending.file.absolutePath in temporaryLocalCleanupPaths && current() == prior)
            }
            return pending
        }
        val (_, first, action) = mode.split("-")
        val pending = checkNotNull(stage(first))
        when (action) {
            "dismiss" -> warningAction(false)
            "abandon" -> {
                println("pending ${prior.file.name}")
                return
            }
            "continue", "failure" -> {
                if (action == "failure") check(pending.file.delete())
                warningAction(true); warningAction(false)
                sourcePick?.join()
                if (action == "continue") {
                    restart()
                    check(current().file.readText() == first && errors == 0)
                } else check(errors == 1 && current() == prior && actionEnabled(false))
            }
            "active" -> { selectedApp = pending.copy(version = "3"); warningAction(false) }
            "durable", "transferred", "unowned" -> {
                if (action == "durable") nonSuggestedVersionDialogSubject = pending.copy(temporary = false)
                else check(temporaryLocalCleanupPaths.remove(pending.file.absolutePath))
                warningAction(action == "unowned")
                sourcePick?.join()
                check(pending.file.readText() == first && current() == prior)
                temporaryLocalCleanupPaths.remove(pending.file.absolutePath)
                onCleared()
                check(pending.file.readText() == first && owner.readText() == "foreign")
                check(pending.file.delete()) // Release the fixture's independent ownership.
                return
            }
            else -> {
                val next = stage(action)
                check(!pending.file.exists()) { "superseded $first copy survived $action" }
                if (next != null) { check(next.file.readText() == action); warningAction(false) }
            }
        }
        check(universalFallbackDialogSubject == null && nonSuggestedVersionDialogSubject == null)
        check(nonSuggestedVersionDialogSuggestedVersionCodes.isEmpty() && !nonSuggestedVersionDialogRequiresUniversalEnabled)
        check(universalFallbackDialogSuggestedVersion == null && nonSuggestedVersionDialogSuggestedVersion == null)
        if (action in listOf("continue", "active", "allowed")) {
            check(current().file.readText() == if (action == "allowed") action else first)
        } else check(current() == prior && prior.file.readText() == "foreign")
        check((storageInputDir.listFiles()!! + splitWorkspace.listFiles()!!).toList() == listOf(current().file)) {
            "rejected $first private copy retained"
        }
        check(temporaryLocalCleanupPaths == setOf(current().file.absolutePath))
        onCleared()
        check(storageInputDir.listFiles()!!.isEmpty() && owner.readText() == "foreign")
    }
    suspend fun choose(accept: Boolean = true) {
        inspected = CompletableDeferred()
        decision = CompletableDeferred()
        showSourceSelector = true
        selectDownloadedApp(original)
        val job = pick
        check(withTimeout(5000) { inspected.await() } == "foreign")
        decision.complete(accept)
        job.join()
        check(errors == 0 && showSourceSelector != accept)
    }
    fun current() = selectedApp as SelectedApp.Local
    fun only(local: SelectedApp.Local) {
        check(local.temporary && local.file.readText() == "foreign")
        check(storageInputDir.listFiles()!!.toList() == listOf(local.file)) { "superseded private copy retained" }
        check(temporaryLocalCleanupPaths == setOf(local.file.absolutePath)) { "stale cleanup paths" }
    }
    suspend fun patcherLifecycle() {
        choose()
        val first = current()
        val target = viewModelScope.async { submit(first) }.await()
        val dispatcher = currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor] as CoroutineDispatcher
        val run = Run(Input(target), root.resolve("work").apply { mkdir() }, dispatcher)
        val dashboard = mode.endsWith("dashboard")
        val split = mode.startsWith("split-")
        PatcherWorkspaceGate.withWorkspace {
            if (mode == "apk-background") {
                run.receive(false)
                run.clearScreen()
                onCleared()
                yield()
                check(first.file.isFile && !run.cancelled.isCompleted)
                run.finished.complete(Unit)
                yield()
                check(first.file.isFile)
                return@withWorkspace
            }
            if (mode == "split-prepared") {
                run.prepareSplit()
                check(run.preparedInput?.file == first.file && run.inputFile == first.file && run.copies == 0)
            } else if ("early" !in mode) {
                if (mode == "apk-stale") run.inputFile = root.resolve("missing.apk")
                run.receive(split)
                check(run.copies == 0 && run.inputFile == first.file) { "duplicated approved input: ${run.copies}" }
                run.forceKeepLocalInput = true
                run.receive(split)
                check(run.copies == 0 && run.inputFile == first.file)
            }
            val returned = run.currentSelectedApp
            run.onBack(dashboard)
            run.clearScreen()
            if (dashboard) onCleared() else updateSelectedApp(returned)
            withTimeout(3000) { run.cancelled.await() }
            run.finished.complete(Unit)
            yield()
            if (!dashboard) {
                only(first)
                check(label(current()) == R.string.apk_source_downloaded)
                if (mode.endsWith("review")) {
                    val retry = Run(Input(viewModelScope.async { submit(current()) }.await()),
                        root.resolve("retry").apply { mkdir() }, dispatcher)
                    retry.receive(false)
                    check(retry.copies == 0 && retry.inputFile == first.file)
                    retry.onBack(false)
                    updateSelectedApp(retry.currentSelectedApp)
                    retry.finished.complete(Unit)
                }
                if (mode.endsWith("replace")) choose()
            }
            check(first.file.isFile) { "setup deleted the active worker input" }
            check(first.file.readText() == "foreign")
        }
        if (mode == "apk-background") {
            withTimeout(3000) { while (first.file.exists()) yield() }
            check(owner.readText() == "foreign")
            return
        }
        withTimeout(3000) { while (run.tempDir.exists() || root.resolve("retry").exists()) yield() }
        check(run.inputFile == null)
        if (dashboard || mode.endsWith("replace")) check(!first.file.exists())
        if (!dashboard) {
            only(current())
            if (!mode.endsWith("replace")) check(current() == first)
            onCleared()
        }
        check(storageInputDir.listFiles()!!.isEmpty() && owner.readText() == "foreign")
    }
    suspend fun lifecycle() {
        choose()
        val first = current()
        only(first)
        when (mode) {
            "repeat" -> repeat(4) { choose(); check(current().file != first.file); only(current()) }
            "provenance" -> {
                updateSelectedApp(first.copy(version = "2"))
                only(current())
                check(label(current()) == R.string.apk_source_downloaded) { "download displayed as local" }
            }
            "other-source" -> {
                selectedApp = SelectedApp.Search
                check(!first.file.exists()) { "download retained after source switch" }
                val local = first.copy(file = storageInputDir.resolve("profile_input.apk").apply { writeText("local") })
                selectedApp = local
                check(label(local) == R.string.apk_source_local)
                check(label(first.copy(file = owner, temporary = false)) == R.string.apk_source_downloaded)
            }
            "reject-next" -> { choose(false); check(current() == first && marked.size == 1); only(first) }
            "handoff-return" -> {
                check(submit(first) == first)
                val preserved = first.copy(file = first.file.copyTo(storageInputDir.resolve("worker.apks")))
                check(first.file.delete())
                updateSelectedApp(preserved)
                check(label(current()) == R.string.apk_source_downloaded) { "lost provenance on patcher return" }
                only(preserved)
            }
            "handoff-pending" -> {
                inspected = CompletableDeferred(); decision = CompletableDeferred()
                selectDownloadedApp(original)
                val pending = pick
                withTimeout(5000) { inspected.await() }
                val target = viewModelScope.async { submit(first) }.await()
                decision.complete(true)
                pending.join()
                check(pending.isCancelled && target == current() && marked.size == 1) { "pending pick replaced submitted input" }
                only(first)
            }
            "handoff-busy", "handoff-clear" -> {
                val ready = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val submission = viewModelScope.async {
                    val target = submit(first) as SelectedApp.Local
                    ready.complete(Unit)
                    finish.await()
                    target.file.readText()
                }
                try {
                    withTimeout(5000) { ready.await() }
                    if (mode == "handoff-clear") onCleared() else choose()
                } finally { finish.complete(Unit) }
                check(submission.await() == "foreign")
                if (mode == "handoff-clear") {
                    check(!first.file.exists() && owner.readText() == "foreign")
                    return
                }
                only(current())
            }
            "interrupt" -> {
                inspected = CompletableDeferred(); decision = CompletableDeferred()
                selectDownloadedApp(original)
                val stale = pick
                withTimeout(5000) { inspected.await() }
                choose()
                stale.join()
                check(stale.isCancelled && marked.size == 2)
                only(current())
            }
            else -> error("unknown case")
        }
        onCleared()
        check(storageInputDir.listFiles()!!.isEmpty() && owner.readText() == "foreign")
    }
    fun directChoice(it: SelectedApp) {
        val vm = this
""" + section(screen, "                onBrowserStart = vm::cancelSourcePick,", "\n                }\n            )").split("onSelect = {", 1)[1] + r"""
    }
    suspend fun commitRace() {
        selectDownloadedApp(original)
        val approved = pick
        try {
            check(withTimeout(5000) { inspected.await() } == "foreign")
            decision.complete(true)
            withTimeout(5000) { committed.await() }
            check(marked == listOf(original) && selectedApp == SelectedApp.Search)
            check(!actionEnabled(true) && runCatching { submit(selectedApp) }.exceptionOrNull() is CancellationException)
            when (mode) {
                "commit-dismiss" -> dismissSourceSelector()
                "commit-download" -> selectDownloadedApp(original)
                "commit-plugin" -> launchSourcePick("plugin") { selectedApp = SelectedApp.Download }
                "commit-storage" -> requestLocalSelection()
                "commit-browser" -> cancelSourcePick()
                "commit-direct" -> directChoice(SelectedApp.Download)
                else -> error("unknown commit race")
            }
            check(approved.isActive && sourcePick === approved && showSourceSelector &&
                selectedApp == SelectedApp.Search && storageSelectionChannel.tryReceive().isFailure) {
                "source changed after usage committed"
            }
            resumeUsage.complete(Unit)
            withTimeout(5000) { approved.join() }
            check(!approved.isCancelled && marked == listOf(original) && !showSourceSelector && errors == 0)
            only(current())
            showSourceSelector()
            directChoice(SelectedApp.Download)
            check(!showSourceSelector && selectedApp == SelectedApp.Download && storageInputDir.listFiles()!!.isEmpty())
        } finally {
            resumeUsage.complete(Unit)
            sourcePick?.cancelAndJoin()
            approved.cancelAndJoin()
            onCleared()
        }
    }
    suspend fun manualWorker() {
        val split = "split" in mode
        val pooled = "pooled" in mode || mode == "manual-worker"
        val durable = mode.endsWith("durable")
        val back = mode.endsWith("back")
        val cancel = mode.endsWith("cancel")
        if (split) {
            java.util.zip.ZipOutputStream(owner.outputStream()).use { zip ->
                for (entry in listOf("base.apk", "config.en.apk")) {
                    zip.putNextEntry(java.util.zip.ZipEntry(entry))
                    zip.write(entry.toByteArray())
                    zip.closeEntry()
                }
            }
        }
        val expected = owner.readBytes()
        if (durable) {
            selectedApp = SelectedApp.Local("pkg", "1", owner, false)
        } else {
            if (pooled) SharedApkFiles.deduplicate(emptyList(), original.directory)
            val blob = SharedApkFiles.resolve(owner)
            check((blob != owner) == pooled && blob.isFile)
            val raw = owner.copyTo(splitWorkspace.resolve("manual.apk"))
            val staged = raw.materializeStagedInput(splitWorkspace)
            check(staged.readBytes().contentEquals(expected) && staged != blob && (staged != raw) == pooled)
            val local = SelectedApp.Local("pkg", "1", staged, true)
            trackTemporaryLocalCleanup(local)
            verdict = "allowed"
            decision.complete(true)
            handleSelectedStorageApk(local)
            if (pooled) {
                check(owner.delete())
                checkNotNull(CacheCleanupGuard.runIfIdle { SharedApkFiles.deduplicate(emptyList(), original.directory) })
                check(!blob.exists())
            }
            check(label(current()) == R.string.apk_source_local && current().file != staged)
        }
        val approved = current()
        val submitted = viewModelScope.async { submit(approved) }.await()
        val dispatcher = currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor] as CoroutineDispatcher
        val run = Run(Input(submitted), root.resolve("work").apply { mkdir() }, dispatcher)
        if (mode == "manual-worker") run.receive(false)
        if (split) run.prepareSplit()
        if (back || cancel) run.onBack(cancel)
        if (mode.endsWith("setup")) onCleared()
        run.clearScreen()
        if (back) updateSelectedApp(run.currentSelectedApp) else if (!mode.endsWith("setup")) onCleared()
        if (back || cancel) withTimeout(3000) { run.cancelled.await() }
        yield()
        check(run.cancelled.isCompleted == (back || cancel))
        check(approved.file.isFile) { "approved input removed before worker read" }
        PatcherWorkspaceGate.withWorkspace {
            if (!cancel) {
                if (split) {
                    val prepared = SharedApkFiles.resolve(requireNotNull(run.preparedInput).file)
                    check(prepared.readBytes().contentEquals(expected))
                } else run.receive(false)
                check(requireNotNull(run.inputFile).readBytes().contentEquals(expected))
                check(run.currentSelectedApp == approved && approved.file.readBytes().contentEquals(expected))
            }
            run.finished.complete(Unit)
            yield()
            check(approved.file.readBytes().contentEquals(expected)) { "released before workspace exit" }
        }
        PatcherWorkspaceGate.withWorkspace { }
        if (back) {
            check(current() == approved && approved.file.readBytes().contentEquals(expected))
            onCleared()
        }
        check(approved.file.exists() == durable && storageInputDir.listFiles()!!.isEmpty())
        check(run.tempDir.listFiles().isNullOrEmpty() && marked.isEmpty())
        if (!pooled) check(owner.readBytes().contentEquals(expected))
    }
    private data class BatchPatchItem(val packageName: String, val input: SelectedApp.Local?)
    private inner class Batch(val target: BatchPatchItem) {
        val fs = this; val tempDir = splitWorkspace; val uiTempDir = storageInputDir
        val state = MutableStateFlow(this); val items = listOf(target)
        val manualQueue = this; val entries = MutableStateFlow(emptyList<Any>())
        val coordinator = this; val architectureCheck = abi
        var localAttachment: Job? = null; var attachmentEntry: Any? = null
        var attachTarget: String? = "selected"; var applyingAttachment = false
        var published: SelectedApp.Local? = null
        fun attachmentItem(key: String?) = target.takeIf { key != null }
        fun cancelPluginAction() {}
        fun copyToWorkspace(source: File) = source.copyTo(tempDir.resolve("stage.apks"))
        fun ownWorkspaceFile(file: File, replacing: File? = null) {}
        fun deleteOwnedFile(file: File) { check(file.delete()) }
        fun attachSource(item: BatchPatchItem, local: SelectedApp.Local): BatchPatchItem? = item.copy(input = local)
        fun replacePreflightAttachment(row: BatchPatchItem, previous: BatchPatchItem) = false
        fun finishAttachment(item: BatchPatchItem, row: BatchPatchItem?, entry: Any?, owned: File?) {
            published = checkNotNull(row?.input)
        }
""" + section("ui/viewmodel/BatchPatcherViewModel.kt", "    private fun attachLocalApk(", "    private fun cancelPluginAction()") + r"""
    }
    private suspend fun batchSplit() {
        val prior = storageInputDir.resolve("prior.apk").apply { writeText("prior") }
        val over = mode == "batch-split-aggregate"
        aggregateBundle(owner, over)
        val bytes = owner.readBytes()
        val batch = Batch(BatchPatchItem("test.splits", SelectedApp.Local("test.splits", "1", prior, false)))
        batch.selectDownloadedApp(original)
        val attachment = viewModelScope.coroutineContext.job.children.single()
        withTimeout(5000) { attachment.join() }
        check(owner.readBytes().contentEquals(bytes) && splitWorkspace.listFiles()!!.isEmpty())
        check(batch.localAttachment == null && !batch.applyingAttachment && abi.warning.value == null)
        if (over) {
            check(lastUsed == 7 && marked.isEmpty() && batch.published == null) { "batch published oversized split: $lastUsed" }
            check(errors == 1 && prior.readText() == "prior" && storageInputDir.listFiles()!!.single() == prior)
        } else {
            check(errors == 0 && lastUsed == 8 && marked.single() == original)
            check(checkNotNull(batch.published).file.readBytes().contentEquals(bytes))
        }
    }
    private suspend fun savedSplit() {
        if (racing) loadProfile()
        val aggregate = mode == "saved-split-aggregate"
        val exact = mode == "saved-split-exact"
        val unsupported = aggregate || mode == "saved-split-ratio"
        val prior = SelectedApp.Local("pkg", "0", storageInputDir.resolve("old.apk").apply { writeText("old") }, true)
        selectedApp = prior
        if (aggregate || exact) aggregateBundle(owner, aggregate)
        else ZipOutputStream(owner.outputStream()).use { outer ->
            outer.putNextEntry(ZipEntry("base.apk"))
            if (racing) {
                // The row still says "1". The approved base supplies both version fields.
                val base = com.reandroid.arsc.chunk.xml.AndroidManifestBlock().apply {
                    getOrCreateElement("manifest"); packageName = "test.splits"; versionCode = 47; versionName = "2.7"
                    refreshFull()
                }
                ZipOutputStream(object : FilterOutputStream(outer) { override fun close() = flush() }).use {
                    it.putNextEntry(ZipEntry("AndroidManifest.xml")); it.write(base.bytes)
                }
            } else outer.write(apk())
            outer.putNextEntry(ZipEntry("split_config.x86.apk"))
            ZipOutputStream(object : FilterOutputStream(outer) {
                override fun close() = flush()
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            }).use { split ->
                split.setLevel(0)
                split.putNextEntry(ZipEntry("AndroidManifest.xml")); split.write(manifest("test.splits", "config.x86"))
                split.putNextEntry(ZipEntry(if (mode == "saved-split-inspect-cancel") "classes.dex" else "lib/x86/libsample.so")); split.write(1)
                if (unsupported) {
                    val zeros = ByteArray(1024 * 1024)
                    split.putNextEntry(ZipEntry("assets/padding").apply {
                        method = ZipEntry.STORED
                        size = 64L * zeros.size
                        crc = CRC32().apply { repeat(64) { update(zeros) } }.value
                    })
                    repeat(64) { split.write(zeros) }
                }
            }
        }
        val bytes = owner.readBytes()
        check(SplitApkPreparer.isSplitArchive(owner)) { "split not detected" }
        val admitted = checkNotNull(DownloadedAppFiles.validateDownload(owner, pm::getPatchInputInfo))
        check(admitted.first == owner && admitted.second.packageName == "test.splits")
        if (unsupported && !aggregate) ZipFile(owner).use { zip ->
            val error = runCatching { SplitApkPreparer.requireSupportedSplitEntry(zip.getEntry("split_config.x86.apk")) }.exceptionOrNull()
            check(error?.message?.contains("suspiciously compressed") == true) { "${zip.getEntry("split_config.x86.apk").compressedSize}: $error" }
        }
        if (mode == "saved-split-inspect-cancel") pm.cancelInspection = true
        selectDownloadedApp(original)
        val job = pick
        try {
            if (!unsupported && !exact && !pm.cancelInspection) {
                val warning = withTimeout(5000) { abi.warning.filterNotNull().first() }
                check(warning.apk == listOf("x86") && !CacheCleanupGuard.isCacheInUse)
                check(current() == prior && lastUsed == 7 && marked.isEmpty())
                if (racing || mode == "saved-split-approve") warning.decision.complete(true) else job.cancel()
            }
            withTimeout(5000) { job.join() }
            check(owner.readBytes().contentEquals(bytes) && (racing || splitWorkspace.listFiles()!!.isEmpty()))
            check(!CacheCleanupGuard.isCacheInUse && abi.warning.value == null)
            if (racing || mode == "saved-split-approve" || exact) {
                check(lastUsed == 8 && marked == listOf(original) && errors == 0 && !showSourceSelector)
                check(current().file.readBytes().contentEquals(bytes) && current().file.parentFile == storageInputDir)
                check(storageInputDir.listFiles()!!.single() == current().file)
                if (racing) raceDownloadedPreview(bytes)
            } else {
                check(lastUsed == 7 && marked.isEmpty() && current() == prior && showSourceSelector) {
                    "unexpected publication: lastUsed=$lastUsed marks=${marked.size} old=${current() == prior}"
                }
                check(prior.file.readText() == "old" && storageInputDir.listFiles()!!.single() == prior.file)
                check(job.isCancelled == !unsupported && errors == if (unsupported) 1 else 0)
                check(inspected.isCompleted == (mode == "saved-split-cancel"))
            }
        } finally { job.cancelAndJoin(); onCleared() }
    }
    private val persistConfiguration = false
    private var profileLoadJob: Job? = null
    private var selectionLoadJob: Job? = null
    private val savedConfigurationLoadJob: Job? = null
    private suspend fun Job?.awaitRepatchSelection() = this?.join()
    private var configurationUpdateJob: Job? = null
    private var optionsLoadJob: Job? = null
    private var uneditedOptions: PatchProfilePayload? = null
    private var pendingMorpheOptions: PatchProfilePayload? = null
    private val rememberedBundleSelections = mutableMapOf<Int, Set<String>>()
    private fun rememberBundleSelections(value: PatchSelection) { rememberedBundleSelections.putAll(value) }
    private var editedBuilds: PatchSelection = emptyMap()
    private var optionResetScopes = emptySet<Pair<Int, String?>>()
    private val patchOptionInputManager = this
    private var held = emptySet<String>()
    private var releasedEarly = false
    private var reserved = emptySet<String>()
    inner class Reservation(val paths: Set<String>) {
        init { reserved += paths }
        fun releaseAll() { reserved -= paths }
    }
    fun pendingInputOwnership(initiallyReferenced: Set<String>) = Reservation(initiallyReferenced)
    fun pendingInputsIn(value: Any?) = setOf("attachment").filterTo(mutableSetOf()) { it in value.toString() }
    fun accept(value: Set<String>) { held += value }
    fun reconcile(value: Set<String>) {
        if (held.any { it !in value && it !in reserved }) releasedEarly = true
        held = value
    }
    internal inner class Scope(val bundles: List<Scoped> = listOf(Scoped())) {
        val app = selectedApp
        val allowIncompatible = false
    }
    private val scopedPatchConfiguration = MutableStateFlow<Scope?>(Scope())
    private fun isCurrentPatchConfiguration(scope: Scope) = true
    private var scopeGate: CompletableDeferred<Unit>? = null
    private suspend fun awaitScopedBundles(): Scope {
        scopeGate?.await()
        if (mode.endsWith("aborted")) throw CancellationException("cancel before edit")
        return if (racing) checkNotNull(scopedPatchConfiguration.value).also { check(it.app == selectedApp) } else Scope()
    }
    private fun Options.mergePickerEdits(value: Options, bundles: List<Scoped>, resets: Set<Int>, patches: PatchSelection) = value
    private fun getOptionsFiltered(bundles: List<Scoped>) = options
    private fun restorePendingOptions(bundles: List<Scoped>) {
        if (uneditedOptions != null) replaceOptions(Configuration().options)
    }
    private val json = object {
        fun encodeToString(value: String) = value
        inline fun <reified T> decodeFromString(value: String) = value as T
    }
    private val _profileLaunchState = MutableStateFlow<ProfileLaunchState?>(null)
""" + section(vm, "    var options: Options", "    private val pendingOptionInputOwnership") + section(
    vm, "    private fun replaceOptions(", "    data class RemovedPatchesNotice"
) + section(vm, "    private var selectionState:", "    private val shouldLoadPersistedSelection") + section(
    vm, "    data class ProfileLaunchState(", "    enum class Error("
) + section(vm, "    internal suspend fun awaitPatchConfiguration(", "    internal fun isCurrentPatchConfiguration(").replace(
    "ScopedPatchConfiguration", "Scope"
) + section(vm, "    fun updateConfiguration(", "            if (!persistConfiguration || !persistState)").replace(
    "this@SelectedAppInfoViewModel", "this@Picker"
).replace("Dispatchers.Main", "Dispatchers.Unconfined").replace("Dispatchers.Default", "Dispatchers.Unconfined") + section(
    vm, "                optionsRepository.saveOptions(", "    fun updateSelectedApp("
).split("\n", 2)[2] + r"""
    private val installerManager = InstallerManager()
    private val rootInstaller = object { fun hasRootAccess() = !mode.endsWith("-noRoot") }
    private val prefs = object {
        val chooseInstallerPerInstall = object {
            fun getBlocking() = !mode.endsWith("-configured")
            fun get() = getBlocking()
        }
    }
    private suspend fun PM.getPreviewInputInfo(file: File, cache: () -> File): PackageInfo? {
        check(racing)
        val dir = cache()
        val info = SplitArchiveDisplayResolver.resolvePackageInfo(file, dir, this) {}
        if (dir.name.startsWith("submit-")) {
            check(info == previewRead.await())
            submitRead.complete(file)
            resumeSubmit.await()
        }
        return info
    }
    private suspend fun raceDownloadedPreview(bytes: ByteArray) = withTimeout(5000) {
        val approved = current()
        val expected = previewRead.await()
        check(expected.packageName == "test.splits" && expected.versionName == "2.7" && expected.code == 47L)
        check(approved.temporary && approved.file != owner && isDownloadedSource(approved))
        check(owner.delete())
        scopedPatchConfiguration.value = Scope()
        val submission = async { getPatcherParams().selectedApp }
        try {
            check(submitRead.await() == approved.file && selectedAppInfo == null && submission.isActive)
            resumePreview.complete(Unit)
            checkNotNull(previewJob).join()
            check(selectedAppInfo == expected && submission.isActive)
            val changed = mode.endsWith("replace")
            if (changed) {
                val other = current().file.copyTo(storageInputDir.resolve("other.apks"))
                selectedApp = current().copy(file = other)
                check(!approved.file.exists() && current().file == other && !isDownloadedSource(current()))
            }
            resumeSubmit.complete(Unit)
            val result = runCatching { submission.await() }
            if (changed) {
                val error = result.exceptionOrNull()
                check(error is CancellationException && error.message == "APK selection changed")
            } else {
                check(result.getOrNull() === approved && current() === approved) {
                    "unchanged downloaded split cancelled: ${result.exceptionOrNull()} code=${approved.versionCode} to ${current().versionCode}"
                }
                check(isDownloadedSource(approved))
            }
            val target = current()
            check(target.packageName == expected.packageName && target.version == expected.versionName &&
                target.versionCode == expected.code && target.resolved && target.temporary)
            scopedPatchConfiguration.value = Scope()
            check(async { getPatcherParams().selectedApp }.await() === target)
            check(target.file.readBytes().contentEquals(bytes) && temporaryLocalCleanupPaths == setOf(target.file.absolutePath))
            check(marked == listOf(original) && lastUsed == 8 && errors == 0 && !showSourceSelector)
            check(splitWorkspace.listFiles()!!.single().name.startsWith("preview-"))
        } finally {
            resumePreview.complete(Unit)
            resumeSubmit.complete(Unit)
            previewJob?.join()
            submission.cancelAndJoin()
        }
    }
    // Keep the real profile lookup, initialization barrier, APK check, installer decision and submitted fields.
""" + section(vm, "    val hasRoot = rootInstaller.hasRootAccess()", "        // Code adapted from Morphe") + r"""
    }
""" + section(vm, "    fun selectPatchMode(", "    var installedAppData:") + section(
    vm, "    suspend fun getPatcherParams()", "        val globalSignatureWorkflow ="
) + section(vm, "        val (target, bundles, allowIncompatible) = awaitPatchConfiguration()", "        val rememberedWorkflow =").replace(
    "val (target, bundles, allowIncompatible) = awaitPatchConfiguration()", "val target = awaitPatchConfiguration().app"
) + params.split("            selectedPatches =", 1)[0] + section(
    vm, "            profileInstallerToken = profileInstallerToken,", "            injectSignatureMetadata ="
) + params[params.index("            useMount = usingMountInstall,"):] + r"""
    private val lookup = CompletableDeferred<PatchProfile?>()
    private val lookupStarted = CompletableDeferred<Unit>()
    private val patchProfileRepository = this
    private suspend fun getProfile(id: Int): PatchProfile? {
        lookupStarted.complete(Unit)
        return lookup.await()
    }
    private fun awaitReady() {}
""" + section(vm, "    private fun loadProfileConfiguration(", "            val sourcesList = bundleRepository.sources.first()").replace(
    "Dispatchers.Default", "Dispatchers.Unconfined"
).replace("Dispatchers.Main", "Dispatchers.Unconfined").replace("R.string.patch_profile_launch_error", "0") + r"""
        val workingProfile = profile
        val scopedBundles = listOf(Scoped())
        val sources = listOf(1)
        val remappedPayload = object {
            fun toConfiguration(bundles: List<Scoped>, sources: List<Int>, forPicker: Boolean): Configuration {
                check(forPicker)
                return Configuration()
            }
        }
""" + section(vm, "            autoPatchProfile = profile.autoPatch", "            if (configuration.missingBundles.isNotEmpty())").replace(
    "Dispatchers.Main", "Dispatchers.Unconfined"
) + r"""
        }
    }
    private suspend fun loadProfile(revision: Int = 1) {
        lookup.complete(PatchProfile(revision))
        loadProfileConfiguration(1, Job().apply { complete() })
        withTimeout(5000) { checkNotNull(profileLoadJob).join() }
        val launch = checkNotNull(_profileLaunchState.value)
        check(launch.profile.revision == revision && launch.missingBundles == setOf(2) && launch.changedBundles == setOf(3))
    }
    private fun checkEdits(expected: Options) {
        check(options == expected && selectionState == SelectionState.Customized(chosenPatches)) {
            "after reload options=$options selection=$selectionState"
        }
        check(editedBuilds == mapOf(1 to setOf("phone")) && uneditedOptions == null && pendingMorpheOptions == "deferred")
        check(!shouldAutoPatchProfile() && !shouldAutoLaunchProfile())
        check(_profileLaunchState.value!!.let { it.options == expected && it.selection == chosenPatches })
    }
    private suspend fun installerChoice() {
        val kind = mode.substringAfterLast('-')
        val mount = kind in setOf("fresh", "mount", "restoreMount")
        val token = when (kind) {
            "mount", "restoreMount", "prompt", "configured" -> "Internal"
            "none" -> "None"
            else -> "AutoSaved"
        }
        val auto = kind !in setOf("prompt", "configured")
        val profile = PatchProfile(1, installerToken = token, autoInstall = auto)
        current().file.writeText("apk")
        val picker = if (kind.startsWith("restore")) {
            lookup.complete(profile)
            loadProfile()
            check(usingMountInstall != mount)
            selectPatchMode(mount)
            markProfileAutoLaunchConsumed()
            Picker(root, mode, viewModelScope, savedStateHandle.toMutableMap(), saved.toMutableMap()).also {
                check(it.usingMountInstall == mount && !it.shouldAutoLaunchProfile())
            }
        } else this
        with(picker) {
            val preview = Job()
            loadProfileConfiguration(1, preview)
            check(!lookupStarted.isCompleted && checkNotNull(profileLoadJob).isActive)
            if (kind == "default" || kind == "mount" || kind == "switch") {
                check(!usingMountInstall)
                if (kind == "switch") selectPatchMode(true)
                selectPatchMode(mount)
                check(usingMountInstall == mount)
            }
            preview.complete()
            withTimeout(5000) { lookupStarted.await() }
            if (kind == "lookup") selectPatchMode(false)
            lookup.complete(profile)
            if (kind == "after") {
                checkNotNull(profileLoadJob).join()
                check(usingMountInstall)
                selectPatchMode(false)
            }
            val submitted = withTimeout(5000) { getPatcherParams() }
            check(_profileLaunchState.value?.profile === profile && submitted.selectedApp == current() && pm.reads > 0)
            val expected = token.takeIf { kind == "fresh" || kind == "configured" }
            check(usingMountInstall == mount && submitted.useMount == mount && submitted.profileInstallerToken == expected &&
                submitted.autoInstall == (expected != null && auto)) {
                "picker=$usingMountInstall submitted=${submitted.useMount} token=${submitted.profileInstallerToken} auto=${submitted.autoInstall}"
            }
            onCleared()
        }
        if (picker !== this) onCleared()
    }
    private suspend fun submitRestoredOptions() {
        loadProfile()
        markProfileAutoLaunchConsumed()
        val kind = mode.substringAfterLast('-')
        val prior = kind == "prior"
        if (prior) updateConfiguration(chosenPatches, values("chosen", "prior"), initialSelection = originalPatches).join()
        val restored = Picker(root, mode, viewModelScope, savedStateHandle.toMutableMap(), saved.toMutableMap())
        restored.raceSubmission(kind, prior)
        restored.onCleared()
        onCleared()
    }
    private suspend fun raceSubmission(kind: String, prior: Boolean) {
        val preview = Job()
        loadProfileConfiguration(1, preview)
        val loader = checkNotNull(profileLoadJob)
        val profile = PatchProfile(2)
        val initial = if (prior) chosenPatches else originalPatches
        val patches = if (kind == "empty") emptyMap() else initial
        val expected = values(if (prior) "chosen" else "original", "attachment")
        val before = options
        val invalid = kind in setOf("invalid", "cancelLoad", "cancelPreview")
        val cancelled = kind == "cancelEdit"
        val earlyPreview = kind in setOf("preview", "cancelPreview")
        if (!earlyPreview) {
            preview.complete()
            withTimeout(5000) { lookupStarted.await() }
        }
        if (kind == "loaded") {
            lookup.complete(profile)
            withTimeout(5000) { loader.join() }
        } else check(loader.isActive && selectionState == SelectionState.Customized(emptyMap(), fromRecord = true))
        val edit = updateConfiguration(patches, expected, pendingInputs = setOf("attachment"), initialSelection = initial)
        val submit = viewModelScope.async {
            awaitPatchConfiguration()
            selectionState to options
        }
        // Both jobs run on the runBlocking queue; drain the edit before releasing the loader.
        yield()
        val previousSelection = if (prior) SelectionState.Customized(chosenPatches) else null
        val waiting = edit.isActive && profilePickerEdits?.selection == previousSelection
        val inputProtected = "attachment" in held || "attachment" in reserved
        if (cancelled) edit.cancelAndJoin()
        if (kind == "cancelPreview") preview.cancel() else preview.complete()
        if (kind == "cancelLoad") loader.cancel()
        lookup.complete(profile.takeUnless { kind == "invalid" })
        try {
            withTimeout(5000) { loader.join(); edit.join(); submit.join() }
            check(inputProtected && reserved.isEmpty()) { "attachment ownership lost or leaked" }
            if (invalid) {
                check(edit.isCancelled && submit.isCancelled && profilePickerEdits == null && options == before &&
                    _profileLaunchState.value == null) { "failed load accepted edit or submission" }
                return
            }
            if (cancelled) {
                check(edit.isCancelled && profilePickerEdits == null && options == Configuration().options) { "cancelled edit committed" }
                return
            }
            val state = SelectionState.Customized(patches, fromRecord = !prior && kind != "empty")
            check(!submit.isCancelled && !edit.isCancelled && selectionState == state && options == expected) {
                "submit selection=$selectionState options=$options"
            }
            check(submit.await() == (state to expected)) { "submission overtook edit" }
            check(kind == "loaded" || waiting) { "edit published before load" }
            check(!releasedEarly && "attachment" in held && pendingMorpheOptions == "deferred")
            check(runCatching { lostDuringSubmit() }.exceptionOrNull() is ProfileSourceRequired)
            val reopened = Picker(root, mode, viewModelScope, savedStateHandle.toMutableMap(), saved.toMutableMap())
            reopened.loadProfile(3)
            check(reopened.showSourceSelector && reopened.requiresSourceSelection)
            reopened.choose()
            check(!reopened.requiresSourceSelection && reopened.current().file.readText() == "foreign")
            check(reopened.selectionState == state && reopened.options == expected && reopened.pendingMorpheOptions == "deferred")
            check(reopened._profileLaunchState.value!!.let { it.selection == patches && it.options == expected })
            reopened.onCleared()
        } finally { loader.cancelAndJoin(); edit.cancelAndJoin(); submit.cancelAndJoin() }
    }
    private suspend fun restoreRequiredOptions() {
        loadProfile()
        check(selectionState == SelectionState.Customized(originalPatches, fromRecord = true))
        check(options == Configuration().options && shouldAutoPatchProfile())
        markProfileAutoLaunchConsumed()
        val expected = if (mode.endsWith("empty")) emptyMap() else values("chosen", "edited")
        val previous = values("chosen", "before Required Options")
        val edit = updateConfiguration(chosenPatches, previous, initialSelection = originalPatches)
        edit.join()
        val aborted = mode.endsWith("aborted")
        check(edit.isCancelled == aborted)
        if (!aborted) {
            check(options == previous && selectionState == SelectionState.Customized(chosenPatches))
            updateConfiguration(chosenPatches, expected, initialSelection = chosenPatches).join()
            check(options == expected)
        }
        check(runCatching { lostDuringSubmit() }.exceptionOrNull() is ProfileSourceRequired)
        check(errors == 1 && requiresSourceSelection && showSourceSelector)
        errors = 0
        val approved = mode.endsWith("approved")
        if (approved) choose()
        val restored = Picker(root, mode, viewModelScope, savedStateHandle.toMutableMap(), saved.toMutableMap())
        check(restored.requiresSourceSelection != approved && restored.showSourceSelector != approved)
        check(restored.selectedApp == selectedApp && (restored.selectedApp is SelectedApp.Search) != approved)
        check(restored.options == if (aborted) Configuration().options else expected)
        restored.loadProfile(2)
        if (aborted) {
            check(restored.selectionState == SelectionState.Customized(originalPatches, fromRecord = true))
            check(restored.options == Configuration().options && !restored.shouldAutoLaunchProfile())
        } else {
            if (mode.endsWith("cancelled")) {
                restored.selectDownloadedApp(restored.original)
                val job = restored.pick
                withTimeout(5000) { restored.inspected.await() }
                job.cancelAndJoin()
                check(restored.requiresSourceSelection && restored.showSourceSelector && restored.marked.isEmpty())
            } else if (mode.endsWith("replacement") || approved) {
                if (!approved) restored.choose()
                check(!restored.requiresSourceSelection && !restored.showSourceSelector)
                val target = restored.current()
                check(target.file.readText() == "foreign")
                check(viewModelScope.async { restored.submit(target) }.await() == target)
            }
            restored.restorePendingOptions(listOf(Scoped()))
            restored.checkEdits(expected)
        }
        onCleared()
        restored.onCleared()
    }
    private fun lostDuringSubmit() {
        val target = current()
        val actualPackage: String? = packageName.takeIf { target.file.isFile }
""" + section(vm, "            if (target.packageName != packageName || actualPackage", "        val profileInstallerToken =").rsplit("}", 1)[0] + r"""
    }
    suspend fun restoreProfile() {
        loadProfile()
        if (!mode.endsWith("initial")) {
            check(shouldAutoPatchProfile() && !current().file.exists())
            check(runCatching { lostDuringSubmit() }.exceptionOrNull() is ProfileSourceRequired)
            check(errors == 1 && !shouldAutoLaunchProfile())
            errors = 0
        }
        check(requiresSourceSelection && showSourceSelector && selectedApp is SelectedApp.Search)
        val kind = mode.substringAfterLast('-')
        when (kind) {
            "cancel" -> {
                selectDownloadedApp(original)
                val job = pick
                withTimeout(5000) { inspected.await() }
                job.cancelAndJoin()
                check(job.isCancelled && marked.isEmpty() && storageInputDir.listFiles()!!.isEmpty())
            }
            "download" -> choose()
            "decline" -> choose(false)
            "storage", "invalid", "initial" -> {
                val file = splitWorkspace.resolve("replacement.apk").apply { writeText("replacement") }
                val staged = SelectedApp.Local(if (mode.endsWith("invalid")) "other" else packageName, "1", file, true)
                trackTemporaryLocalCleanup(staged)
                verdict = "allowed"
                decision.complete(true)
                handleSelectedStorageApk(staged)
                check(!file.exists() && errors == if (mode.endsWith("invalid")) 1 else 0)
            }
        }
        val approved = kind in listOf("storage", "download", "initial")
        check(showSourceSelector != approved && (selectedApp is SelectedApp.Local) == approved)
        val restored = Picker(root, mode, viewModelScope, savedStateHandle.toMutableMap(), saved.toMutableMap())
        restored.loadProfile()
        check(restored.selectedApp == selectedApp && owner.readText() == "foreign")
        check(restored.showSourceSelector != approved && restored.requiresSourceSelection != approved) {
            "restored chooser=${restored.showSourceSelector} required=${restored.requiresSourceSelection}"
        }
        check(!restored.shouldAutoPatchProfile() && restored.shouldAutoLaunchProfile() == mode.endsWith("initial")) {
            "restored auto launch=${restored.shouldAutoLaunchProfile()} patch=${restored.shouldAutoPatchProfile()}"
        }
        onCleared()
        if (approved) {
            val local = restored.current()
            val download = mode.endsWith("download")
            check(restored.isDownloadedSource(local) == download)
            check(local.file.readText() == if (download) "foreign" else "replacement")
            check(viewModelScope.async { restored.submit(local) }.await() == local)
        }
        restored.onCleared()
        check(storageInputDir.listFiles()!!.isEmpty() && owner.readText() == "foreign")
    }
    // Recompose with production effect keys. Count only launches that pass the real submit guard.
    private suspend fun profileEffect() = coroutineScope {
        val kind = mode.substringAfterLast('-')
        current().file.writeText("profile")
        var vm = this@Picker
        var keys: List<Any?>? = null
        var effect: Job? = null
        val actions = mutableListOf<String>()
        fun LaunchedEffect(vararg next: Any?, block: suspend CoroutineScope.() -> Unit) {
            if (keys == next.toList()) return
            keys = next.toList()
            effect?.cancel()
            effect = launch(start = CoroutineStart.UNDISPATCHED, block = block)
        }
        fun compose(ready: Boolean, reload: Boolean = false, manual: Boolean = false) {
            val profileLaunchState = vm._profileLaunchState.value
            val checkingPatch = false; val submittingPatch = false
            val patchConfigurationReady = ready; val reloadingBundles = reload
            fun resolveNavigationVersion(app: SelectedApp) = app
            fun onPatchSelectorClick(app: SelectedApp, patches: PatchSelection?, options: Options) {
                check(app == vm.selectedApp && options == vm.options)
                actions += "selector"
            }
""" + section(screen, "    val bundlesLoading =", "    val selectedBundleUid by") + launch_guard + r"""
            actions += if (manual) "manual" else "auto"
        }
        if (manual) launchPatchFlow()
""" + section(screen, "    LaunchedEffect(profileLaunchState,", "    Scaffold(") + r"""
        }
        val early = kind == "readyFirst" || kind == "manual"
        compose(early, manual = kind == "manual")
        if (kind == "selector") lookup.complete(PatchProfile(1, autoPatch = false))
        loadProfile()
        check(_profileLaunchState.value != null)
        if (kind in listOf("cancel", "replace", "lateManual")) compose(false)
        if (kind in listOf("cancel", "cancelReady")) {
            showSourceSelector()
            dismissSourceSelector()
        }
        if (kind == "metadata") updateSelectedApp(current().copy(versionCode = 42L))
        if (kind in listOf("replaceReady", "replace")) {
            updateSelectedApp(current().copy(file = root.resolve("other.apk"), temporary = true))
        }
        if (kind == "restore") {
            markProfileAutoLaunchConsumed()
            vm = Picker(root, mode, viewModelScope, savedStateHandle.toMutableMap(), saved.toMutableMap())
            vm.loadProfile()
        }
        if (kind in listOf("disposed", "pendingManual", "pendingCancel", "scopeWait")) {
            // A stale ready emission can precede the new APK's actual scope.
            val gate = CompletableDeferred<Unit>()
            scopeGate = gate
            compose(true)
            check(effect?.isActive == true && actions.isEmpty()) { "did not wait for current scope" }
            when (kind) {
                "disposed" -> effect?.cancelAndJoin()
                "pendingManual" -> compose(true, manual = true)
                "pendingCancel" -> { showSourceSelector(); dismissSourceSelector() }
            }
            gate.complete(Unit)
            effect?.join()
        } else {
            compose(early || kind in listOf("reload", "cancel", "cancelReady", "replace", "replaceReady", "lateManual"),
                    reload = kind == "reload", manual = kind == "lateManual")
            if (kind in listOf("scopeLast", "reload")) {
                check(actions.isEmpty())
                check(vm.shouldAutoLaunchProfile()) { "request consumed while loading" }
            }
            compose(true)
            effect?.join()
            compose(false)
            compose(true)
            effect?.join()
        }
        val expected = when (kind) {
            "cancel", "cancelReady", "replace", "replaceReady", "restore", "disposed", "pendingCancel" -> emptyList()
            "manual", "lateManual", "pendingManual" -> listOf("manual")
            "selector" -> listOf("selector")
            else -> listOf("auto")
        }
        check(actions == expected) { "expected $expected got $actions" }
        if (kind != "disposed") check(!vm.shouldAutoLaunchProfile())
        vm.onCleared()
        if (vm !== this@Picker) onCleared()
    }
    private fun getCustomPatches(bundles: List<Scoped>, allowIncompatible: Boolean) = chosenPatches
    suspend fun run() {
        if (mode.startsWith("profile-restore-effect-")) return profileEffect()
        if (mode.startsWith("profile-restore-installer-")) return installerChoice()
        if (mode.startsWith("profile-restore-submit-")) return submitRestoredOptions()
        if (mode.startsWith("profile-restore-edits-")) return restoreRequiredOptions()
        if (mode.startsWith("profile-restore-")) return restoreProfile()
        if (mode.startsWith("shared-package-")) {
            val prior = SelectedApp.Local("pkg", "0", storageInputDir.resolve("old.apk").apply { writeText("old") }, true)
            selectedApp = prior
            bundle(owner, root = null)
            pool()
            val blob = SharedApkFiles.resolve(owner)
            val bytes = blob.readBytes()
            check(blob != owner && SplitApkPreparer.isSplitArchive(blob))
            decision.complete(true)
            selectDownloadedApp(original)
            val attempt = pick
            try {
                withTimeout(5000) { attempt.join() }
                check(pm.reads > 0 && !attempt.isCancelled && !CacheCleanupGuard.isCacheInUse)
                check(SharedApkFiles.resolve(owner) == blob && blob.readBytes().contentEquals(bytes))
                if (mode == "shared-package-match") {
                    check(inspected.isCompleted && lastUsed == 8 && marked == listOf(original) && errors == 0)
                    check(current().packageName == "test.splits" && current().file.readBytes().contentEquals(bytes))
                    check(storageInputDir.listFiles()!!.single() == current().file && !showSourceSelector)
                } else {
                    check(!inspected.isCompleted && lastUsed == 7 && marked.isEmpty() && current() == prior) {
                        "wrong package reached approval=${inspected.isCompleted} marks=${marked.size} retained=${current() == prior}"
                    }
                    check(showSourceSelector && errors == 1 && prior.file.readText() == "old")
                    check(storageInputDir.listFiles()!!.single() == prior.file)
                }
            } finally { attempt.cancelAndJoin(); onCleared() }
            return
        }
        if (mode.startsWith("preview-")) return Preview(root, mode).verify()
        if (mode.startsWith("batch-split-")) return withSmallSplitLimit { batchSplit() }
        if (mode == "saved-split-exact" || mode == "saved-split-aggregate") return withSmallSplitLimit { savedSplit() }
        if (mode.startsWith("saved-split-")) return savedSplit()
        if (mode.startsWith("compare-")) {
            owner.writeBytes(ByteArray(1024 * 1024) { it.toByte() })
            val approved = owner.copyTo(root.resolve("approved.apk"))
            val attempt = viewModelScope.launch(start = CoroutineStart.LAZY) {
                check(markUsedIfCurrent(original, approved))
            }
            var reads = 0
            SharedApkFiles.afterRead = {
                if (++reads == 2 && mode == "compare-cancel") attempt.cancel()
            }
            try {
                attempt.join()
                if (mode == "compare-cancel") {
                    check(attempt.isCancelled && marked.isEmpty())
                    check(reads == 2) { "comparison continued after cancellation: $reads reads" }
                } else check(reads > 2 && marked == listOf(original))
                check(CacheCleanupGuard.runIfIdle { true } == true)
            } finally { SharedApkFiles.afterRead = {} }
            return
        }
        if (mode.startsWith("manual-")) return manualWorker()
        if (mode.startsWith("race-")) return promotionRace()
        if (mode.endsWith("-restart") && mode.startsWith("warning-")) {
            val kind = mode.split("-")[1]
            val executable = File(System.getProperty("java.home"), "bin/java").path
            val child = ProcessBuilder(executable, "-cp", System.getProperty("java.class.path"), "MainKt",
                "abandon", root.absolutePath, "warning-$kind-abandon").redirectErrorStream(true).start()
            check(child.waitFor(20, java.util.concurrent.TimeUnit.SECONDS))
            val log = child.inputStream.bufferedReader().readText().trim()
            check(child.exitValue() == 0 && log.startsWith("pending ")) { log }
            val prior = storageInputDir.resolve(log.removePrefix("pending "))
            val pending = root.walk().single { it.isFile && it != prior && it != owner }
            check(pending.readText() == kind)
            splitWorkspace.resolve("patched.apk").writeText("scratch")
            check(PatchWorkspaceCleanup(splitWorkspace, root.resolve("batch")).pruneScratchFiles() == 1)
            check(pending.readText() == kind)
            restart()
            check(!pending.exists()) { "unapproved $kind survived restart: $pending" }
            check(prior.readText() == "foreign" && owner.readText() == "foreign")
            return
        }
        if (mode.startsWith("warning-")) return storageWarning()
        if (mode in listOf("pending-restart", "approved-restart", "promotion-failure")) {
            choose()
            val prior = current().file
            inspected = CompletableDeferred(); decision = CompletableDeferred()
            selectDownloadedApp(original)
            val attempt = pick
            try {
                check(withTimeout(5000) { inspected.await() } == "foreign")
                val pending = root.walk().single { it.isFile && it != prior && it != owner }
                check(pending.readText() == "foreign" && marked.size == 1)
                if (mode == "promotion-failure") {
                    check(pending.delete())
                    decision.complete(true); attempt.join()
                    check(errors == 1 && marked.size == 1 && current().file == prior)
                    only(current())
                } else if (mode == "pending-restart") {
                    // Observe the restart before any cancellation or finally block can clean up.
                    restart()
                    check(!pending.exists()) { "unapproved download survived restart: $pending" }
                    check(prior.readText() == "foreign" && current().file == prior)
                } else {
                    val link = java.nio.file.Files.createLink(root.resolve("identity").toPath(), pending.toPath())
                    decision.complete(true); attempt.join(); restart()
                    only(current())
                    check(java.nio.file.Files.isSameFile(link, current().file.toPath())) { "approved bytes recopied" }
                }
            } finally { attempt.cancelAndJoin(); onCleared() }
            return
        }
        if (mode.startsWith("commit-")) return commitRace()
        if (mode.startsWith("apk-") || mode.startsWith("split-")) return patcherLifecycle()
        if (mode in listOf(
            "repeat", "provenance", "other-source", "reject-next", "handoff-return",
            "handoff-busy", "handoff-pending", "handoff-clear", "interrupt"
        )) return lifecycle()
        if (mode == "pooled") pool()
        selectDownloadedApp(original)
        val pick = this.pick
        try {
            check(withTimeout(5000) { inspected.await() } == "foreign") { "inspected a reference instead of APK bytes" }
            check(!CacheCleanupGuard.isCacheInUse) { "cleanup blocked during user decision" }
            if (mode == "moved") checkNotNull(CacheCleanupGuard.runIfIdle { pool() })
            if (mode == "replacement") replace()
            if (mode == "changed") owner.writeText("changed")
            if (mode == "cancel") pick.cancel()
            if (mode == "dismiss-inspection") {
                dismissSourceSelector()
                decision.complete(true)
                pick.join()
                check(pick.isCancelled && marked.isEmpty() && !showSourceSelector && errors == 0)
                check(selectedApp == SelectedApp.Search && storageInputDir.listFiles()!!.isEmpty())
                return
            }
            decision.complete(mode != "decline")
            pick.join()
            check(!CacheCleanupGuard.isCacheInUse)
            if (mode in listOf("replacement", "changed", "late", "decline", "cancel")) {
                check(marked.isEmpty() && selectedApp == SelectedApp.Search && showSourceSelector) { "stale selection: $marked $selectedApp" }
                check(errors == if (mode == "decline" || mode == "cancel") 0 else 1)
                check(storageInputDir.listFiles()!!.isEmpty())
            } else {
                check(marked == listOf(original) && errors == 0 && !showSourceSelector)
                val local = current()
                if (mode == "retained") replace()
                check(local.file.isFile && local.file.readText() == "foreign") { "approved bytes lost" }
                check(local.temporary && local.file.parentFile == storageInputDir && local.file.extension == "apks")
            }
        } finally { pick.cancelAndJoin(); onCleared() }
    }
}

fun main(args: Array<String>) = runBlocking {
    if (args.first() == "abandon") {
        Picker(File(args[1]), args[2], this).storageWarning()
        return@runBlocking
    }
    val failed = args.filter { name ->
        val root = createTempDirectory("pick").toFile()
        try {
            Picker(root, name, this).run()
            check(root.resolve("ephemeral").listFiles()!!.isEmpty()) { "staged input leaked" }
            println("PASS $name")
            false
        } catch (e: Exception) {
            println("FAIL $name: $e")
            true
        } finally { root.deleteRecursively() }
    }
    check(failed.isEmpty()) { failed }
}
"""

# Exercise the actual Room update against both the approved row and a same-version replacement.
dao = (manager / "data/room/apps/downloaded/DownloadedAppDao.kt").read_text()
assert "suspend fun markUsedIfCurrent(" in dao
query = dao.split("suspend fun markUsedIfCurrent(")[0].rsplit('@Query("', 1)[1].split('"', 1)[0]
with sqlite3.connect(":memory:") as db:
    db.execute("CREATE TABLE downloaded_app(package_name, version, directory, last_used)")
    db.execute("INSERT INTO downloaded_app VALUES ('pkg', '1', 'new', 0)")
    params = dict(packageName="pkg", version="1", directory="old", newValue=7)
    assert db.execute(query, params).rowcount == 0, "marked a same-version replacement"
    params["directory"] = "new"
    assert db.execute(query, params).rowcount == 1
    assert db.execute("SELECT last_used FROM downloaded_app").fetchone() == (7,)

cases = ["compare-cancel", "compare-control", "manual-worker", "pending-restart", "approved-restart", "promotion-failure", "dedup", "replacement", "changed", "late", "retained", "pooled", "moved", "decline", "cancel"]
cases += [f"manual-{source}-{kind}-{action}" for source in ("plain", "pooled")
          for kind in ("apk", "split") for action in ("setup", "patcher", "cancel", "back")]
cases += ["manual-apk-durable", "manual-split-durable"]
cases += ["repeat", "provenance", "other-source", "reject-next", "handoff-return",
          "handoff-busy", "handoff-pending", "handoff-clear", "interrupt"]
cases += ["apk-back", "apk-review", "apk-replace", "apk-dashboard", "apk-early", "apk-early-dashboard", "apk-early-replace",
          "apk-background", "apk-stale", "split-back", "split-prepared", "split-dashboard"]
cases += ["dismiss-inspection", "commit-dismiss", "commit-download", "commit-plugin", "commit-storage",
          "commit-browser", "commit-direct"]
cases += [f"warning-{first}-{action}" for first in ("version", "fallback")
          for action in ("dismiss", "version", "fallback", "allowed", "missing", "active")]
cases += ["warning-version-restart", "warning-fallback-restart", "warning-fallback-failure",
          "warning-fallback-continue", "warning-version-durable", "warning-fallback-transferred", "warning-fallback-unowned"]
cases += [f"race-{kind}-{source}-{action}" for kind in ("fallback", "allowed")
          for source in ("local", "download") for action in ("patch", "save", "cancel")]
cases += [f"profile-restore-{kind}" for kind in ("storage", "download", "decline", "cancel", "invalid", "missing", "initial")]
cases += [f"profile-restore-effect-{kind}" for kind in (
    "scopeLast", "reload", "readyFirst", "cancel", "cancelReady", "replace", "replaceReady", "manual", "lateManual",
    "restore", "disposed", "selector", "pendingCancel", "pendingManual", "scopeWait", "metadata")]
cases += [f"profile-restore-installer-{kind}" for kind in (
    "default", "switch", "lookup", "restore", "mount", "restoreMount", "route", "fresh", "after", "noRoot", "none", "prompt", "configured")]
cases += [f"profile-restore-submit-{kind}" for kind in (
    "preview", "lookup", "loaded", "prior", "empty", "invalid", "cancelLoad", "cancelPreview", "cancelEdit")]
cases += [f"profile-restore-edits-{kind}" for kind in ("open", "replacement", "approved", "cancelled", "empty", "aborted")]
cases += ["shared-package-match", "shared-package-mismatch"]
cases += ["preview-invalid-shared", "preview-valid", "preview-cancel"]
cases += ["batch-split-aggregate", "batch-split-exact"]
cases += ["saved-split-submit-same", "saved-split-submit-replace"]
cases += ["saved-split-exact", "saved-split-aggregate", "saved-split-ratio", "saved-split-approve", "saved-split-cancel", "saved-split-inspect-cancel"]
local = runpy.run_path(str(base.with_name("local-apk-input-test.py")))
merger = root / "shared/merger/src/main/java/app/universal/patch/manager/patcher/split"
versions = tomllib.loads((root / "gradle/libs.versions.toml").read_text())["versions"]
deps = ns["deps"] + [ns["artifact"]("com.github.MorpheApp", "ARSCLib", versions["arsclib"]["strictly"])]
scratch = root / "build/devupdate"
scratch.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(prefix="downloaded-selection-", dir=scratch) as tmp:
    work = Path(tmp)
    src = work / "Main.kt"
    src.write_text(fixture, encoding="utf8")
    # Cancel after a real comparison read, not before lookup or after the DAO call.
    shared = work / "SharedApkFiles.kt"
    shared.write_text((manager / "data/platform/SharedApkFiles.kt").read_text(encoding="utf8").replace(
        "internal object SharedApkFiles {", "internal object SharedApkFiles {\n    var afterRead: () -> Unit = {}"
    ).replace("val n = input.read(x)", "val n = input.read(x); afterRead()"), encoding="utf8")
    build = work / "Build.kt"
    build.write_text("package android.os\nobject Build { val SUPPORTED_ABIS: Array<String>? = arrayOf(\"arm64-v8a\") }\n")
    abi = work / "Abi.kt"
    labels = (manager / "util/ApkAbiLabel.kt").read_text(encoding="utf-8").split("fun File.savedApkAbiLabel(")[0]
    abi.write_text("\n".join(line for line in labels.splitlines() if line not in (
        "import android.content.Context", "import app.universal.patch.manager.R")), encoding="utf-8")
    cp = ns["cp"]
    classes = work / "classes"
    subprocess.run([ns["JAVA"], f"-Djava.io.tmpdir={work}", "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(deps),
                    "-d", classes, src, shared, build, abi, *local["split_sources"](manager, work, small_split_limit=True),
                    merger / "SplitApkFiles.kt", merger / "SplitManifestInspector.kt",
                    manager / "ui/viewmodel/ApkArchitectureCheck.kt", manager / "domain/repository/DownloadedAppFiles.kt",
                    manager / "data/platform/PatchWorkspaceCleanup.kt", manager / "data/platform/DisposableFileCleanup.kt",
                    manager / "domain/storage/CacheCleanupGuard.kt", manager / "domain/storage/PatcherWorkspaceGate.kt"], check=True, timeout=90)
    results = [subprocess.run([ns["JAVA"], *flags, f"-Djava.io.tmpdir={work}", "-cp", cp([classes] + deps),
                               "MainKt", *cases], timeout=90).returncode for flags in ([], ["-ea"])]
    assert results == [0, 0], results
