"""Exercise picker callbacks with suspended preferences, browser lookup and document IO."""
from pathlib import Path
import runpy
import subprocess
import tempfile
import tomllib


base = Path(__file__).with_name("bundle-ui-issues-test.py")
ns = {"__file__": str(base)}
exec(base.read_text().split('(ROOT / "build").mkdir')[0], ns)
root = ns["ROOT"]
manager = root / "app/src/main/java/app/universal/patch/manager"
shared = root / "shared/merger/src/main/java/app/universal/patch/manager/patcher/split"
vm = manager / "ui/viewmodel"
screen = manager / "ui/screen"
profile_vm = (vm / "PatchProfilesViewModel.kt").read_text(encoding="utf-8")
repository = (manager / "domain/repository/PatchProfileRepository.kt").read_text(encoding="utf-8")
selector = (vm / "AppSelectorViewModel.kt").read_text(encoding="utf-8")
setup = (vm / "SelectedAppInfoViewModel.kt").read_text(encoding="utf-8")
activity = (manager / "MainActivity.kt").read_text(encoding="utf-8")
ui = (screen / "AppSelectorScreen.kt").read_text(encoding="utf-8")
profile = (screen / "PatchProfilesScreen.kt").read_text(encoding="utf-8")
local = runpy.run_path(str(base.with_name("local-apk-input-test.py")))
section = local["section"]
batch_models = (manager / "domain/batch/BatchPatchModels.kt").read_text(encoding="utf-8")
batch_resolver = (manager / "domain/batch/BatchPlanResolver.kt").read_text(encoding="utf-8")
batch_coordinator = (manager / "domain/batch/BatchPatchCoordinator.kt").read_text(encoding="utf-8")
filesystem = (manager / "data/platform/Filesystem.kt").read_text(encoding="utf-8")
startup = section(filesystem, '    val tempDir: File = app.getDir("ephemeral", Context.MODE_PRIVATE).apply {',
                  '    /**').split('.apply {', 1)[1]
pm_source = (manager / "util/PM.kt").read_text(encoding="utf-8")
fixture = '''
import app.universal.patch.manager.ui.viewmodel.ApkArchitectureCheck
import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import java.io.*
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.patcher.split.SplitApkInspector
import app.universal.patch.manager.patcher.split.SplitApkFiles
import kotlinx.coroutines.channels.Channel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.*
import kotlin.io.path.createTempDirectory
import kotlin.properties.Delegates
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

''' + section(selector, "internal suspend fun File.promoteApprovedInput(", "class AppSelectorViewModel(") + '''
private object R { object string { val app_version_unspecified = 0; val failed_to_load_apk = 1; val selected_file_not_supported_apk = 2 } }
private class Uri(val stream: InputStream = "uri".byteInputStream()) { fun toPickerDirectoryUri() = this }
private sealed interface SelectedApp {
    val packageName: String get() = error("Not a package")
    val versionCode: Long? get() = null
    data class Installed(override val packageName: String, val version: String, override val versionCode: Long?) : SelectedApp
    data class Local(override val packageName: String, val version: String, override val versionCode: Long? = null,
                     val temporary: Boolean, val resolved: Boolean = true, val file: File) : SelectedApp
    object Search : SelectedApp
}
''' + section(selector, "private sealed interface StorageApkLoadResult", "data class BundleVersionSuggestion") + '''
private fun <T> mutableStateOf(initial: T) = Delegates.observable(initial) { _, _, _ -> }
private open class SelectorLifecycle { open fun onCleared() {} }
private class Selector(val viewModelScope: CoroutineScope, val useCustomFilePicker: Boolean, val root: File) : SelectorLifecycle() {
    val vm = this; val pm = PM().apply { outer = PackageInfo("test") }; val app = this; val fs = this; val prefs = this
    val coroutineScope = viewModelScope; val apkInputLastDirectory = this
    val openDocumentLauncher = this; val permissionLauncher = this; val permissionName = "storage"
    var showStorageDialog = false; val returnToDashboardOnStorage = false
    val storageInputDir = root.resolve("private").apply { mkdir() }
    var inputFile = storageInputDir.resolve("input.apk") // Legacy shared path under test.
    val cacheDir = root.resolve("cache").apply { mkdir() }
    val splitWorkspace = root.resolve("ephemeral").apply { mkdir() }
    val contentResolver = this; val patchBundleRepository = this
    fun openInputStream(uri: Uri): InputStream? = uri.stream
    fun resolveExtension(uri: Uri) = "apk"
    var isAllowed = true; val missingBuild: String? = null; var canContinueWithUniversalFallback = false
    val suggestedVersion: String? = null; val suggestedVersionCodes = emptySet<Long>()
    val requiresUniversalPatchesEnabled = false
    fun noPatchesForBuild(build: String?) = build
    fun assessVersionSelection(pkg: String, version: String, code: Long?, app: SelectedApp.Local) = this
    fun source(name: String) = root.resolve(name).apply { writeText(name) }
    val transferred = mutableListOf<File>()
    fun drain() {
        while (true) {
            val file = storageSelectionChannel.tryReceive().getOrNull()?.file ?: break
            transferred += file; seen += file.readText()
            consumeStorageSelectionResult()
        }
    }
    val browser = CompletableDeferred<File>(); val saved = CompletableDeferred<Unit>()
    val staged = CompletableDeferred<Unit>(); val release = CountDownLatch(1); var pauseBrowser = false
    val seen = mutableListOf<String>(); val loaded = mutableListOf<String>()
    val errors = mutableListOf<String>()
    fun getString(id: Int) = id.toString()
    fun toast(text: String) { errors += text }
    fun hasStoragePermission() = true; fun launch(name: String) {}; fun onBackClick() {}
    suspend fun update(path: String) { saved.await() }
    suspend fun awaitBrowserApk(pm: PM, pkg: String, v: String?, c: Set<Long>, since: Long) = browser.await()
    init {
        pm.onVersion = {
            val name = (splitWorkspace.listFiles()!!.singleOrNull() ?: storageInputDir.listFiles()!!.singleOrNull())?.readText()
            if (name != null) loaded += name
            if (pauseBrowser) {
                staged.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
    }
''' + section(selector, "    private val storageSelectionChannel", "    private val installedSplitBuilds") + section(
    selector, "    var nonSuggestedVersionDialogSubject", "    fun loadLabel("
) + section(selector, "    fun dismissNonSuggestedVersionDialog()", "    private fun resolveExtension(") + section(
    selector, "    private fun prepareInputFile(", "private sealed interface StorageApkLoadResult"
).rsplit("}", 1)[0] + section(ui, "    val openStoragePicker = {", "    LaunchedEffect(useCustomFilePicker)") + '''
    fun document(uri: Uri?) {
''' + section(ui, "        if (uri != null) {", "    val openStoragePicker = {") + '''
    fun custom(path: String?) {
''' + section(ui, "                showStorageDialog = false\n                path?.let", "            },") + '''
    }
}
private class Setup(val root: File, val profileId: Int? = null, val packageName: String = "other.app") {
    val app = this; val pm = PM(); val contentResolver = this; val bundleRepository = this
    val splitWorkspace = root.resolve("ephemeral").apply { mkdir() }
    val storageInputDir = root.resolve("private").apply { mkdir() }
    var selectedApp: Any = SelectedApp.Search
        set(value) {
            field = value
            if (value is SelectedApp.Local) trackTemporaryLocalCleanup(value)
        }
    val requiresSourceSelection = true; var showSourceSelector = true
    val isAllowed = true; val missingBuild: String? = null; val canContinueWithUniversalFallback = false
    val suggestedVersion: String? = null; val suggestedVersionCodes = emptySet<Long>()
    val requiresUniversalPatchesEnabled = false
    fun noPatchesForBuild(build: String?) = build
    var assessments = 0
    fun assessVersionSelection(pkg: String, version: String, code: Long?, app: SelectedApp.Local) = also { assessments++ }
    fun clearBundleVersionOverride() {}
    fun resolveExtension(uri: Uri) = "apk"
    fun openInputStream(uri: Uri) = uri.stream
    fun getString(id: Int) = id.toString()
    var errors = 0
    fun toast(message: String) { errors++ }
    val temporaryLocalCleanupPaths = mutableSetOf<String>()
    val tracked = mutableSetOf<File>()
    fun trackTemporaryLocalCleanup(app: SelectedApp.Local) { tracked += app.file; temporaryLocalCleanupPaths += app.file.absolutePath }
    val architectureCheck = this
    val pending = CompletableDeferred<File>(); val decision = CompletableDeferred<Boolean>()
    suspend fun confirm(file: File): Boolean { pending.complete(file); return decision.await() }
    suspend fun pick(source: File, uri: Boolean) {
        val result = if (uri) loadLocalApk(Uri(source.inputStream())) else loadLocalApk(source)
        handleSelectedStorageApk((result as LocalApkLoadResult.Success).app)
    }
''' + section(setup, "    var nonSuggestedVersionDialogSubject", "    fun continueWithUniversalFallbackSelection()") + section(
    setup, "    private suspend fun handleSelectedStorageApk(", "    private fun resolveExtension("
) + section(setup, "    private sealed interface LocalApkLoadResult", "    fun selectDownloadedApp(") + '''
}
private object Log { fun e(tag: String, text: String, error: Throwable) {} }
private data class PatchProfilePayload(val signatureWorkflow: SignatureWorkflow = SignatureWorkflow.DEFAULT) {
    enum class SignatureWorkflow { DEFAULT, CUSTOM }
}
private data class PatchProfile(
    val apkPath: String?, val apkSourcePath: String? = null, val apkVersion: String? = null,
    val appVersion: String? = "1", val useSelectedApkVersion: Boolean = true,
    val payload: PatchProfilePayload = PatchProfilePayload(), val autoPatch: Boolean = false,
    val installerToken: String? = null, val autoInstall: Boolean = false
) { fun toDomain() = this }
private object InstallerPreferenceTokens { const val SHIZUKU_GOOGLE_PLAY = "old"; const val SHIZUKU = "new" }
''' + section(repository, "internal fun normalizePatchProfileInstallerToken(", "private fun PatchProfileEntity.toDomain()") + '''
private class ProfileDatabase(var row: PatchProfile?) {
    val beforeWrite = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    fun patchProfileDao() = this
    fun get(uid: Int) = row
    suspend fun upsert(value: PatchProfile) {
        if (beforeWrite.complete(Unit)) resume.await()
        row = value
    }
    fun delete(uid: Int) { row = null }
    fun delete(ids: List<Int>) { row = null }
    suspend fun <T> updateReferences(block: suspend () -> T) = block()
}
private class ProfileWrites(db: ProfileDatabase, private val patchOptionInputManager: ProfileDatabase = db) {
''' + section(repository, "    private val dao = db.patchProfileDao()", "    fun profilesFlow()") + section(
    repository, "    suspend fun deleteProfile(", "    suspend fun updateProfile("
) + section(repository, "    suspend fun updateProfileApk(", "    suspend fun migrateLegacyShizukuInstallerTokens(") + '''
}
''' + section(batch_resolver, "internal class BatchProfileInputs(", "// Code adapted from Morphe") + '''
private object PackageInfoCompat { fun getLongVersionCode(info: ProfileInfo) = info.versionCode.toLong() }
private class ProfileInfo {
    var packageName = "test.splits"; var versionName: String? = "2"; var versionCode = 0
}
private class ProfilePM(val cacheDir: File) {
    val app = this
    var platformAccepts = true
    var onArchive: (File) -> ProfileInfo = { ProfileInfo() }
    private fun getPackageInfo(file: File, includeSigning: Boolean, splitCache: () -> File): ProfileInfo? {
''' + section(pm_source, "        val resolvedFile = SharedApkFiles.resolve(file)", "        val baseFlags = (") + '''
        return onArchive(File(path)).takeIf { platformAccepts }
    }
    // Simulate PackageManager rejecting a newer SDK. Use the real manifest fallback for identity.
''' + section(pm_source, "    fun getPatchInputInfo(",
              "                    applicationInfo = android.content.pm.ApplicationInfo").replace(
                  "PackageInfo?", "ProfileInfo?"
              ).replace("PackageInfo().apply", "ProfileInfo().apply").replace("Build.VERSION.SDK_INT", "30") + '''
                }
            }
        }.getOrNull()
    }
}
private class PatchProfilesViewModel(val root: File, val writes: ProfileWrites? = null) {
    val writeStarted = CompletableDeferred<Boolean>()
    val filesystem = this; val tag = "profile"
    val selectedProfiles = mutableSetOf<Int>()
    var deleted = false; var failDelete = false
    var siblingPath: String? = null; var secondPath: String? = null
    val errors = mutableListOf<Throwable>()
    val viewModelScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> errors.add(e) })
    private val patchProfileRepository = object {
        fun getProfile(id: Int) = this@PatchProfilesViewModel.getProfile(id)
        fun profilesFlow() = flowOf(listOfNotNull(getProfile(7), getProfile(8), getProfile(71)))
        suspend fun updateProfileApk(id: Int, path: String?, version: String?, source: String?,
                                   appVersion: String?, useSelectedApkVersion: Boolean): Boolean? {
            writes?.let { repo ->
                coroutineScope {
                    val save = async(start = CoroutineStart.UNDISPATCHED) {
                        repo.updateProfileApk(id, path, version, source, appVersion, useSelectedApkVersion)
                    }
                    writeStarted.complete(save.isCompleted)
                    checkNotNull(save.await())
                }
            }
            if (pauseWrite) { writing.complete(Unit); releaseWrite.await() }
            return this@PatchProfilesViewModel.updateProfileApk(id, path, version, source, appVersion, useSelectedApkVersion)
        }
        fun deleteProfile(id: Int) = deleteProfiles(listOf(id))
        fun deleteProfiles(ids: Collection<Int>) {
            check(ids.toSet() == if (secondPath != null) setOf(7, 8) else setOf(7))
            if (failDelete) throw IOException("refused")
            deleted = true; secondPath = null
            if (interruptCommit == "delete") {
                root.resolve("row").delete()
                kotlin.system.exitProcess(74)
            }
        }
    }
    var uid = 7
    var pauseWrite = false
    val writing = CompletableDeferred<Unit>(); val releaseWrite = CompletableDeferred<Unit>()
    suspend fun settle() { withTimeout(5000) { viewModelScope.coroutineContext.job.children.toList().joinAll() } }
    fun reopen() {
''' + section(profile_vm, "    private val splitWorkspace = filesystem.tempDir", "    val profiles = combine(").split("filesystem.tempDir", 1)[1].replace("    init {", "    run {") + '''
    }
''' + section(profile_vm, "    enum class Event", "    enum class ChangeUidResult") + section(
    profile_vm, "    suspend fun deleteProfile(", "    suspend fun renameProfile("
) + section(profile_vm, "    fun handleEvent(event: Event)", "    fun setSelection(") + '''
    val tempDir = root.resolve("ephemeral").apply { mkdirs() }
    val resumeValidation = CompletableDeferred<Unit>()
    var refuseSave = false
    var interruptCommit: String? = null
    val packageName = "test.splits"; val appVersion = "1"; var savedVersion: String? = null
    val useSelectedApkVersion = true
    var apkPath: String? = null; var sourcePath: String? = null; var saves = 0
    var pauseValidation = false; val validating = CompletableDeferred<Unit>()
    var onLookup: () -> Unit = {}
    fun getProfile(id: Int): PatchProfilesViewModel? {
        onLookup()
        if (id == 7 && deleted) return null
        if (id == 8 && secondPath == null) return null
        return PatchProfilesViewModel(root).also {
            it.uid = id; it.apkPath = when (id) { 7 -> apkPath; 8 -> secondPath; else -> siblingPath }
        }
    }
    fun getPatchProfileInputFile(id: Int, extension: String) = root.resolve("profile_$id.$extension")
    val splitWorkspace = tempDir
    val pm = ProfilePM(tempDir)
    var afterRead: () -> Unit = {}
    private fun File.inputStream() = object : FileInputStream(this) {
        override fun read(bytes: ByteArray) = super.read(bytes).also { afterRead() }
    }
    ''' + section((manager / "patcher/split/SplitArchiveDisplayResolver.kt").read_text(encoding="utf-8"),
                          "object SplitArchiveDisplayResolver {", "    suspend fun resolve(").replace(
        "pm: PM", "pm: ProfilePM"
    ).replace("PackageInfo?", "ProfileInfo?") + '''
    }
    fun updateProfileApk(id: Int, path: String?, version: String?, source: String?,
                         appVersion: String?, useSelectedApkVersion: Boolean): Boolean? {
        if (refuseSave) return null
        if (interruptCommit == "before") kotlin.system.exitProcess(71)
        apkPath = path; sourcePath = source; savedVersion = version; saves++
        if (interruptCommit == "clear") {
            check(path == null); root.resolve("row").writeText("")
            kotlin.system.exitProcess(73)
        }
        if (interruptCommit == "after") {
            root.resolve("row").writeText(requireNotNull(path))
            kotlin.system.exitProcess(72)
        }
        return true
    }
''' + section(profile_vm, "    enum class ApkSelectionResult", "    val selectedProfiles") + section(
    profile_vm, "    suspend fun updateProfileApk(", "    suspend fun updateProfileSignatureWorkflow("
).replace("if (!confirm(destination)) return@withContext null",
          "if (!confirm(destination)) return@withContext null\n            if (pauseValidation) { validating.complete(Unit); resumeValidation.await() }") + '''
}
private object DownloadedAppFiles {
''' + section((manager / "domain/repository/DownloadedAppFiles.kt").read_text(encoding="utf-8"),
              "    fun source(directory: File)", "    fun extension(file:") + '''
}
private class Profile(val scope: CoroutineScope, val cacheDir: File) {
    val managerStorageContext = this; val context = this; val contentResolver = this
    val viewModel = PatchProfilesViewModel(cacheDir); val profile = this; val filesystem = viewModel
    val downloadedAppRepository = this; var downloadedApkPickerProfile: Profile? = this
    var lookup: (File) -> File = { it }
    fun getApkFileForApp(input: File) = lookup(input)
    val results = mutableListOf<Pair<String, PatchProfilesViewModel.ApkSelectionResult>>()
    val id = 7; val name = "test"; val uri = Uri()
    var afterDocumentRead: () -> Unit = {}
    var apkPickerBusy = false; var pauseCopy = false
    val copying = CompletableDeferred<Unit>(); val resume = CountDownLatch(1)
    val architectureCheck = ApkArchitectureCheck(cacheDir, listOf("arm64-v8a"))
    fun resolveApkUriDisplayName(context: Profile, uri: Uri) = "file.apk"
    fun getType(uri: Uri) = "application/octet-stream"
    fun resolveSupportedApkExtension(displayName: String, mimeType: String): String? = "apk"
    fun openInputStream(uri: Uri): InputStream? {
        copying.complete(Unit)
        if (pauseCopy) check(resume.await(5, TimeUnit.SECONDS))
        return object : FileInputStream(File(cacheDir, "source.apk")) {
            override fun read(bytes: ByteArray) = super.read(bytes).also { afterDocumentRead() }
        }
    }
    fun handleApkSelectionResult(name: String, result: PatchProfilesViewModel.ApkSelectionResult) { results += name to result }
    fun custom(path: File) {
''' + section(profile, "                apkPickerBusy = true\n                scope.launch {", "            },\n            fileFilter = ::isAllowedApkFile") + '''
    }
    fun download(downloadedApp: File) {
''' + section(profile, "                                    apkPickerBusy = true\n                                    scope.launch {", "                                },\n                                enabled = !apkPickerBusy") + '''
    }
''' + section(profile, "    suspend fun selectProfileApk(", "    data class ChangeUidTarget") + '''
    fun document() {
''' + section(profile, "        apkPickerBusy = true\n        scope.launch {", "    apkPickerProfile?.let") + '''
}
// This JVM exits while the prompt is still open. The daemon coroutine never runs finally.
object AbandonProfile {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[0])
        if (args[1] in listOf("version", "fallback")) {
            val selector = Selector(CoroutineScope(Dispatchers.Default), true, root)
            selector.isAllowed = false
            selector.canContinueWithUniversalFallback = args[1] == "fallback"
            runBlocking { selector.handleStorageFile(root.resolve("source.apk")).join() }
            checkNotNull(if (selector.canContinueWithUniversalFallback) selector.universalFallbackDialogSubject
                         else selector.nonSuggestedVersionDialogSubject)
            println("pending")
            return
        }
        if (args[1] == "selector") {
            val selector = Selector(CoroutineScope(Dispatchers.Default), true, root)
            selector.handleStorageFile(root.resolve("source.apk"))
            runBlocking { withTimeout(10000) { selector.architectureCheck.warning.filterNotNull().first() } }
            println("pending")
            return
        }
        if (args[1] in listOf("before", "after", "clear", "delete")) {
            val vm = PatchProfilesViewModel(root)
            vm.apkPath = root.resolve("row").readText()
            vm.interruptCommit = args[1]
            runBlocking {
                when (args[1]) {
                    "clear" -> vm.clearProfileApk(7)
                    "delete" -> vm.deleteProfile(7)
                    else -> vm.updateProfileApk(7, root.resolve("source.apks")) { true }
                }
            }
            error("did not reach repository write")
        }
        val profile = Profile(CoroutineScope(Dispatchers.Default), root)
        profile.viewModel.apkPath = root.resolve("profile_7.apk").absolutePath
        if (args[1] == "document") profile.document() else profile.custom(root.resolve("source.apk"))
        runBlocking { withTimeout(10000) { profile.architectureCheck.warning.filterNotNull().first() } }
        println("pending")
    }
}
private fun restart(root: File) {
    root.resolve("ephemeral").apply {
''' + startup + '''
}
private typealias PatchSelection = Map<Int, Set<String>>
private typealias Options = Map<Int, Map<String, Map<String, String>>>
private class PatchBundleSource
private class PatchBundleInfo { class Scoped }
private class DownloadPatchScope(val followsDefaults: Boolean) {
    fun resolve(selection: PatchSelection, scoped: Map<Int, PatchBundleInfo.Scoped>, defaults: () -> PatchSelection): PatchSelection =
        error("Unexpected download scope")
}
private enum class BatchItemState { FAILED, READY, NEEDS_APK, VERSION_MISMATCH, NO_PATCHES }
private data class BatchPatchItem(
    val key: String, val packageName: String, val input: SelectedApp?,
    val signatureWorkflow: Boolean = false, val state: BatchItemState,
    val message: String? = null, val forceVersionMismatch: Boolean = false,
    val hasExplicitInput: Boolean = false, val useMount: Boolean = false,
    val preserveOnAttach: Boolean = false, val followsPickerDefaults: Boolean = false,
    val selection: PatchSelection = emptyMap(), val options: Options = emptyMap(), val optionDraft: Options? = null,
    val pendingMorpheOptions: PatchProfilePayload? = null, val downloadScope: DownloadPatchScope? = null,
    val restoredRequest: PatchProfilePayload? = null, val selectionPayload: PatchProfilePayload? = null,
) {
    val sourceEntryKey get() = key
    fun withVersionOverride(): BatchPatchItem = error("Unexpected override")
''' + section(batch_models, "    internal val requestOptions:", "    internal val pickerOptions:") + '''
}
''' + section(batch_resolver, "internal fun BatchPatchItem.heldBatchConfiguration()", "internal fun ManualBatchPatchEntry.").replace("internal fun", "private fun") + section(
    batch_resolver, "internal fun BatchConfiguration?.selectionForInput(", "    // Once an explicit download resolves"
).replace("internal ", "private ") + '''
}
''' + section(batch_resolver, "internal fun BatchPatchItem.retainBatchRequest(", "    val recorded = request.restoredRequest").replace("internal fun", "private fun") + '''
    error("Only missing inputs use this branch")
}
class PickerRace {
    private fun competingWrite(setting: String, action: String) = runBlocking {
        val root = createTempDirectory("profile-write").toFile()
        try {
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val source = root.resolve("new.apk").apply { writeText("new") }
            val db = ProfileDatabase(PatchProfile(prior.absolutePath))
            val repo = ProfileWrites(db)
            val vm = PatchProfilesViewModel(root, repo).also { it.apkPath = prior.absolutePath }
            suspend fun settings() = when (setting) {
                "signature" -> repo.updateProfileSignatureWorkflow(7, PatchProfilePayload.SignatureWorkflow.CUSTOM)
                "installer" -> repo.updateProfileInstaller(7, InstallerPreferenceTokens.SHIZUKU_GOOGLE_PLAY, true)
                else -> repo.updateProfileAutoPatch(7, true)
            }
            withTimeout(10000) {
                val first = async {
                    if (action == "reverse") vm.updateProfileApk(7, source) { true }
                    else checkNotNull(settings())
                }
                db.beforeWrite.await()
                val second = async(start = CoroutineStart.UNDISPATCHED) {
                    when (action) {
                        "reverse" -> checkNotNull(settings())
                        "delete" -> repo.deleteProfile(7)
                        "clear" -> assertEquals(PatchProfilesViewModel.ApkSelectionResult.CLEARED, vm.clearProfileApk(7))
                        else -> assertEquals(PatchProfilesViewModel.ApkSelectionResult.SUCCESS, vm.updateProfileApk(7, source) { true })
                    }
                }
                try {
                    // If publication can run past the suspended setting, finish file cleanup first.
                    if (action != "reverse" && action != "delete" && vm.writeStarted.await()) second.await()
                } finally { db.resume.complete(Unit) }
                first.await(); second.await()
                if (action == "delete") {
                    assertNull("setting resurrected a deleted profile", db.row)
                } else {
                    val row = requireNotNull(db.row)
                    assertFalse(prior.exists())
                    assertEquals("setting restored the retired slot", vm.apkPath, row.apkPath)
                    if (action == "clear") {
                        assertNull(row.apkPath); assertFalse(row.useSelectedApkVersion)
                    } else {
                        assertEquals("new", File(requireNotNull(row.apkPath)).readText())
                        assertEquals(source.absolutePath, row.apkSourcePath); assertEquals("2", row.apkVersion)
                        assertTrue(row.useSelectedApkVersion)
                    }
                    when (setting) {
                        "signature" -> assertEquals(PatchProfilePayload.SignatureWorkflow.CUSTOM, row.payload.signatureWorkflow)
                        "installer" -> { assertEquals("new", row.installerToken); assertTrue(row.autoInstall) }
                        else -> assertTrue("publication lost setting", row.autoPatch)
                    }
                }
            }
            Unit
        } finally { root.deleteRecursively() }
    }
    @Test fun signatureDuringPublish() = competingWrite("signature", "publish")
    @Test fun autoPatchDuringPublish() = competingWrite("auto", "publish")
    @Test fun installerDuringPublish() = competingWrite("installer", "publish")
    @Test fun settingDuringClear() = competingWrite("auto", "clear")
    @Test fun settingDuringDelete() = competingWrite("auto", "delete")
    @Test fun publishDuringSetting() = competingWrite("auto", "reverse")

    private suspend fun PatchProfilesViewModel.deletePick(bulk: Boolean) {
        selectedProfiles.add(7)
        if (bulk) {
            if (secondPath != null) selectedProfiles.add(8)
            handleEvent(PatchProfilesViewModel.Event.DELETE_SELECTED)
            settle()
        } else deleteProfile(7)
    }

    private fun recover(window: String, action: String) = runBlocking {
        val root = createTempDirectory("recover").toFile()
        try {
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val row = root.resolve("row").apply { writeText(prior.absolutePath) }
            val sibling = root.resolve("profile_71.apks").apply { writeText("other") }
            val unrelated = root.resolve("profile_7_321.apk").apply { writeText("unrelated") }
            val source = root.resolve("source.apks").apply { writeText("new") }
            if (window == "delete") root.resolve("profile_7_alternate.apk").writeText("inactive")
            val java = File(System.getProperty("java.home"), "bin/java").path
            val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                "AbandonProfile", root.absolutePath, window).redirectErrorStream(true).start()
            check(process.waitFor(20, TimeUnit.SECONDS))
            val log = process.inputStream.bufferedReader().readText()
            assertEquals(log, mapOf("before" to 71, "after" to 72, "clear" to 73, "delete" to 74)[window], process.exitValue())
            restart(root)
            val vm = PatchProfilesViewModel(root)
            vm.deleted = !row.exists(); vm.siblingPath = sibling.absolutePath
            vm.apkPath = row.takeIf { it.exists() }?.readText()?.takeIf { it.isNotEmpty() }
            val expected = mutableSetOf(source, sibling, unrelated, vm.tempDir)
            if (row.exists()) expected.add(row)
            if (action == "reopen") {
                vm.reopen(); vm.settle()
                vm.apkPath?.let {
                    assertEquals(if (window == "before") "prior" else "new", File(it).readText())
                    expected.add(File(it))
                }
            } else {
                if (action == "bulk") {
                    vm.secondPath = root.resolve("profile_8.apk").apply { writeText("second") }.absolutePath
                    root.resolve("profile_8_alternate.apks").writeText("inactive second")
                }
                vm.deletePick(action == "bulk")
                assertTrue(vm.deleted); assertTrue(vm.selectedProfiles.isEmpty())
            }
            assertTrue(vm.errors.toString(), vm.errors.isEmpty())
            assertEquals("other", sibling.readText()); assertEquals("unrelated", unrelated.readText())
            assertEquals("orphan after $window/$action", expected, root.listFiles()!!.toSet())
        } finally { root.deleteRecursively() }
    }
    @Test fun beforeRoomDelete() = recover("before", "single")
    @Test fun afterRoomDelete() = recover("after", "single")
    @Test fun beforeRoomBulkDelete() = recover("before", "bulk")
    @Test fun afterRoomBulkDelete() = recover("after", "bulk")
    @Test fun beforeRoomReopen() = recover("before", "reopen")
    @Test fun afterRoomReopen() = recover("after", "reopen")
    @Test fun clearRoomReopen() = recover("clear", "reopen")
    @Test fun deleteRoomReopen() = recover("delete", "reopen")

    @Test fun failedDeletePreservesActive() = runBlocking {
        val root = createTempDirectory("refused").toFile()
        try {
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val vm = PatchProfilesViewModel(root).also { it.apkPath = prior.absolutePath; it.failDelete = true }
            try { vm.deletePick(false) } catch (_: IOException) {}
            assertFalse(vm.deleted); assertTrue("removed before delete", prior.exists()); assertEquals("prior", prior.readText())
            assertTrue(7 in vm.selectedProfiles)
            vm.reopen(); vm.settle()
            assertEquals(setOf(prior, vm.tempDir), root.listFiles()!!.toSet())
            vm.refuseSave = true
            assertEquals(PatchProfilesViewModel.ApkSelectionResult.FAILED, vm.clearProfileApk(7))
            assertEquals("prior", prior.readText())
        } finally { root.deleteRecursively() }
    }
    @Test fun siblingReferenceSurvivesClear() = runBlocking {
        val root = createTempDirectory("shared").toFile()
        try {
            val sibling = root.resolve("profile_7_alternate.apk").apply { writeText("other") }
            val vm = PatchProfilesViewModel(root).also { it.siblingPath = sibling.absolutePath }
            vm.reopen(); vm.settle()
            vm.clearProfileApk(7)
            assertTrue("sibling reference removed", sibling.exists()); assertEquals("other", sibling.readText())
        } finally { root.deleteRecursively() }
    }
    @Test fun reopenDuringCommitAndDeleteAfterValidation() = runBlocking {
        val root = createTempDirectory("overlap").toFile()
        try {
            val source = root.resolve("source.apk").apply { writeText("new") }
            val vm = PatchProfilesViewModel(root).also { it.pauseWrite = true }
            withTimeout(10000) {
                val pick = async { vm.updateProfileApk(7, source) { true } }
                vm.writing.await(); vm.reopen(); vm.releaseWrite.complete(Unit)
                assertEquals(PatchProfilesViewModel.ApkSelectionResult.SUCCESS, pick.await()); vm.settle()
                assertEquals("new", File(requireNotNull(vm.apkPath)).readText())
                vm.pauseValidation = true
                val slow = async { vm.updateProfileApk(7, source) { true } }
                vm.validating.await(); vm.deletePick(true); vm.resumeValidation.complete(Unit)
                assertEquals(PatchProfilesViewModel.ApkSelectionResult.PROFILE_NOT_FOUND, slow.await())
                assertEquals(setOf(source, vm.tempDir), root.listFiles()!!.toSet())
            }
        } finally { root.deleteRecursively() }
    }

    private fun interruptedCommit(window: String, clear: Boolean) = runBlocking {
        val root = createTempDirectory("commit").toFile()
        try {
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val row = root.resolve("row").apply { writeText(prior.absolutePath) }
            val sibling = root.resolve("profile_71.apks").apply { writeText("sibling") }
            val other = root.resolve("profile_7_123.apks").apply { writeText("unrelated") }
            val source = root.resolve("source.apks")
            val java = File(System.getProperty("java.home"), "bin/java").path
            repeat(2) { index ->
                val active = File(row.readText()); val bytes = active.readBytes()
                source.writeText("attempt$index")
                val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                    "AbandonProfile", root.absolutePath, window).redirectErrorStream(true).start()
                check(process.waitFor(20, TimeUnit.SECONDS))
                val log = process.inputStream.bufferedReader().readText()
                assertEquals(log, if (window == "before") 71 else 72, process.exitValue())
                restart(root)
                assertArrayEquals(bytes, active.readBytes())
                assertEquals(if (window == "before") "prior" else "attempt$index", File(row.readText()).readText())
                assertTrue(root.listFiles()!!.any { it != source && it.isFile && it.readText() == "attempt$index" })
            }
            val vm = PatchProfilesViewModel(root).also { it.apkPath = row.readText() }
            val expected = mutableSetOf(source, row, sibling, other, vm.tempDir)
            if (clear) {
                assertEquals(PatchProfilesViewModel.ApkSelectionResult.CLEARED, vm.clearProfileApk(7))
                assertNull(vm.apkPath)
            } else {
                source.writeText("retry")
                assertEquals(PatchProfilesViewModel.ApkSelectionResult.SUCCESS, vm.updateProfileApk(7, source) { true })
                val retained = File(requireNotNull(vm.apkPath))
                assertEquals("retry", retained.readText()); expected.add(retained)
            }
            assertEquals("sibling", sibling.readText()); assertEquals("unrelated", other.readText())
            assertEquals("interrupted publication orphan", expected, root.listFiles()!!.toSet())
        } finally { root.deleteRecursively() }
    }
    @Test fun beforeRoomRetry() = interruptedCommit("before", false)
    @Test fun afterRoomRetry() = interruptedCommit("after", false)
    @Test fun beforeRoomClear() = interruptedCommit("before", true)
    @Test fun afterRoomClear() = interruptedCommit("after", true)

    private fun profileCopyCancelled(document: Boolean) = runBlocking {
        val root = createTempDirectory("profile-copy").toFile()
        val owner = Job(coroutineContext.job)
        try {
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val source = root.resolve("source.apk").apply { writeBytes(ByteArray(1024 * 1024)) }
            val picker = Profile(CoroutineScope(coroutineContext + owner), root)
            val vm = picker.viewModel.also { it.apkPath = prior.absolutePath }
            var reads = 0
            val cancel = { if (++reads == 2) owner.cancel() }
            if (document) { picker.afterDocumentRead = cancel; picker.document() }
            else { vm.afterRead = cancel; picker.custom(source) }
            withTimeout(5000) { owner.children.toList().joinAll() }
            assertEquals("copy read past cancellation or bypassed the stream", 2, reads)
            assertTrue(owner.isCancelled && !picker.apkPickerBusy && picker.results.isEmpty())
            assertTrue(vm.tempDir.listFiles()!!.isEmpty()); assertEquals(0, vm.saves)
            assertEquals(prior.absolutePath, vm.apkPath); assertEquals("prior", prior.readText())
            assertEquals(true, CacheCleanupGuard.runIfIdle { true })
        } finally { owner.cancelAndJoin(); root.deleteRecursively() }
    }
    @Test fun cancelProfileDocumentMidRead() = profileCopyCancelled(true)
    @Test fun cancelPrivateProfileMidRead() = profileCopyCancelled(false)

    // Launch the retained profile through the local branches, not the original picker path.
    private fun checkProfileInput(vm: PatchProfilesViewModel, approved: ByteArray, wrapped: Boolean) {
        val launchData = object { val profile = vm }
        val resolvedVersion = requireNotNull(vm.savedVersion)
''' + section(activity,
              "                    val apkFile = launchData.profile.apkPath", "                    val resolvedVersion =") + section(
    activity, "                    val selectedApp = if (apkFile != null) {", "                    } else {"
) + '''
                    } else error("missing profile input")
        readWorkerInput(selectedApp, approved, wrapped)
    }

    private class BatchRunState(val installed: String? = null) {
        fun installedDuringBatch(pkg: String) = pkg == installed
    }
    private enum class InstallType { DEFAULT, SAVED }
    private data class InstalledApp(val version: String, val installType: InstallType = InstallType.SAVED,
                                    val repatchSourcePath: String? = null, val currentPackageName: String = "saved-key")
    private class BatchResolver(val profile: PatchProfilesViewModel, var targetVersionCode: Long? = 0L) {
        var sibling: PatchProfilesViewModel? = null
''' + section(batch_models, "internal fun BatchRunState.installedInputForRetry(",
              "internal fun BatchRunState.canStartBatchPatch()").replace("internal fun", "private fun") + '''
        var patched: File? = null
        var retained = emptyList<File>()
        private val fs = object {
            val tempDir = profile.tempDir
            fun originalAppCandidates(pkg: String, version: String? = null, code: Long? = null) = retained
            fun isManagedPatchedAppFile(file: File) = file == patched
        }
        private val SplitArchiveDisplayResolver = PatchProfilesViewModel.SplitArchiveDisplayResolver
        var installedRecord = InstalledApp("2")
        var currentRecord: InstalledApp? = null
        var installedVersion: String? = null
        var installedCode: Long? = targetVersionCode
        var profileVersion = "2"
        var matchedProfile = false
''' + section(batch_resolver, "    internal suspend fun resolve(", "    suspend fun resolveManual(") + section(
    batch_resolver, "internal fun resolveBatchTargetVersion(", "internal fun preferredBatchRecord("
) + '''
''' + section(batch_resolver, "    suspend fun reattach(item:", "    // Code adapted from Morphe") + '''
        private suspend fun resolveItem(
            targetIdentifier: String, attachedFile: File? = null, forcedUseMount: Boolean?, planDownloads: Boolean = false,
            profileInputs: BatchProfileInputs? = null, recordedPackageName: String? = null,
            attachedInput: SelectedApp? = null, requested: BatchConfiguration? = null, retry: BatchRunState? = null,
            hasExplicitInput: Boolean = false,
        ): BatchPatchItem = withContext(Dispatchers.IO) {
            check(!planDownloads)
            val vm = if (targetIdentifier == "sibling") requireNotNull(sibling) else this@BatchResolver.profile
            val pm = vm.pm
            val resolvedPackageName = vm.packageName
            val targetVersion = resolveBatchTargetVersion(installedRecord, currentRecord, installedVersion)
            val installedInfo = installedVersion?.let { version ->
                ProfileInfo().apply { versionName = version; versionCode = requireNotNull(installedCode).toInt() }
            }
            val trackedInstalledPackageName = resolvedPackageName
            val deviceInstalledRecord = currentRecord
            val installedRecord: InstalledApp? = this@BatchResolver.installedRecord
''' + section(batch_resolver, "        val rememberedSourceFile =", "        val profiles =") + '''
            val profiles = listOf(PatchProfile(vm.apkPath, apkVersion = profileVersion, appVersion = profileVersion))
                .filter { it.apkPath?.let(::File)?.isFile == true }
''' + section(batch_resolver, "        val profile = profiles.firstOrNull", "        val globalSignatureWorkflow") + '''
            matchedProfile = profile != null
            val sourceEntryKey = targetIdentifier
            val signatureWorkflow = false
            fun currentRecord(pkg: String, info: ProfileInfo?): InstalledApp? = error("Unexpected alias")
            fun appName(info: Any?, name: String) = name
            fun blocked(packageName: String, appName: String, state: BatchItemState, sourceEntryKey: String,
                        signatureWorkflow: Boolean, message: String? = null) =
                BatchPatchItem(sourceEntryKey, packageName, null, signatureWorkflow, state, message)
''' + section(batch_resolver, "        val installedRetry =", "        if (input == null) {") + '''
''' + section(batch_resolver, "        if (input == null) {\n            val missing = blocked(",
              "            // A saved variant needs") + '''
            error("unexpected download planning")
        }
        val state = resolveManualBatchItemState(BatchItemState.READY, true, true, true)
        BatchPatchItem(targetIdentifier, resolvedPackageName, input, state = state,
            selection = requested.selectionForInput { mapOf(7 to setOf("Default-${input.versionCode}")) },
            options = requested?.options.orEmpty(), preserveOnAttach = requested?.preserveOnAttach == true,
            followsPickerDefaults = requested?.followsPickerDefaults == true, downloadScope = requested?.downloadScope)
''' + section(batch_resolver, "    }.let { if (it.input == null) it.retainBatchRequest", "    suspend fun findOutdatedPackages(") + '''
''' + section(batch_resolver, "internal fun resolveManualBatchItemState(",
              "internal fun PatchSelection.availableBatchSelection(") + '''
    }

    @Test fun restoredExplicitPickCannotFallBackToProfile() = runBlocking {
        val root = createTempDirectory("explicit-retry").toFile()
        try {
            val profile = PatchProfilesViewModel(root)
            profile.apkPath = root.resolve("profile_7.apk").apply { writeText("replacement") }.absolutePath
            val restored = BatchPatchItem("saved-key", profile.packageName, null, state = BatchItemState.READY,
                message = "stale", forceVersionMismatch = true, hasExplicitInput = true)
            val retry = BatchResolver(profile).resolveRetry(listOf(restored), BatchProfileInputs(profile.tempDir),
                null, BatchRunState()).single()
            assertEquals(restored.copy(state = BatchItemState.NEEDS_APK, message = null, forceVersionMismatch = false), retry)
        } finally { root.deleteRecursively() }
    }

    private enum class Picker { UNTOUCHED, EDIT, RESET }
    private val chosen = mapOf(7 to setOf("Chosen"))
    private val choices = mapOf(7 to mapOf("Chosen" to mapOf("choice" to "custom")))
    private fun BatchPatchItem.failedAfter(picker: Picker, explicit: Boolean): BatchPatchItem {
        val failed = copy(state = BatchItemState.FAILED, hasExplicitInput = explicit,
            preserveOnAttach = picker == Picker.EDIT, followsPickerDefaults = picker == Picker.RESET,
            selection = if (picker == Picker.EDIT) chosen else selection,
            options = if (picker == Picker.EDIT) choices else emptyMap(),
            downloadScope = if (picker == Picker.RESET) DownloadPatchScope(true) else null)
        assertEquals(picker != Picker.UNTOUCHED, failed.heldBatchConfiguration() != null)
        return failed
    }

    private suspend fun checkReplacement(resolver: BatchResolver, row: BatchPatchItem, picker: Picker,
                                         file: File, version: String, code: Long) {
        assertFalse(row.hasExplicitInput)
        val replacement = SelectedApp.Local(row.packageName, version, code, false, file = file)
        val fixed = resolver.reattach(row, replacement)
        assertSame(replacement, fixed.input)
        assertTrue(fixed.hasExplicitInput)
        assertEquals(BatchItemState.READY, fixed.state)
        assertEquals(picker == Picker.RESET, fixed.followsPickerDefaults)
        assertEquals(if (picker == Picker.EDIT) chosen else mapOf(7 to setOf("Default-$code")), fixed.selection)
        assertEquals(if (picker == Picker.EDIT) choices else emptyMap(), fixed.options)
    }

    private fun defaultProfileRetry(version: String?, code: Long?, explicit: Boolean, eligible: Boolean,
                                    picker: Picker = Picker.UNTOUCHED) = runBlocking {
        val root = createTempDirectory("default-profile").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            val slot = root.resolve("profile_7.apk").apply { writeText("original") }
            vm.apkPath = slot.absolutePath
            vm.pm.onArchive = { ProfileInfo().apply { versionName = "1"; versionCode = 17 } }
            val owner = BatchProfileInputs(vm.tempDir)
            val resolver = BatchResolver(vm, 17L).apply {
                installedRecord = InstalledApp("1", InstallType.DEFAULT)
                currentRecord = installedRecord
                installedVersion = "1"
                profileVersion = "1"
            }
            val ready = resolver.resolve(listOf(vm.packageName), owner).single()
            assertEquals(BatchItemState.READY, ready.state)
            assertTrue(resolver.matchedProfile)
            val original = ready.input as SelectedApp.Local
            assertEquals("1", original.version)
            assertEquals(17L, original.versionCode)
            assertTrue(owner.owns(original.file))
            val failed = ready.failedAfter(picker, explicit)
            slot.writeText("replacement")
            resolver.currentRecord = null
            resolver.installedVersion = version
            resolver.installedCode = code
            resolver.targetVersionCode = code
            val fresh = if (version == "2") resolver.resolve(listOf(vm.packageName), owner).single() else null
            val row = resolver.resolveRetry(listOf(failed), owner, null, BatchRunState()).single()
            assertEquals(version != "2", resolver.matchedProfile)
            assertEquals(explicit, row.hasExplicitInput)
            assertEquals(failed.heldBatchConfiguration(), row.heldBatchConfiguration())
            if (eligible) {
                assertSame(original, row.input)
                assertEquals(BatchItemState.READY, row.state)
                readWorkerInput(original, "original".toByteArray(), false)
            } else if (fresh != null) {
                assertEquals(SelectedApp.Installed(vm.packageName, requireNotNull(version), code), row.input)
                assertEquals(BatchItemState.READY, row.state)
                assertEquals(fresh.input, row.input)
                assertEquals(if (picker == Picker.EDIT) chosen else mapOf(7 to setOf("Default-$code")), row.selection)
                assertEquals(if (picker == Picker.EDIT) choices else emptyMap(), row.options)
            } else {
                assertNull("Ineligible automatic snapshot for $version ($code)", row.input)
                assertEquals(BatchItemState.NEEDS_APK, row.state)
                checkReplacement(resolver, row, picker, slot, requireNotNull(version), requireNotNull(code))
            }
            owner.retainOnly(emptySet())
            assertFalse(original.file.exists())
            assertEquals("replacement", slot.readText())
        } finally { root.deleteRecursively() }
    }
    @Test fun retryRejectsStockVersionChange() = defaultProfileRetry("2", 18L, false, false)
    @Test fun retryRejectsStockCodeChange() = defaultProfileRetry("1", 18L, false, false)
    @Test fun retryKeepsMatchingStockSnapshot() = defaultProfileRetry("1", 17L, false, true)
    @Test fun retryKeepsSnapshotWithoutStock() = defaultProfileRetry(null, null, false, true)
    @Test fun retryKeepsApprovedStockOverride() = defaultProfileRetry("2", 18L, true, true)

    @Test fun editedRetryRejectsStockVersionChange() = defaultProfileRetry("2", 17L, false, false, Picker.EDIT)
    @Test fun editedRetryRejectsStockCodeChange() = defaultProfileRetry("1", 18L, false, false, Picker.EDIT)
    @Test fun resetRetryRejectsStockVersionChange() = defaultProfileRetry("2", 17L, false, false, Picker.RESET)
    @Test fun resetRetryRejectsStockCodeChange() = defaultProfileRetry("1", 18L, false, false, Picker.RESET)
    @Test fun editedRetryKeepsApprovedStockOverride() = defaultProfileRetry("2", 18L, true, true, Picker.EDIT)
    @Test fun editedRetryKeepsMatchingStock() = defaultProfileRetry("1", 17L, false, true, Picker.EDIT)

    private fun profileRetry(version: String, code: Long?, picker: Picker, accept: Boolean, explicit: Boolean = false) = runBlocking {
        val root = createTempDirectory("profile-retry").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            val slot = root.resolve("profile_7.apk").apply { writeText("approved") }
            vm.apkPath = slot.absolutePath
            vm.pm.onArchive = { ProfileInfo().apply { versionCode = 17 } }
            val owner = BatchProfileInputs(vm.tempDir)
            val resolver = BatchResolver(vm, 17L)
            val failed = resolver.resolve(listOf("saved-key"), owner).single().failedAfter(picker, explicit)
            val original = failed.input as SelectedApp.Local
            assertTrue(owner.owns(original.file))
            slot.writeText("replacement")
            resolver.installedRecord = InstalledApp(version)
            resolver.targetVersionCode = code
            val row = resolver.resolveRetry(listOf(failed), owner, null, BatchRunState()).single()
            assertEquals(failed.key, row.key)
            assertEquals(failed.heldBatchConfiguration(), row.heldBatchConfiguration())
            assertEquals(explicit, row.hasExplicitInput)
            if (accept) {
                assertSame(original, row.input)
                readWorkerInput(original, "approved".toByteArray(), false)
            } else {
                assertNull("Stale snapshot for $version ($code)", row.input)
                assertEquals(BatchItemState.NEEDS_APK, row.state)
                if (code != null) checkReplacement(resolver, row, picker, slot, version, code)
            }
            assertEquals("approved", original.file.readText())
            owner.retainOnly(emptySet())
            assertFalse(original.file.exists())
            assertEquals("replacement", slot.readText())
        } finally { root.deleteRecursively() }
    }
    @Test fun editedInstalledRetryStillChecksBatchAndBuild() = runBlocking {
        val root = createTempDirectory("installed-retry").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            val owner = BatchProfileInputs(vm.tempDir)
            val resolver = BatchResolver(vm, 17L).apply { installedVersion = "2" }
            val failed = resolver.resolve(listOf("saved-key"), owner).single().failedAfter(Picker.EDIT, false)
            assertEquals(SelectedApp.Installed(vm.packageName, "2", 17L), failed.input)
            suspend fun retry(installed: String? = null): BatchPatchItem =
                resolver.resolveRetry(listOf(failed), owner, null, BatchRunState(installed)).single().also {
                    assertEquals(failed.heldBatchConfiguration(), it.heldBatchConfiguration())
                }
            assertSame(failed.input, retry().input)
            assertEquals(BatchItemState.NEEDS_APK, retry(vm.packageName).state)
            resolver.installedCode = 18L
            assertEquals(BatchItemState.NEEDS_APK, retry().state)
        } finally { root.deleteRecursively() }
    }

    private enum class StockChange { VERSION, CODE, SIBLING, MANAGED, EXPLICIT }
    private fun retryStock(picker: Picker, change: StockChange, retained: Boolean) = runBlocking {
        val root = createTempDirectory("stock-retry").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            val owner = BatchProfileInputs(vm.tempDir)
            val keys = listOf(vm.packageName)
            val resolver = BatchResolver(vm, 17L).apply {
                installedRecord = InstalledApp("2", InstallType.DEFAULT, currentPackageName = vm.packageName)
                installedVersion = "2"
            }
            val explicit = change == StockChange.EXPLICIT
            val failed = resolver.resolve(keys, owner).single().failedAfter(picker, explicit)
            assertEquals(SelectedApp.Installed(vm.packageName, "2", 17L), failed.input)
            val request = requireNotNull(failed.heldBatchConfiguration())
            val version = if (change == StockChange.CODE) "2" else "3"
            val code = if (change == StockChange.VERSION) 17L else 18L
            resolver.installedVersion = version
            resolver.installedCode = code
            resolver.targetVersionCode = code
            val old = root.resolve("old.apk").apply { writeText("old build") }
            vm.pm.onArchive = { ProfileInfo().apply { versionName = "2"; versionCode = 17 } }
            if (retained) resolver.retained = listOf(old)
            val fresh = resolver.resolve(keys, owner).single()
            assertEquals(SelectedApp.Installed(vm.packageName, version, code), fresh.input)
            val sibling = vm.packageName.takeIf { change == StockChange.SIBLING }
            if (change == StockChange.MANAGED) resolver.currentRecord = resolver.installedRecord.copy(version = version)
            val row = resolver.resolveRetry(listOf(failed), owner, null, BatchRunState(sibling)).single()
            assertEquals(explicit, row.hasExplicitInput)
            if (explicit || sibling != null || change == StockChange.MANAGED) {
                assertEquals(request, row.heldBatchConfiguration())
                if (retained) {
                    assertEquals(old, (row.input as? SelectedApp.Local)?.file)
                    assertEquals(BatchItemState.READY, row.state)
                    readWorkerInput(row.input as SelectedApp.Local, old.readBytes(), false)
                } else {
                    assertNull(row.input)
                    assertEquals(BatchItemState.NEEDS_APK, row.state)
                }
            } else {
                assertEquals(fresh.input, row.input)
                assertEquals(BatchItemState.READY, row.state)
                assertEquals(if (picker == Picker.RESET) request.copy(selection = fresh.selection) else request,
                    row.heldBatchConfiguration())
                assertEquals(if (picker == Picker.EDIT) chosen else mapOf(7 to setOf("Default-$code")), row.selection)
                assertEquals(if (picker == Picker.EDIT) choices else emptyMap(), row.options)
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun editedStockRetryVersionWithOriginal() = retryStock(Picker.EDIT, StockChange.VERSION, true)
    @Test fun editedStockRetryVersionWithoutOriginal() = retryStock(Picker.EDIT, StockChange.VERSION, false)
    @Test fun editedStockRetryCodeWithOriginal() = retryStock(Picker.EDIT, StockChange.CODE, true)
    @Test fun editedStockRetryCodeWithoutOriginal() = retryStock(Picker.EDIT, StockChange.CODE, false)
    @Test fun editedStockRetrySiblingWithOriginal() = retryStock(Picker.EDIT, StockChange.SIBLING, true)
    @Test fun editedStockRetrySiblingWithoutOriginal() = retryStock(Picker.EDIT, StockChange.SIBLING, false)
    @Test fun editedStockRetryManagedWithOriginal() = retryStock(Picker.EDIT, StockChange.MANAGED, true)
    @Test fun editedStockRetryManagedWithoutOriginal() = retryStock(Picker.EDIT, StockChange.MANAGED, false)
    @Test fun editedStockRetryExplicitWithOriginal() = retryStock(Picker.EDIT, StockChange.EXPLICIT, true)
    @Test fun editedStockRetryExplicitWithoutOriginal() = retryStock(Picker.EDIT, StockChange.EXPLICIT, false)
    @Test fun resetStockRetryVersionWithOriginal() = retryStock(Picker.RESET, StockChange.VERSION, true)
    @Test fun resetStockRetryVersionWithoutOriginal() = retryStock(Picker.RESET, StockChange.VERSION, false)
    @Test fun resetStockRetryCodeWithOriginal() = retryStock(Picker.RESET, StockChange.CODE, true)
    @Test fun resetStockRetryCodeWithoutOriginal() = retryStock(Picker.RESET, StockChange.CODE, false)
    @Test fun resetStockRetrySiblingWithOriginal() = retryStock(Picker.RESET, StockChange.SIBLING, true)
    @Test fun resetStockRetrySiblingWithoutOriginal() = retryStock(Picker.RESET, StockChange.SIBLING, false)
    @Test fun resetStockRetryManagedWithOriginal() = retryStock(Picker.RESET, StockChange.MANAGED, true)
    @Test fun resetStockRetryManagedWithoutOriginal() = retryStock(Picker.RESET, StockChange.MANAGED, false)
    @Test fun resetStockRetryExplicitWithOriginal() = retryStock(Picker.RESET, StockChange.EXPLICIT, true)
    @Test fun resetStockRetryExplicitWithoutOriginal() = retryStock(Picker.RESET, StockChange.EXPLICIT, false)

    private fun savedInstalledRetry(picker: Picker, explicit: Boolean) = runBlocking {
        val root = createTempDirectory("saved-installed").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            val owner = BatchProfileInputs(vm.tempDir)
            val resolver = BatchResolver(vm, 17L).apply { installedVersion = "2" }
            val keys = listOf("saved-key")
            val failed = resolver.resolve(keys, owner).single().failedAfter(picker, explicit)
            assertEquals(SelectedApp.Installed(vm.packageName, "2", 17L), failed.input)
            suspend fun retry() = resolver.resolveRetry(listOf(failed), owner, null, BatchRunState()).single().also {
                assertEquals(explicit, it.hasExplicitInput)
                assertEquals(failed.heldBatchConfiguration(), it.heldBatchConfiguration())
            }
            assertSame(failed.input, retry().input)
            resolver.targetVersionCode = 18L
            assertEquals(17L, resolver.installedCode)
            val fresh = resolver.resolve(keys, owner).single()
            assertEquals(BatchItemState.NEEDS_APK, fresh.state)
            val row = retry()
            if (explicit) {
                assertSame(failed.input, row.input)
                assertEquals(BatchItemState.READY, row.state)
            } else {
                assertEquals(fresh.input, row.input)
                assertEquals(fresh.state, row.state)
                val replacement = root.resolve("new.apk").apply { writeText("replacement") }
                checkReplacement(resolver, row, picker, replacement, "2", 18L)
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun editedInstalledRetryRejectsChangedSavedCode() = savedInstalledRetry(Picker.EDIT, false)
    @Test fun resetInstalledRetryRejectsChangedSavedCode() = savedInstalledRetry(Picker.RESET, false)
    @Test fun approvedInstalledRetryKeepsUnchangedInstall() = savedInstalledRetry(Picker.EDIT, true)

    private enum class Replacement { REMEMBERED, RETAINED, PROFILE, INSTALLED, SIBLING, MANAGED, PATCHED }
    private fun replanSavedInstall(picker: Picker, source: Replacement) = runBlocking {
        val root = createTempDirectory("replan-installed").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            val owner = BatchProfileInputs(vm.tempDir)
            val resolver = BatchResolver(vm, 17L).apply { installedVersion = "2" }
            val keys = listOf("saved-key")
            val failed = resolver.resolve(keys, owner).single().failedAfter(picker, false)
            assertEquals(SelectedApp.Installed(vm.packageName, "2", 17L), failed.input)
            val file = root.resolve("replacement.apk").apply { writeText("new build") }
            val old = root.resolve("old.apk").apply { writeText("old build") }
            vm.pm.onArchive = { apk -> ProfileInfo().apply {
                versionName = "2"
                versionCode = if (apk == old) 17 else 18
            } }
            resolver.targetVersionCode = 18L
            resolver.retained = listOf(old)
            when (source) {
                Replacement.REMEMBERED -> resolver.installedRecord = InstalledApp("2", repatchSourcePath = file.path)
                Replacement.RETAINED -> resolver.retained = listOf(old, file)
                Replacement.PROFILE -> vm.apkPath = file.absolutePath
                Replacement.INSTALLED, Replacement.SIBLING -> resolver.installedCode = 18L
                Replacement.MANAGED -> {
                    resolver.installedCode = 18L
                    resolver.currentRecord = InstalledApp("2", InstallType.DEFAULT, currentPackageName = vm.packageName)
                }
                Replacement.PATCHED -> {
                    resolver.retained = listOf(old, file)
                    resolver.patched = file
                }
            }
            val fresh = resolver.resolve(keys, owner).single()
            val sibling = vm.packageName.takeIf { source == Replacement.SIBLING }
            val row = resolver.resolveRetry(listOf(failed), owner, null, BatchRunState(sibling)).single()
            assertFalse(row.hasExplicitInput)
            val request = requireNotNull(failed.heldBatchConfiguration())
            if (source in listOf(Replacement.SIBLING, Replacement.MANAGED, Replacement.PATCHED)) {
                if (sibling != null) assertEquals(SelectedApp.Installed(vm.packageName, "2", 18L), fresh.input)
                assertNull(row.input)
                assertEquals(BatchItemState.NEEDS_APK, row.state)
                assertEquals(request, row.heldBatchConfiguration())
            } else {
                assertEquals(BatchItemState.READY, fresh.state)
                assertEquals(18L, fresh.input?.versionCode)
                assertEquals(18L, row.input?.versionCode)
                assertEquals(BatchItemState.READY, row.state)
                if (source == Replacement.PROFILE) {
                    assertTrue(owner.owns((row.input as SelectedApp.Local).file))
                } else assertEquals(fresh.input, row.input)
                if (source == Replacement.INSTALLED) {
                    assertEquals(SelectedApp.Installed(vm.packageName, "2", 18L), row.input)
                } else readWorkerInput(row.input as SelectedApp.Local, file.readBytes(), false)
                assertEquals(if (picker == Picker.RESET) request.copy(selection = fresh.selection) else request,
                    row.heldBatchConfiguration())
                assertEquals(if (picker == Picker.EDIT) chosen else mapOf(7 to setOf("Default-18")), row.selection)
                assertEquals(if (picker == Picker.EDIT) choices else emptyMap(), row.options)
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun editedSavedRetryReplansRetained() = replanSavedInstall(Picker.EDIT, Replacement.RETAINED)
    @Test fun editedSavedRetryReplansRemembered() = replanSavedInstall(Picker.EDIT, Replacement.REMEMBERED)
    @Test fun editedSavedRetryReplansProfile() = replanSavedInstall(Picker.EDIT, Replacement.PROFILE)
    @Test fun editedSavedRetryReplansInstalled() = replanSavedInstall(Picker.EDIT, Replacement.INSTALLED)
    @Test fun editedSavedRetryRejectsSibling() = replanSavedInstall(Picker.EDIT, Replacement.SIBLING)
    @Test fun editedSavedRetryRejectsManaged() = replanSavedInstall(Picker.EDIT, Replacement.MANAGED)
    @Test fun editedSavedRetryRejectsPatched() = replanSavedInstall(Picker.EDIT, Replacement.PATCHED)
    @Test fun resetSavedRetryReplansRetained() = replanSavedInstall(Picker.RESET, Replacement.RETAINED)
    @Test fun resetSavedRetryReplansRemembered() = replanSavedInstall(Picker.RESET, Replacement.REMEMBERED)
    @Test fun resetSavedRetryReplansProfile() = replanSavedInstall(Picker.RESET, Replacement.PROFILE)
    @Test fun resetSavedRetryReplansInstalled() = replanSavedInstall(Picker.RESET, Replacement.INSTALLED)
    @Test fun resetSavedRetryRejectsSibling() = replanSavedInstall(Picker.RESET, Replacement.SIBLING)
    @Test fun resetSavedRetryRejectsManaged() = replanSavedInstall(Picker.RESET, Replacement.MANAGED)
    @Test fun resetSavedRetryRejectsPatched() = replanSavedInstall(Picker.RESET, Replacement.PATCHED)

    private fun siblingOriginalRetry(wrongVersion: Boolean) = runBlocking {
        val root = createTempDirectory("legacy-original").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            val owner = BatchProfileInputs(vm.tempDir)
            val resolver = BatchResolver(vm, 17L).apply { installedVersion = "2" }
            val failed = resolver.resolve(listOf("saved-key"), owner).single().failedAfter(Picker.EDIT, false)
            assertEquals(SelectedApp.Installed(vm.packageName, "2", 17L), failed.input)
            val wrong = root.resolve("first.apk").apply { writeText("wrong") }
            val legacy = root.resolve("legacy.apk").apply { writeText("original") }
            vm.pm.onArchive = { file -> ProfileInfo().apply {
                versionName = if (file == wrong && wrongVersion) "1" else "2"
                versionCode = if (file == wrong && !wrongVersion) 18 else 17
            } }
            resolver.installedVersion = "3"
            resolver.installedCode = 19L
            suspend fun retry() = resolver.resolveRetry(listOf(failed), owner, null, BatchRunState(vm.packageName))
                .single().also { assertEquals(failed.heldBatchConfiguration(), it.heldBatchConfiguration()) }
            resolver.retained = listOf(wrong)
            assertEquals(BatchItemState.NEEDS_APK, retry().state)
            resolver.retained = listOf(wrong, legacy)
            val row = retry()
            assertEquals(legacy, (row.input as? SelectedApp.Local)?.file)
            assertEquals(BatchItemState.READY, row.state)
            readWorkerInput(row.input as SelectedApp.Local, legacy.readBytes(), false)
        } finally { root.deleteRecursively() }
    }
    @Test fun siblingRetrySkipsWrongVersionBeforeLegacy() = siblingOriginalRetry(true)
    @Test fun siblingRetrySkipsWrongCodeBeforeLegacy() = siblingOriginalRetry(false)

    private fun automaticLocalRetry(picker: Picker, remembered: Boolean, replacement: Boolean,
                                    explicit: Boolean = false) = runBlocking {
        val root = createTempDirectory("local-retry").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            val first = root.resolve("first.apk").apply { writeText("first") }
            val second = root.resolve("second.apk").apply { writeText("second") }
            vm.pm.onArchive = { file -> ProfileInfo().apply {
                if (file.readText() == "first") { versionName = "1"; versionCode = 17 }
                else { versionName = "2"; versionCode = 18 }
            } }
            val owner = BatchProfileInputs(vm.tempDir)
            val resolver = BatchResolver(vm, 17L).apply {
                installedRecord = InstalledApp("1", repatchSourcePath = first.path.takeIf { remembered })
                if (!remembered) retained = listOf(first)
            }
            val keys = listOf("saved-key")
            val failed = resolver.resolve(keys, owner).single().failedAfter(picker, explicit)
            val original = failed.input as SelectedApp.Local
            assertEquals(first, original.file)
            assertFalse(owner.owns(first))
            resolver.installedRecord = InstalledApp("2", repatchSourcePath = second.path.takeIf { remembered && replacement })
            resolver.targetVersionCode = 18L
            if (!remembered && replacement) resolver.retained = listOf(first, second)
            val fresh = resolver.resolve(keys, owner).single()
            assertEquals(if (replacement) second else null, (fresh.input as? SelectedApp.Local)?.file)
            val row = resolver.resolveRetry(listOf(failed), owner, null, BatchRunState()).single()
            assertEquals(explicit, row.hasExplicitInput)
            assertEquals(if (explicit) original else fresh.input, row.input)
            val request = failed.heldBatchConfiguration()
            // A reset follows the replacement build's defaults, but keeps its scope and flags.
            val expected = if (picker == Picker.RESET && replacement) {
                requireNotNull(request).copy(selection = fresh.selection)
            } else request
            assertEquals(expected, row.heldBatchConfiguration())
            if (explicit || replacement) {
                assertEquals(BatchItemState.READY, row.state)
                readWorkerInput(row.input as SelectedApp.Local, (if (explicit) first else second).readBytes(), false)
                assertEquals(if (picker == Picker.EDIT) chosen else mapOf(7 to setOf("Default-18")), row.selection)
                assertEquals(if (picker == Picker.EDIT) choices else emptyMap(), row.options)
            } else {
                assertEquals(BatchItemState.NEEDS_APK, row.state)
                checkReplacement(resolver, row, picker, second, "2", 18L)
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun editedRetryReplansRetained() = automaticLocalRetry(Picker.EDIT, false, true)
    @Test fun resetRetryReplansRetained() = automaticLocalRetry(Picker.RESET, false, true)
    @Test fun editedRetryReplansRemembered() = automaticLocalRetry(Picker.EDIT, true, true)
    @Test fun resetRetryReplansRemembered() = automaticLocalRetry(Picker.RESET, true, true)
    @Test fun editedRetryLosesRetained() = automaticLocalRetry(Picker.EDIT, false, false)
    @Test fun resetRetryLosesRemembered() = automaticLocalRetry(Picker.RESET, true, false)
    @Test fun untouchedRetryReplansRetained() = automaticLocalRetry(Picker.UNTOUCHED, false, true)
    @Test fun editedRetryKeepsExplicitLocal() = automaticLocalRetry(Picker.EDIT, false, true, explicit = true)

    @Test fun retryKeepsMatchingSnapshot() = profileRetry("2", 17L, Picker.UNTOUCHED, true)
    // Editing patches preserves the request, but only an explicit APK choice approves a different build.
    @Test fun retryKeepsPickerEdits() = profileRetry("3", 18L, Picker.EDIT, false)
    @Test fun retryKeepsApprovedPickerOverride() = profileRetry("3", 18L, Picker.EDIT, true, explicit = true)
    @Test fun retryKeepsMatchingPickerSnapshot() = profileRetry("2", 17L, Picker.EDIT, true)
    @Test fun retryRejectsChangedVersion() = profileRetry("3", 17L, Picker.UNTOUCHED, false)
    @Test fun retryRejectsChangedCode() = profileRetry("2", 18L, Picker.UNTOUCHED, false)
    @Test fun retryRejectsUnknownCode() = profileRetry("2", null, Picker.UNTOUCHED, false)
    @Test fun editedRetryRejectsSavedVersionChange() = profileRetry("3", 17L, Picker.EDIT, false)
    @Test fun editedRetryRejectsSavedCodeChange() = profileRetry("2", 18L, Picker.EDIT, false)
    @Test fun resetRetryRejectsSavedVersionChange() = profileRetry("3", 17L, Picker.RESET, false)
    @Test fun resetRetryRejectsSavedCodeChange() = profileRetry("2", 18L, Picker.RESET, false)

    private fun splitPlan(mode: String) = runBlocking {
        val root = createTempDirectory("split-plan").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            val slot = root.resolve("profile_7.apks")
            vm.apkPath = slot.absolutePath
            val manifest = com.reandroid.arsc.chunk.xml.AndroidManifestBlock().apply {
                getOrCreateElement("manifest"); packageName = vm.packageName
                versionName = "2"; versionCode = 1; setMinSdkVersion(35); refreshFull()
            }
            val base = ByteArrayOutputStream().also { bytes ->
                ZipOutputStream(bytes).use { zip ->
                    zip.putNextEntry(ZipEntry("AndroidManifest.xml")); zip.write(manifest.bytes)
                }
            }.toByteArray()
            fun writeSplit(unsafe: Boolean) = ZipOutputStream(slot.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("config.en.apk")); zip.write(apk("config.en"))
                zip.putNextEntry(ZipEntry("base.apk")); zip.write(base)
                if (unsafe) zip.putNextEntry(ZipEntry("docs\\\\readme.txt"))
            }
            if (mode == "aggregate") aggregateBundle(slot, true) else writeSplit(mode == "unsafe")
            val approved = slot.readBytes()
            val owner = BatchProfileInputs(vm.tempDir)
            val resolver = BatchResolver(vm, 1L)
            var reads = 0
            if (mode in listOf("writeFailure", "unsafe", "aggregate")) {
                val sibling = root.resolve("profile_8.apk").apply { writeText("ready") }
                resolver.sibling = PatchProfilesViewModel(root).apply {
                    apkPath = sibling.absolutePath
                    pm.onArchive = { file ->
                        assertEquals("ready", file.readText())
                        ProfileInfo().apply { versionCode = 1 }
                    }
                }
                vm.pm.onArchive = { error("failed extraction reached package inspection") }
                if (mode == "unsafe" || mode == "aggregate") {
                    val rejection = runCatching {
                        PatchProfilesViewModel.SplitArchiveDisplayResolver.resolvePackageInfo(slot, vm.tempDir, vm.pm) {}
                    }.exceptionOrNull()
                    assertTrue(rejection is IllegalArgumentException)
                    assertEquals(if (mode == "unsafe") "Split archive contains an unsafe path."
                                 else "Split archive exceeds the supported total size.", rejection?.message)
                    val rows = resolver.resolve(listOf("split", "sibling"), owner)
                    assertEquals(listOf("split", "sibling"), rows.map { it.key })
                    assertEquals(BatchItemState.READY, rows.last().state)
                    val ready = rows.last().input as SelectedApp.Local
                    suspend fun checkRejected(row: BatchPatchItem) {
                        assertEquals("split", row.key)
                        assertEquals(BatchItemState.NEEDS_APK, row.state)
                        assertNull(row.input)
                        owner.retainOnly(setOf(ready.file))
                        assertEquals(listOf(ready.file), vm.tempDir.listFiles()!!.toList())
                        assertTrue(owner.owns(ready.file))
                        readWorkerInput(ready, sibling.readBytes(), false)
                        assertArrayEquals(approved, slot.readBytes())
                    }
                    checkRejected(rows.first())
                    val retry = resolver.resolveRetry(rows.take(1), owner, null, BatchRunState()).single()
                    checkRejected(retry)
                    writeSplit(false)
                    vm.pm.onArchive = { file ->
                        assertArrayEquals(base, file.readBytes())
                        ProfileInfo().apply { versionCode = 1 }
                    }
                    val fixed = resolver.resolveRetry(listOf(retry), owner, null, BatchRunState()).single()
                    assertEquals(BatchItemState.READY, fixed.state)
                    readWorkerInput(fixed.input as SelectedApp.Local, slot.readBytes(), true)
                    owner.retainOnly(emptySet())
                    assertTrue(vm.tempDir.listFiles()!!.isEmpty())
                    return@runBlocking
                }
                var failures = 0
                lateinit var snapshot: File
                lateinit var partial: File
                SplitApkInspector.beforeBaseCopy = { source, temp, output ->
                    assertTrue(owner.owns(source))
                    assertArrayEquals(approved, source.readBytes())
                    snapshot = source
                    partial = temp
                    output.write(1)
                    output.close() // Force a real IOException on the next base write without filling the disk.
                    assertEquals(1L, temp.length())
                }
                SplitApkInspector.onWriteFailure = { failures++ }
                val rows = try {
                    resolver.resolve(listOf("split", "sibling"), owner)
                } finally {
                    SplitApkInspector.beforeBaseCopy = null
                    SplitApkInspector.onWriteFailure = null
                }
                assertEquals(1, failures)
                assertFalse(partial.exists())
                assertEquals(listOf("split", "sibling"), rows.map { it.key })
                assertEquals(BatchItemState.NEEDS_APK, rows.first().state)
                assertNull(rows.first().input)
                assertEquals(BatchItemState.READY, rows.last().state)
                val ready = rows.last().input as SelectedApp.Local
                owner.retainOnly(rows.mapNotNullTo(hashSetOf()) { (it.input as? SelectedApp.Local)?.file })
                assertFalse(snapshot.exists())
                assertTrue(owner.owns(ready.file))
                readWorkerInput(ready, sibling.readBytes(), false)
                owner.retainOnly(emptySet())
                assertTrue(vm.tempDir.listFiles()!!.isEmpty())
                assertArrayEquals(approved, slot.readBytes())
                return@runBlocking
            }
            vm.pm.platformAccepts = mode != "fallback"
            vm.pm.onArchive = { file ->
                assertArrayEquals(base, file.readBytes())
                reads++
                if (mode == "cancel") throw CancellationException("after extraction")
                ProfileInfo().apply { versionCode = 1 }
            }
            repeat(4) {
                val attempt = runCatching { resolver.resolve(listOf("split"), owner).single().input }
                if (mode == "cancel") {
                    assertTrue(attempt.exceptionOrNull() is CancellationException)
                } else {
                    val input = attempt.getOrThrow() as SelectedApp.Local
                    owner.retainOnly(setOf(input.file))
                    assertTrue(owner.owns(input.file))
                    readWorkerInput(input, approved, true)
                }
                owner.retainOnly(emptySet())
                assertArrayEquals(approved, slot.readBytes())
            }
            assertEquals(4, reads)
            val leftovers = vm.tempDir.walkTopDown().filter { it.isFile }.toList()
            assertTrue("Retained ${leftovers.count { it.extension == "apk" }} bases and " +
                "${leftovers.count { it.extension == "version" }} markers after $mode", leftovers.isEmpty())
        } finally { root.deleteRecursively() }
    }
    @Test fun oversizedAggregateIsLocalAndRetryable() = withSmallSplitLimit { splitPlan("aggregate") }
    @Test fun unsafeSplitProfileIsLocalAndRetryable() = splitPlan("unsafe")
    @Test fun splitBaseWriteFailureIsLocal() = splitPlan("writeFailure")
    @Test fun abandonedSplitPlansReleaseBases() = splitPlan("normal")
    @Test fun newerSdkSplitPlansReleaseBases() = splitPlan("fallback")
    @Test fun cancelledSplitPlansReleaseBases() = splitPlan("cancel")

    private fun laterBatchItem(change: String) = runBlocking {
        val root = createTempDirectory("profile-plan").toFile()
        try {
            val vm = PatchProfilesViewModel(root)
            suspend fun publish(value: String) {
                val file = root.resolve("manual.apk").apply { writeText(value) }
                assertEquals(PatchProfilesViewModel.ApkSelectionResult.SUCCESS, vm.updateProfileApk(7, file) { true })
            }
            publish("approved")
            val slot = File(requireNotNull(vm.apkPath))
            val owner = BatchProfileInputs(vm.tempDir)
            // Two saved variants resolve the same profile. Only the first has opened its input.
            val rows = BatchResolver(vm).resolve(listOf("first", "later"), owner)
            readWorkerInput(rows.first().input as SelectedApp.Local, "approved".toByteArray(), false)
            val item = rows.last()
            assertEquals("later", item.key)
            when (change) {
                "replace" -> publish("new")
                "reuse" -> { publish("new"); publish("newer"); assertEquals("newer", slot.readText()) }
                "clear" -> assertEquals(PatchProfilesViewModel.ApkSelectionResult.CLEARED, vm.clearProfileApk(7))
            }
            val selected = run {
''' + section(batch_coordinator, "        val input = item.input ?: return BatchPatchWorkerResult", "        val backgroundExecution =").split(" ?: ")[0] + '''
                data class Args(val input: SelectedApp?)
                Args(
''' + section(batch_coordinator, "        val args = PatcherWorker.Args(", "            output = output.path").split("Args(")[1] + '''
                ).input as SelectedApp.Local
            }
            readWorkerInput(selected, "approved".toByteArray(), false)
            assertTrue(owner.owns(selected.file))
            owner.retainOnly(emptySet())
            assertFalse(selected.file.exists())
            assertTrue(vm.tempDir.listFiles()!!.isEmpty())
            if (change != "clear") assertTrue(File(requireNotNull(vm.apkPath)).isFile)
        } finally { root.deleteRecursively() }
    }
    @Test fun laterItemAfterReplacement() = laterBatchItem("replace")
    @Test fun laterItemAfterSlotReuse() = laterBatchItem("reuse")
    @Test fun laterItemAfterClear() = laterBatchItem("clear")
    @Test fun laterItemUnchanged() = laterBatchItem("unchanged")

    private fun readWorkerInput(selectedApp: SelectedApp.Local, approved: ByteArray, wrapped: Boolean) {
        assertFalse(selectedApp.temporary)
        val args = object {
            fun setInputFile(file: File, split: Boolean, merged: Boolean) {
                assertArrayEquals(approved, file.readBytes()); assertEquals(wrapped, split); assertFalse(merged)
            }
        }
        data class DownloadResult(val file: File, val needsSplit: Boolean)
        val input = when (val selectedApp: SelectedApp = selectedApp) {
''' + section((manager / "patcher/worker/PatcherWorker.kt").read_text(encoding="utf-8"),
              "                is SelectedApp.Local -> {\n                    val file = SharedApkFiles.resolve(selectedApp.file)",
              "                is SelectedApp.Installed ->") + '''
            else -> error("not a local profile input")
        }
        assertEquals(wrapped, input.needsSplit); assertArrayEquals(approved, input.file.readBytes())
    }

    private fun sdkProfile(mode: String) = runBlocking {
        val root = createTempDirectory("profile-sdk").toFile()
        val owner = Job(coroutineContext.job)
        try {
            val source = root.resolve("source.apk")
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val wrapped = mode.startsWith("wrapped")
            val block = com.reandroid.arsc.chunk.xml.AndroidManifestBlock().apply {
                getOrCreateElement("manifest"); packageName = if (mode == "wrong") "other.pkg" else "test.splits"
                versionCode = 47; versionName = "4.7"; setMinSdkVersion(if (mode == "old") 28 else 35); refreshFull()
            }
            val base = ByteArrayOutputStream().also { bytes ->
                ZipOutputStream(bytes).use { zip ->
                    zip.putNextEntry(ZipEntry("AndroidManifest.xml")); zip.write(block.bytes)
                    zip.putNextEntry(ZipEntry("lib/x86/lib.so")); zip.write(1)
                }
            }.toByteArray()
            if (wrapped) ZipOutputStream(source.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("AndroidManifest.xml")); zip.write(1)
                zip.putNextEntry(ZipEntry("base.apk")); zip.write(base)
                zip.putNextEntry(ZipEntry("split_config.en.apk")); zip.write(apk("config.en"))
            } else source.writeBytes(base)
            val approved = source.readBytes()
            val picker = Profile(CoroutineScope(coroutineContext + owner), root)
            val vm = picker.viewModel.also { it.apkPath = prior.absolutePath; it.pm.platformAccepts = false }
            picker.custom(source)
            withTimeout(5000) {
                while (picker.apkPickerBusy && picker.architectureCheck.warning.value == null) yield()
                val warning = picker.architectureCheck.warning.value
                if (mode != "old") assertEquals("missing ABI decision", listOf("x86"), warning?.apk)
                assertEquals("prior", prior.readText()); assertEquals(0, vm.saves)
                source.writeText("changed")
                if (mode == "wrapped-cancel") owner.cancel() else warning?.decision?.complete(mode != "wrapped-reject")
                owner.children.toList().joinAll()
            }
            assertTrue(vm.tempDir.listFiles()!!.isEmpty()); assertFalse(picker.apkPickerBusy)
            if (mode == "wrapped" || mode == "new") {
                assertEquals("unpublished input: "+picker.results, 1, vm.saves)
                val retained = File(requireNotNull(vm.apkPath))
                assertEquals(if (wrapped) "apks" else "apk", retained.extension)
                assertArrayEquals(approved, retained.readBytes()); assertEquals("4.7", vm.savedVersion)
                checkProfileInput(vm, approved, wrapped)
                assertFalse(prior.exists())
            } else {
                assertEquals(0, vm.saves); assertEquals(prior.absolutePath, vm.apkPath); assertEquals("prior", prior.readText())
                when (mode) {
                    "wrong" -> assertEquals(PatchProfilesViewModel.ApkSelectionResult.PACKAGE_MISMATCH, picker.results.single().second)
                    "old" -> assertEquals(PatchProfilesViewModel.ApkSelectionResult.INVALID_FILE, picker.results.single().second)
                    else -> assertTrue(picker.results.isEmpty())
                }
            }
        } finally { owner.cancelAndJoin(); root.deleteRecursively() }
    }
    @Test fun wrappedProfileWarnsAndKeepsArchive() = sdkProfile("wrapped")
    @Test fun wrappedProfileRejectKeepsOld() = sdkProfile("wrapped-reject")
    @Test fun wrappedProfileCancelKeepsOld() = sdkProfile("wrapped-cancel")
    @Test fun newerSdkProfile() = sdkProfile("new")
    @Test fun wrongPackageProfile() = sdkProfile("wrong")
    @Test fun unreadableOldSdkProfile() = sdkProfile("old")

    @Test fun profileWarningDoesNotBlockCacheCleanup() = runBlocking {
        val root = createTempDirectory("prompt").toFile()
        try {
            val file = root.resolve("input.apk")
            ZipOutputStream(file.outputStream()).use {
                it.putNextEntry(ZipEntry("lib/x86/libsample.so")); it.write(1)
            }
            withTimeout(5000) {
                val profile = Profile(this, root)
                profile.custom(file)
                val warning = profile.architectureCheck.warning.filterNotNull().first()
                val idle = CacheCleanupGuard.runIfIdle { true }
                warning.decision.complete(false)
                assertEquals("prompt blocked cleanup", true, idle)
            }
        } finally { root.deleteRecursively() }
    }

    private fun abandoned(mode: String) = runBlocking {
        val root = createTempDirectory("abandoned").toFile()
        try {
            val source = root.resolve("source.apk")
            ZipOutputStream(source.outputStream()).use {
                it.putNextEntry(ZipEntry("lib/x86/libsample.so")); it.write(1)
            }
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val sibling = root.resolve("profile_71.apk").apply { writeText("sibling") }
            val java = File(System.getProperty("java.home"), "bin/java").path
            val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                "AbandonProfile", root.absolutePath, mode).redirectErrorStream(true).start()
            check(process.waitFor(20, TimeUnit.SECONDS))
            val log = process.inputStream.bufferedReader().readText()
            assertEquals(log, 0, process.exitValue()); assertTrue(log, log.contains("pending"))
            val scratch = root.resolve("ephemeral")
            val pending = root.walkTopDown().filter { it.isFile && it !in setOf(source, prior, sibling) }.toList()
            assertTrue(pending.isNotEmpty()); pending.forEach { assertArrayEquals(source.readBytes(), it.readBytes()) }
            restart(root)
            assertEquals("permanent orphan after restart", setOf(source, prior, sibling, scratch), root.listFiles()!!.toSet())
            assertTrue(scratch.listFiles()!!.isEmpty()); assertEquals("prior", prior.readText())
            val vm = PatchProfilesViewModel(root).also { it.apkPath = prior.absolutePath }
            assertEquals(PatchProfilesViewModel.ApkSelectionResult.SUCCESS, vm.updateProfileApk(7, source) { true })
            val retained = File(requireNotNull(vm.apkPath))
            restart(root)
            assertEquals(setOf(source, retained, sibling, scratch), root.listFiles()!!.toSet())
            assertArrayEquals(source.readBytes(), retained.readBytes()); assertEquals("sibling", sibling.readText())
        } finally { root.deleteRecursively() }
    }
    @Test fun abandonedCustomIsCleanedBeforeRetry() = abandoned("custom")
    @Test fun abandonedDocumentIsCleanedBeforeRetry() = abandoned("document")

    @Test fun overlappingValidatedPicksLeaveOnlyCommittedBytes() = runBlocking {
        val root = createTempDirectory("overlap").toFile()
        try {
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val a = root.resolve("a.apk").apply { writeText("a") }
            val b = root.resolve("b.apk").apply { writeText("b") }
            val vm = PatchProfilesViewModel(root).also { it.apkPath = prior.absolutePath; it.pauseValidation = true }
            withTimeout(10000) {
                val first = async { vm.updateProfileApk(7, a) { true } }
                vm.validating.await(); vm.pauseValidation = false
                assertEquals(PatchProfilesViewModel.ApkSelectionResult.SUCCESS, vm.updateProfileApk(7, b) { true })
                assertEquals("b", File(requireNotNull(vm.apkPath)).readText())
                vm.resumeValidation.complete(Unit)
                assertEquals(PatchProfilesViewModel.ApkSelectionResult.SUCCESS, first.await())
                val retained = File(requireNotNull(vm.apkPath))
                assertEquals("a", retained.readText()); assertEquals(2, vm.saves)
                assertEquals(setOf(retained, a, b, vm.tempDir), root.listFiles()!!.toSet())
                assertTrue(vm.tempDir.listFiles()!!.isEmpty())
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun failedCommitKeepsPreviousAndDoesNotRemoveOtherAttempts() = runBlocking {
        val root = createTempDirectory("failed").toFile()
        try {
            val prior = root.resolve("profile_7.apks").apply { writeText("prior") }
            val source = root.resolve("source.apks").apply { writeText("source") }
            val vm = PatchProfilesViewModel(root).also { it.apkPath = prior.absolutePath; it.refuseSave = true }
            val sibling = vm.tempDir.resolve("profile_7_123.apks").apply { writeText("other") }
            assertEquals(PatchProfilesViewModel.ApkSelectionResult.FAILED, vm.updateProfileApk(7, source) { true })
            assertEquals(prior.absolutePath, vm.apkPath); assertEquals("prior", prior.readText())
            assertEquals(setOf(prior, source, vm.tempDir), root.listFiles()!!.toSet())
            assertEquals(setOf(sibling), vm.tempDir.listFiles()!!.toSet()); assertEquals("other", sibling.readText())
        } finally { root.deleteRecursively() }
    }
    @Test fun replacingProfileNeverDeletesAnUnownedPath() = runBlocking {
        val root = createTempDirectory("ownership").toFile()
        try {
            val other = root.resolve("profile_71.apk").apply { writeText("other") }
            val source = root.resolve("picked.apk").apply { writeText("new") }
            val vm = PatchProfilesViewModel(root).also { it.apkPath = other.absolutePath }
            assertEquals(PatchProfilesViewModel.ApkSelectionResult.SUCCESS, vm.updateProfileApk(7, source) { true })
            assertTrue("deleted a different profile", other.exists()); assertEquals("other", other.readText())
        } finally { root.deleteRecursively() }
    }
    private fun selectorCase(custom: Boolean = false, block: suspend Selector.() -> Unit) = runBlocking {
        withTimeout(10000) {
            val root = createTempDirectory("selector").toFile()
            val owner = Job(coroutineContext.job)
            val selector = Selector(CoroutineScope(coroutineContext + owner), custom, root)
            try {
                selector.expectDownload("target", "1", emptySet())
                selector.block()
            } finally {
                selector.release.countDown(); owner.cancelAndJoin(); root.deleteRecursively()
            }
        }
    }
    private suspend fun Selector.watch() = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
        watchDownload(requireNotNull(browserDownload))
    }
    private suspend fun Selector.finish() {
        viewModelScope.coroutineContext.job.children.toList().joinAll()
        drain()
        assertTrue(errors.toString(), errors.isEmpty())
        assertNull(architectureCheck.warning.value)
        assertFalse(storageSelectionInProgress)
        assertTrue(splitWorkspace.listFiles()!!.isEmpty())
        assertEquals("unowned selector files", transferred.toSet(), storageInputDir.listFiles()!!.toSet())
    }
    @Test fun documentWinsWhilePreferencesBlocked() = selectorCase {
        val old = watch()
        openStoragePicker()
        document(Uri())
        yield()
        browser.complete(source("browser")); old.join(); yield()
        saved.complete(Unit); finish()
        assertEquals(listOf("uri"), loaded)
        assertEquals(loaded, seen)
        assertNull(browserDownload)
    }
    @Test fun customPickerWinsBeforePathReturns() = selectorCase(true) {
        val old = watch()
        openStoragePicker(); assertTrue(showStorageDialog)
        browser.complete(source("browser")); old.join(); yield()
        custom(source("chosen").path); finish()
        assertEquals(listOf("chosen"), loaded)
        assertEquals(loaded, seen)
    }
    @Test fun cancellingPickerDoesNotResumePriorSearch() = selectorCase(true) {
        val old = watch(); openStoragePicker(); custom(null)
        browser.complete(source("browser")); old.join(); finish()
        assertTrue(loaded.isEmpty()); assertNull(browserDownload)
    }
    @Test fun queuedBrowserHandoffRechecksOwnership() = selectorCase {
        val expected = requireNotNull(browserDownload)
        browser.complete(source("browser")); watchDownload(expected)
        openStoragePicker(); saved.complete(Unit); document(Uri()); finish()
        assertEquals(listOf("uri"), seen)
    }
    @Test fun alreadyStagingBrowserCannotPublishOverCustomPick() = selectorCase(true) {
        pauseBrowser = true
        val old = watch(); browser.complete(source("browser")); old.join(); staged.await()
        openStoragePicker(); custom(source("chosen").path); release.countDown(); finish()
        assertEquals(listOf("chosen"), seen)
    }
    @Test fun secondWatchCannotHideAnUnfinishedCopy() = selectorCase(true) {
        pauseBrowser = true
        val old = watch(); browser.complete(source("browser")); old.join(); staged.await()
        expectDownload("new", null, emptySet())
        watch(); yield()
        openStoragePicker(); custom(source("chosen").path); yield()
        release.countDown(); finish()
        assertEquals(listOf("chosen"), seen)
    }
    @Test fun browserOnly() = selectorCase {
        val old = watch(); browser.complete(source("browser")); old.join(); finish()
        assertEquals(listOf("browser"), seen); assertNull(browserDownload)
    }
    @Test fun newerBrowserSearch() = selectorCase {
        val old = watch(); expectDownload("new", null, emptySet())
        browser.complete(source("browser")); old.join(); finish()
        assertTrue(loaded.isEmpty()); assertEquals("new", browserDownload?.pkg)
    }
    private fun cancelledHandoff(split: Boolean, clear: Boolean) = selectorCase(true) {
        val original = source("browser.apk")
        if (split) { pm.outer = null; bundle(original) }
        val bytes = original.readBytes()
        pauseBrowser = true
        browser.complete(original); watch().join(); staged.await()
        val copy = splitWorkspace.listFiles()!!.single()
        assertEquals(if (split) "apks" else "apk", copy.extension)
        assertArrayEquals(bytes, copy.readBytes())
        if (clear) viewModelScope.cancel() else { openStoragePicker(); custom(null) }
        release.countDown(); finish()
        assertTrue(seen.isEmpty()); assertArrayEquals(bytes, original.readBytes())
    }
    @Test fun cancelledBrowserHandoff() = cancelledHandoff(false, false)
    @Test fun clearDuringRenamedSplitHandoff() = cancelledHandoff(true, true)

    @Test fun profileRejectsForeignStorage() = storageReplacement(1, "other.app", false)
    @Test fun profileAcceptsMatchingStorage() = storageReplacement(1, "test.splits", true)
    @Test fun ordinarySetupAcceptsDifferentStorage() = storageReplacement(null, "other.app", true)

    private fun storageReplacement(profileId: Int?, pkg: String, accepted: Boolean) = runBlocking {
        val root = createTempDirectory("replacement").toFile()
        try {
            val source = root.resolve("source.apk"); bundle(source)
            val vm = Setup(root, profileId, pkg)
            vm.decision.complete(true)
            vm.pick(source, true)
            assertEquals("assessment before identity check", if (accepted) 1 else 0, vm.assessments)
            assertTrue(source.isFile && vm.splitWorkspace.listFiles()!!.isEmpty())
            if (accepted) {
                val selected = vm.selectedApp as SelectedApp.Local
                assertEquals("test.splits", selected.packageName)
                assertEquals(vm.storageInputDir, selected.file.parentFile)
                assertArrayEquals(source.readBytes(), selected.file.readBytes())
            } else {
                assertSame(SelectedApp.Search, vm.selectedApp)
                assertTrue(vm.showSourceSelector && vm.errors == 1 && !vm.pending.isCompleted)
                assertTrue(vm.storageInputDir.listFiles()!!.isEmpty())
            }
        } finally { root.deleteRecursively() }
    }

    private fun setupRestart(approve: Boolean, uri: Boolean) = runBlocking {
        val root = createTempDirectory("setup").toFile()
        try {
            val source = root.resolve("source.apk"); bundle(source)
            val vm = Setup(root)
            val prior = vm.storageInputDir.resolve("profile_input-old.apk").apply { writeText("old") }
            vm.selectedApp = SelectedApp.Local("old", "1", 1L, true, file = prior)
            val attempt = launch { vm.pick(source, uri) }
            try {
                val pending = withTimeout(5000) { vm.pending.await() }
                assertEquals("apks", pending.extension)
                assertArrayEquals(source.readBytes(), pending.readBytes())
                if (approve) { vm.decision.complete(true); attempt.join() }
                restart(root)
                assertFalse("staged setup split survived restart: $pending", pending.exists())
                assertEquals("old", prior.readText())
                val active = (vm.selectedApp as SelectedApp.Local).file
                if (approve) {
                    assertEquals(vm.storageInputDir, active.parentFile); assertEquals("apks", active.extension)
                    assertArrayEquals(source.readBytes(), active.readBytes()); assertTrue(active in vm.tracked)
                } else assertEquals(prior, active)
            } finally { attempt.cancelAndJoin() }
        } finally { root.deleteRecursively() }
    }
    @Test fun interruptedSetupDocument() = setupRestart(false, true)
    @Test fun approvedSetupFile() = setupRestart(true, false)
    @Test fun interruptedSelectorKeepsOnlyPriorSelection() = interruptedSelector("selector")
    @Test fun interruptedSelectorVersion() = interruptedSelector("version")
    @Test fun interruptedSelectorFallback() = interruptedSelector("fallback")
    private fun interruptedSelector(mode: String) {
        val root = createTempDirectory("pending-selector").toFile()
        try {
            val prior = root.resolve("private").apply { mkdir() }.resolve("selector-old.apk").apply { writeText("prior") }
            val source = root.resolve("source.apk")
            ZipOutputStream(source.outputStream()).use {
                it.putNextEntry(ZipEntry(if (mode == "selector") "lib/x86/libsample.so" else "classes.dex")); it.write(1)
            }
            val java = File(System.getProperty("java.home"), "bin/java").path
            val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                "AbandonProfile", root.absolutePath, mode).redirectErrorStream(true).start()
            check(process.waitFor(20, TimeUnit.SECONDS))
            val log = process.inputStream.bufferedReader().readText()
            assertEquals(log, 0, process.exitValue()); assertTrue(log, log.contains("pending"))
            val pending = root.walk().single { it.isFile && it != source && it != prior }
            assertArrayEquals(source.readBytes(), pending.readBytes())
            val workspace = root.resolve("ephemeral")
            workspace.resolve("patched.apk").writeText("scratch")
            assertEquals(1, app.universal.patch.manager.data.platform.PatchWorkspaceCleanup(
                workspace, root.resolve("batch")
            ).pruneScratchFiles())
            assertArrayEquals(source.readBytes(), pending.readBytes())
            restart(root)
            assertFalse("unapproved selector survived restart: $pending", pending.exists())
            assertEquals("prior", prior.readText()); assertTrue(source.isFile)
        } finally { root.deleteRecursively() }
    }
    @Test fun cancelReturningFromPromotionPreservesPriorInput() = runBlocking {
        val root = createTempDirectory("selector-return").toFile()
        val queue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val paused = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queue.add(block) }
        }
        val scope = CoroutineScope(paused)
        try {
            val vm = Selector(scope, true, root)
            val prior = vm.storageInputDir.resolve("selector-old.apk").apply { writeText("prior") }
            val original = vm.source("replacement.apk")
            val attempt = vm.handleStorageFile(original)
            // Stop with the IO return queued, before Main can publish the new path.
            while (true) {
                val next = checkNotNull(queue.poll(5, TimeUnit.SECONDS))
                if (vm.storageInputDir.listFiles()!!.any { it != prior }) {
                    attempt.cancel(); next.run(); break
                }
                next.run()
            }
            while (!attempt.isCompleted) checkNotNull(queue.poll(5, TimeUnit.SECONDS)).run()
            vm.drain()
            assertTrue(attempt.isCancelled && vm.transferred.isEmpty() && vm.errors.isEmpty())
            assertEquals(listOf(prior), vm.storageInputDir.listFiles()!!.toList())
            assertEquals("prior", prior.readText()); assertEquals("replacement.apk", original.readText())
            assertTrue(vm.splitWorkspace.listFiles()!!.isEmpty())
        } finally { scope.cancel(); root.deleteRecursively() }
    }
    private fun discoveryPick(action: String, wrapped: Boolean = false) = withSmallSplitLimit { selectorCase(true) {
        val kind = if (wrapped) "wrapped APK" else "generic ZIP"
        val original = source(if (wrapped) "modules.apk" else "modules.zip")
        pm.outer = null
        val over = action == "over"
        val limit = SplitApkPreparer.MAX_TOTAL_EXTRACTED_BYTES
        assertEquals(96L * 1024, limit)
        ZipOutputStream(original.outputStream()).use { outer ->
            if (wrapped) {
                outer.putNextEntry(ZipEntry("AndroidManifest.xml"))
                outer.write(byteArrayOf(1, 2, 3))
            }
            for (split in listOf(null, "config.en")) {
                val module = ByteArrayOutputStream()
                ZipOutputStream(module).use { zip ->
                    zip.putNextEntry(ZipEntry("classes.dex"))
                    zip.write(ByteArray(256 * 1024))
                    zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                    zip.write(manifest("test.splits", split))
                    if (split != null) {
                        zip.putNextEntry(ZipEntry("lib/x86/libsample.so"))
                        zip.write(1)
                    }
                }
                // Fill the ZIP comment so both APKs remain readable at the exact byte boundary.
                val size = 48 * 1024 + if (over && split != null) 1 else 0
                val bytes = module.toByteArray().copyOf(size)
                java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putShort(module.size() - 2, (size - module.size()).toShort())
                outer.putNextEntry(ZipEntry(if (split == null) "split_base.apk" else "config.en.apk"))
                outer.write(bytes)
            }
        }
        ZipFile(original).use { zip ->
            val names = setOf("split_base.apk", "config.en.apk")
            val total = names.sumOf { zip.getEntry(it).also(SplitApkPreparer::requireSupportedSplitEntry).size }
            assertEquals(limit + if (over) 1 else 0, total)
        }
        val bytes = original.readBytes()
        SplitApkPreparer.discoveryStreams.set(0)
        val pick = handleStorageFile(original)
        while (!pick.isCompleted && architectureCheck.warning.value == null) yield()
        val warning = architectureCheck.warning.value
        val opened = SplitApkPreparer.discoveryStreams.get()
        println("$kind $action discovery streams=$opened")
        if (over) {
            assertEquals("opened nested APKs before rejecting aggregate", 0, opened)
            assertNull(warning)
            pick.join(); drain()
            assertTrue(errors.isNotEmpty() && loaded.isEmpty() && transferred.isEmpty())
            assertTrue(storageInputDir.listFiles()!!.isEmpty() && splitWorkspace.listFiles()!!.isEmpty())
        } else {
            drain()
            assertTrue("did not inspect ambiguous modules", opened >= 2)
            assertEquals("missing $kind approval", listOf("x86"), warning?.apk)
            assertEquals(listOf("arm64-v8a"), requireNotNull(warning).device)
            assertTrue(transferred.isEmpty() && storageInputDir.listFiles()!!.isEmpty())
            assertFalse(CacheCleanupGuard.isCacheInUse)
            if (action == "cancel") pick.cancel() else warning.decision.complete(true)
            finish()
            if (action == "cancel") assertTrue(pick.isCancelled && transferred.isEmpty())
            else assertArrayEquals(bytes, transferred.single().readBytes())
        }
        assertArrayEquals(bytes, original.readBytes())
        assertFalse(cacheDir.walk().any { it.name.startsWith("split-abis-") })
    } }
    @Test fun exactGenericZipNeedsApproval() = discoveryPick("approve")
    @Test fun exactGenericZipCanBeCancelled() = discoveryPick("cancel")
    @Test fun oversizedGenericZipIsRejected() = discoveryPick("over")
    @Test fun exactWrappedApkNeedsApproval() = discoveryPick("approve", wrapped = true)
    @Test fun exactWrappedApkCanBeCancelled() = discoveryPick("cancel", wrapped = true)
    @Test fun oversizedWrappedApkIsRejected() = discoveryPick("over", wrapped = true)
    @Test fun oversizedAggregateNeverLeavesStoragePicker() = withSmallSplitLimit { selectorCase(true) {
        val original = source("large.apks"); aggregateBundle(original, true)
        val bytes = original.readBytes()
        handleStorageFile(original).join(); drain()
        assertTrue("published oversized split", transferred.isEmpty())
        assertTrue(errors.isNotEmpty()); assertTrue(loaded.isEmpty())
        assertTrue(storageInputDir.listFiles()!!.isEmpty() && splitWorkspace.listFiles()!!.isEmpty())
        assertArrayEquals(bytes, original.readBytes())
    } }
    @Test fun oversizedAggregateKeepsPriorProfile() = withSmallSplitLimit { runBlocking {
        val root = createTempDirectory("profile-total").toFile()
        try {
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val source = root.resolve("large.apks"); aggregateBundle(source, true)
            val bytes = source.readBytes()
            val vm = PatchProfilesViewModel(root).also { it.apkPath = prior.absolutePath }
            val result = vm.updateProfileApk(7, source) { true }
            assertEquals(PatchProfilesViewModel.ApkSelectionResult.INVALID_FILE, result)
            assertEquals(0, vm.saves); assertEquals(prior.absolutePath, vm.apkPath)
            assertEquals("prior", prior.readText()); assertArrayEquals(bytes, source.readBytes())
            assertTrue(vm.tempDir.listFiles()!!.isEmpty())
        } finally { root.deleteRecursively() }
    } }
    @Test fun renamedSplitHandoffSurvivesRestart() = selectorCase(true) {
        val original = source("wrapped.apk"); pm.outer = null; bundle(original)
        handleStorageFile(original).join(); finish(); restart(root)
        val file = transferred.single()
        assertTrue(file.name.startsWith("selector-") && file.extension == "apks")
        assertArrayEquals(original.readBytes(), file.readBytes())
    }
    private fun pooledSelectorPick(split: Boolean, accept: Boolean, collect: String? = null, cancel: Boolean = false) = selectorCase(true) {
        val library = source("foreign.apk")
        ZipOutputStream(library.outputStream()).use {
            it.putNextEntry(ZipEntry("AndroidManifest.xml")); it.write(manifest("test.splits", if (split) "config.x86" else null))
            it.putNextEntry(ZipEntry("lib/x86/libsample.so")); it.write(1)
        }
        // The wrapper manifest would hide the modules if scanned using the owner's .apk suffix.
        val source = if (split) source("wrapped.apks").also { bundle(it, config = library.readBytes()) } else library
        val downloads = root.resolve("downloads").apply { mkdir() }
        val owner = downloads.resolve("picked.apk")
        SharedApkFiles.copy(source, owner, listOf(downloads))
        val blob = SharedApkFiles.resolve(owner)
        assertNotEquals(owner, blob)
        assertEquals(source.extension, blob.extension)
        val pick = handleStorageFile(owner)
        while (!pick.isCompleted && architectureCheck.warning.value == null) yield()
        assertFalse("shared input skipped confirmation", pick.isCompleted)
        val warning = requireNotNull(architectureCheck.warning.value)
        assertEquals(listOf("x86"), warning.apk)
        fun removeOwner() {
            assertTrue(owner.delete())
            checkNotNull(CacheCleanupGuard.runIfIdle { SharedApkFiles.deduplicate(emptyList(), downloads) })
            assertFalse(blob.exists())
        }
        if (collect == "prompt") removeOwner()
        val pending = splitWorkspace.listFiles()!!.single()
        if (collect == "prompt") assertArrayEquals(source.readBytes(), SharedApkFiles.resolve(pending).readBytes())
        assertTrue(storageInputDir.listFiles()!!.isEmpty())
        if (cancel) pick.cancel() else warning.decision.complete(accept)
        pick.join(); finish(); restart(root)
        if (collect == "worker") removeOwner()
        if (collect == null) {
            assertEquals(blob, SharedApkFiles.resolve(owner))
            assertArrayEquals(source.readBytes(), blob.readBytes())
        }
        if (accept) {
            val retained = transferred.single()
            assertEquals(storageInputDir, retained.parentFile)
            val worker = SharedApkFiles.resolve(retained)
            assertArrayEquals(source.readBytes(), worker.readBytes())
            assertEquals(split, SplitApkPreparer.isSplitArchive(worker))
            assertEquals(source.extension, retained.extension)
            assertEquals(retained, worker)
        } else assertTrue(transferred.isEmpty())
    }
    @Test fun collectSharedApkDuringPrompt() = pooledSelectorPick(false, true, "prompt")
    @Test fun collectSharedSplitBeforeWorker() = pooledSelectorPick(true, true, "worker")
    @Test fun setupDocumentSurvivesCollection() = selectorCase {
        val setup = Setup(root); setup.pm.outer = PackageInfo("test.splits")
        val source = source("wrapped.apks"); bundle(source, root = manifest("wrapper"))
        val downloads = root.resolve("downloads").apply { mkdir() }
        val owner = downloads.resolve("picked.apk")
        SharedApkFiles.copy(source, owner, listOf(downloads))
        val blob = SharedApkFiles.resolve(owner)
        val attempt = viewModelScope.launch { setup.pick(owner, true) }
        val pending = setup.pending.await()
        assertTrue(owner.delete())
        checkNotNull(CacheCleanupGuard.runIfIdle { SharedApkFiles.deduplicate(emptyList(), downloads) })
        assertFalse(blob.exists())
        assertArrayEquals(source.readBytes(), pending.readBytes())
        setup.decision.complete(true); attempt.join()
        val retained = (setup.selectedApp as SelectedApp.Local).file
        assertEquals("apks", retained.extension)
        assertArrayEquals(source.readBytes(), retained.readBytes())
    }
    @Test fun cancelSharedSplitKeepsOwner() = pooledSelectorPick(split = true, accept = false, cancel = true)
    @Test fun missingSharedPayloadFailsBeforeInspection() = selectorCase {
        val downloads = root.resolve("downloads").apply { mkdir() }
        val owner = downloads.resolve("picked.apk")
        SharedApkFiles.copy(source("app.apk"), owner, listOf(downloads))
        val reference = owner.readBytes()
        assertTrue(SharedApkFiles.resolve(owner).delete())
        handleStorageResult(Uri(reference.inputStream())).join(); drain()
        assertArrayEquals(reference, owner.readBytes())
        assertEquals(listOf(R.string.failed_to_load_apk.toString()), errors)
        assertTrue(loaded.isEmpty() && transferred.isEmpty() && !storageSelectionInProgress)
        assertTrue(splitWorkspace.listFiles()!!.isEmpty() && storageInputDir.listFiles()!!.isEmpty())
        assertFalse(CacheCleanupGuard.isCacheInUse)
    }
    @Test fun sharedApkRejectReleasesOnlyStaging() = pooledSelectorPick(split = false, accept = false)
    @Test fun sharedSplitApprovalSurvivesRestart() = pooledSelectorPick(split = true, accept = true)

    private fun selectorWarning(action: String) = selectorCase(true) {
        val original = source("foreign.apk")
        ZipOutputStream(original.outputStream()).use {
            it.putNextEntry(ZipEntry("lib/x86/libsample.so")); it.write(1)
        }
        val bytes = original.readBytes()
        browser.complete(original); watch().join()
        val warning = architectureCheck.warning.filterNotNull().first()
        assertEquals(listOf("x86"), warning.apk)
        assertArrayEquals(bytes, splitWorkspace.listFiles()!!.single().readBytes())
        when (action) {
            "clear" -> viewModelScope.cancel()
            "replace" -> { openStoragePicker(); custom(source("chosen").path) }
            "cancel" -> { openStoragePicker(); custom(null) }
            else -> warning.decision.complete(action == "accept")
        }
        finish()
        assertArrayEquals(bytes, original.readBytes())
        when (action) {
            "replace" -> assertEquals(listOf("chosen"), seen)
            "accept" -> assertArrayEquals(bytes, transferred.single().readBytes())
            else -> assertTrue(seen.isEmpty())
        }
    }
    @Test fun clearDuringSelectorWarning() = selectorWarning("clear")
    @Test fun cancelDuringSelectorWarning() = selectorWarning("cancel")
    @Test fun newerPickDuringSelectorWarning() = selectorWarning("replace")
    @Test fun acceptSelectorWarning() = selectorWarning("accept")
    @Test fun rejectSelectorWarning() = selectorWarning("reject")

    @Test fun cancelPartialDocumentCopy() = selectorCase {
        val stream = object : InputStream() {
            var first = true
            override fun read(): Int = error("expected bulk read")
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (staged.isCompleted) return -1
                if (first) {
                    first = false; bytes[offset] = 42; return 1
                }
                staged.complete(Unit); check(release.await(5, TimeUnit.SECONDS))
                throw CancellationException("cancelled document")
            }
        }
        val pick = handleStorageResult(Uri(stream)); staged.await()
        assertArrayEquals(byteArrayOf(42), splitWorkspace.listFiles()!!.single().readBytes())
        viewModelScope.cancel(); release.countDown(); pick.join(); finish()
        assertTrue(pick.isCancelled); assertTrue(seen.isEmpty())
    }
    @Test fun cancelledNewPickPreservesTransferredFile() = selectorCase {
        handleStorageFile(source("prior.apk")).join(); finish()
        val prior = transferred.single()
        pauseBrowser = true
        expectDownload("second", null, emptySet()); browser.complete(source("browser.apk"))
        watch().join(); staged.await(); cancelBrowserDownload(); release.countDown()
        finish(); assertEquals("prior.apk", prior.readText()); assertEquals(listOf(prior), transferred)
    }

    private fun dialogPick(action: String) = selectorCase {
        isAllowed = false; canContinueWithUniversalFallback = action != "dismiss"
        val source = source("prior.apk")
        handleStorageFile(source).join()
        val active = requireNotNull(universalFallbackDialogSubject ?: nonSuggestedVersionDialogSubject)
        assertEquals("prior.apk", active.file.readText())
        pauseBrowser = true
        expectDownload("second", null, emptySet()); browser.complete(source("browser.apk"))
        watch().join(); staged.await(); cancelBrowserDownload(); release.countDown()
        viewModelScope.coroutineContext.job.children.toList().joinAll()
        assertEquals("prior.apk", active.file.readText())
        when (action) {
            "continue" -> continueWithUniversalFallback().join()
            "dismiss" -> dismissNonSuggestedVersionDialog()
            else -> { viewModelScope.cancel(); onCleared() }
        }
        finish()
        if (action == "continue") {
            restart(root)
            assertEquals("prior.apk", transferred.single().readText())
        } else assertTrue(transferred.isEmpty())
        assertEquals("prior.apk", source.readText())
    }
    @Test fun newerCancellationPreservesDialogForTransfer() = dialogPick("continue")
    @Test fun newerCancellationPreservesDialogUntilDismissal() = dialogPick("dismiss")
    @Test fun clearReleasesUntransferredDialog() = dialogPick("clear")

    @Test fun legacyInputOfAnotherSelectorSurvives() = selectorCase {
        val legacy = inputFile.apply { writeText("other owner") }
        handleStorageFile(source("latest.apk")).join(); drain()
        assertEquals("other owner", legacy.readText())
        assertEquals("latest.apk", transferred.single().readText())
        assertEquals(setOf(legacy, transferred.single()), storageInputDir.listFiles()!!.toSet())
    }
    private fun channelPick(fallback: Boolean, mode: String) = selectorCase {
        val original = source("selected.apk")
        isAllowed = !fallback; canContinueWithUniversalFallback = fallback
        val pending = ArrayDeque<Runnable>()
        val paused = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                pending.addLast(block)
            }
        }
        val receiver = when (mode) {
            "buffered" -> null
            else -> viewModelScope.launch(
                if (mode == "cancel") paused else Dispatchers.Unconfined,
                start = CoroutineStart.UNDISPATCHED
            ) {
                val delivered = storageSelectionFlow.first()
                consumeStorageSelectionResult()
                onCleared()
                transferred += delivered.file
            }
        }
        handleStorageFile(original).join()
        if (fallback) {
            assertNotNull(universalFallbackDialogSubject)
            continueWithUniversalFallback().join()
            assertNull(universalFallbackDialogSubject)
        }
        val staged = storageInputDir.listFiles()!!.single()
        assertTrue(staged.name.startsWith("selector-"))
        assertEquals("selected.apk", staged.readText())
        assertTrue(errors.isEmpty())
        when (mode) {
            "buffered" -> {
                assertTrue(storageSelectionInProgress)
                viewModelScope.cancel(); onCleared()
                assertFalse("buffered input survived clear", staged.exists())
            }
            "cancel" -> {
                assertTrue(storageSelectionInProgress)
                assertEquals(1, pending.size)
                requireNotNull(receiver).cancel()
                pending.removeFirst().run(); receiver.join()
                assertTrue(receiver.isCancelled)
                assertFalse("undelivered input survived receiver cancellation", staged.exists())
            }
            else -> assertEquals(staged, transferred.single())
        }
        assertEquals("selected.apk", original.readText())
        finish()
    }
    @Test fun failedFallbackPromotion() = selectorCase {
        isAllowed = false; canContinueWithUniversalFallback = true
        val original = source("fallback.apk")
        handleStorageFile(original).join()
        assertTrue(requireNotNull(universalFallbackDialogSubject).file.delete())
        continueWithUniversalFallback().join()
        assertEquals(listOf(R.string.failed_to_load_apk.toString()), errors)
        assertEquals("fallback.apk", original.readText())
        assertNull(universalFallbackDialogSubject)
        errors.clear(); finish(); assertTrue(transferred.isEmpty())
    }
    @Test fun clearDropsBufferedAllowedPick() = channelPick(false, "buffered")
    @Test fun clearDropsBufferedFallbackPick() = channelPick(true, "buffered")
    @Test fun cancelledAllowedReceiverReleasesPick() = channelPick(false, "cancel")
    @Test fun cancelledFallbackReceiverReleasesPick() = channelPick(true, "cancel")
    @Test fun allowedReceiverCanClearSelectorImmediately() = channelPick(false, "immediate")
    @Test fun fallbackReceiverCanClearSelectorImmediately() = selectorCase {
        isAllowed = false; canContinueWithUniversalFallback = true
        handleStorageFile(source("fallback.apk")).join()
        val active = requireNotNull(universalFallbackDialogSubject)
        val receiver = viewModelScope.launch(Dispatchers.Unconfined) {
            val delivered = storageSelectionFlow.first()
            consumeStorageSelectionResult()
            onCleared()
            transferred += delivered.file
        }
        continueWithUniversalFallback().join(); receiver.join()
        assertFalse(active.file.exists())
        assertEquals("fallback.apk", transferred.single().readText())
        finish()
    }

    private fun downloadedProfileLookup(cancel: Boolean) = runBlocking {
        val root = createTempDirectory("profile-download").toFile()
        try {
            val prior = root.resolve("profile_7.apk").apply { writeText("prior") }
            val download = root.resolve("download").apply { mkdir() }
            val apk = download.resolve("base.apk").apply { writeText("download") }
            val picker = Profile(this, root)
            picker.viewModel.apkPath = prior.absolutePath
            var lookups = 0
            picker.lookup = {
                lookups++
                if (cancel) throw CancellationException("lookup cancelled")
                DownloadedAppFiles.source(it)
            }
            assertEquals(apk, DownloadedAppFiles.source(download))
            assertTrue(apk.delete())
            picker.download(download)
            val job = coroutineContext.job.children.single()
            job.join()
            assertEquals(1, lookups)
            assertEquals(cancel, job.isCancelled)
            if (cancel) assertTrue(picker.results.isEmpty())
            else assertEquals(listOf(picker.name to PatchProfilesViewModel.ApkSelectionResult.FAILED), picker.results)
            assertFalse(picker.apkPickerBusy)
            assertSame(picker, picker.downloadedApkPickerProfile)
            assertEquals(0, picker.viewModel.saves)
            assertEquals(prior.absolutePath, picker.viewModel.apkPath)
            assertEquals("prior", prior.readText())
        } finally { root.deleteRecursively() }
    }
    @Test fun missingProfileDownloadKeepsPickerAndAttachment() = downloadedProfileLookup(false)
    @Test fun cancelledProfileDownloadLookupStaysCancelled() = downloadedProfileLookup(true)

    private fun profileCase(mode: String) = runBlocking {
        val root = createTempDirectory("profile-race").toFile()
        try {
            val original = File(root, "source.apk")
            ZipOutputStream(original.outputStream()).use {
                it.putNextEntry(ZipEntry("lib/x86/libsample.so")); it.write(1)
            }
            withTimeout(10000) {
                val owner = Job(coroutineContext[Job])
                val profile = Profile(CoroutineScope(coroutineContext + owner), root)
                try {
                    profile.pauseCopy = mode == "handoff"
                    profile.document()
                    if (profile.pauseCopy) {
                        profile.copying.await(); owner.cancel(); profile.resume.countDown()
                    } else {
                        val warning = profile.architectureCheck.warning.filterNotNull().first()
                        if (mode == "rotation") owner.cancel() else warning.decision.complete(mode == "accept")
                    }
                    owner.children.toList().joinAll(); owner.complete(); owner.join()
                    val retained = profile.viewModel.apkPath?.let(::File)
                    if (mode == "accept") assertArrayEquals(original.readBytes(), requireNotNull(retained).readBytes())
                    else assertNull(retained)
                    assertTrue(profile.filesystem.tempDir.listFiles()!!.isEmpty())
                    assertEquals(setOfNotNull(original, retained, profile.filesystem.tempDir), root.listFiles()!!.toSet())
                    assertFalse(profile.apkPickerBusy); assertNull(profile.architectureCheck.warning.value)
                    assertEquals(if (mode == "accept") 1 else 0, profile.viewModel.saves)
                } finally { profile.resume.countDown(); owner.cancelAndJoin() }
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun rotation() = profileCase("rotation")
    @Test fun handoff() = profileCase("handoff")
    @Test fun reject() = profileCase("reject")
    @Test fun accept() = profileCase("accept")

    private fun mutableProfileCase(mode: String, download: Boolean = false, pooled: Boolean = false) = runBlocking {
        val root = createTempDirectory("profile-input").toFile()
        try {
            val privateDir = root.resolve("private").apply { mkdir() }
            val source = root.resolve("external.apks")
            fun writeArchive(abi: String) {
                val apk = ByteArrayOutputStream()
                ZipOutputStream(apk).use {
                    it.putNextEntry(ZipEntry("AndroidManifest.xml")); it.write(manifest("test.splits"))
                    it.putNextEntry(ZipEntry("lib/$abi/lib.so")); it.write(1)
                }
                ZipOutputStream(source.outputStream()).use { it.putNextEntry(ZipEntry("base.apk")); it.write(apk.toByteArray()) }
            }
            val compatible = mode == "compatible"
            writeArchive(if (compatible) "arm64-v8a" else "x86")
            val checked = source.readBytes()
            val downloads = root.resolve("downloads").apply { mkdir() }
            val picked = if (pooled) downloads.resolve("owner.apk").also {
                SharedApkFiles.copy(source, it, listOf(downloads))
                assertNotEquals(it, SharedApkFiles.resolve(it))
            } else source
            val prior = privateDir.resolve("profile_7.apks").apply { writeText("prior") }
            withTimeout(10000) {
                val owner = Job(coroutineContext[Job])
                val profile = Profile(CoroutineScope(coroutineContext + owner), privateDir)
                val vm = profile.viewModel
                vm.apkPath = prior.absolutePath
                if (compatible) vm.onLookup = { writeArchive("armeabi-v7a") }
                vm.pauseValidation = mode == "cancelDuringValidation"
                try {
                    if (download) profile.download(picked) else profile.custom(picked)
                    if (!compatible) {
                        val warning = profile.architectureCheck.warning.filterNotNull().first()
                        assertEquals(listOf("x86"), warning.apk)
                        assertArrayEquals("prior".toByteArray(), prior.readBytes())
                        writeArchive("armeabi-v7a")
                        if (pooled) SharedApkFiles.copy(source, picked, listOf(downloads))
                        if (mode == "cancel") owner.cancel() else warning.decision.complete(mode != "reject")
                    }
                    if (vm.pauseValidation) { vm.validating.await(); owner.cancel() }
                    owner.children.toList().joinAll(); owner.complete(); owner.join()
                    val retained = File(requireNotNull(vm.apkPath))
                    val replacement = source.readBytes()
                    assertFalse(checked.contentEquals(replacement))
                    assertArrayEquals(replacement, SharedApkFiles.resolve(picked).readBytes())
                    assertFalse(profile.apkPickerBusy); assertNull(profile.architectureCheck.warning.value)
                    if (mode == "accept" || compatible) {
                        assertEquals(1, vm.saves)
                        assertArrayEquals("retained unchecked replacement", checked, retained.readBytes())
                        assertEquals("apks", retained.extension)
                        assertEquals(picked.absolutePath, vm.sourcePath)
                        if (download) assertNull(profile.downloadedApkPickerProfile)
                    } else {
                        assertEquals(0, vm.saves); assertEquals(prior, retained)
                        assertArrayEquals("prior".toByteArray(), prior.readBytes())
                        if (download) assertNotNull(profile.downloadedApkPickerProfile)
                    }
                    assertTrue(vm.tempDir.listFiles()!!.isEmpty())
                    assertEquals(setOf(retained, vm.tempDir), privateDir.listFiles()!!.toSet())
                    assertFalse(CacheCleanupGuard.isCacheInUse)
                } finally { owner.cancelAndJoin() }
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun compatibleCannotBeReplacedWithForeignInput() = mutableProfileCase("compatible")
    @Test fun customKeepsCheckedBytes() = mutableProfileCase("accept")
    @Test fun downloadedKeepsCheckedBytes() = mutableProfileCase("accept", download = true)
    @Test fun pooledOwnerReplacementKeepsCheckedBlob() = mutableProfileCase("accept", pooled = true)
    @Test fun rejectLeavesPriorProfile() = mutableProfileCase("reject")
    @Test fun cancelDownloadLeavesPriorProfile() = mutableProfileCase("cancel", download = true)
    @Test fun cancelValidationLeavesPriorProfile() = mutableProfileCase("cancelDuringValidation")
}
'''
versions = tomllib.loads((root / "gradle/libs.versions.toml").read_text())["versions"]
deps = ns["deps"] + [ns["artifact"]("com.github.MorpheApp", "ARSCLib", versions["arsclib"]["strictly"])]
(root / "build").mkdir(exist_ok=True)
(root / "build/devupdate").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="picker-", dir=root / "build/devupdate") as directory:
    work = Path(directory)
    src, classes = work / "Picker.kt", work / "classes"
    src.write_text(fixture, encoding="utf-8")
    build = work / "Build.kt"
    build.write_text("package android.os\nobject Build { val SUPPORTED_ABIS: Array<String>? = arrayOf(\"arm64-v8a\") }\n")
    abi = work / "Abi.kt"
    labels = (manager / "util/ApkAbiLabel.kt").read_text(encoding="utf-8").split("fun File.savedApkAbiLabel(")[0]
    abi.write_text("\n".join(line for line in labels.splitlines() if line not in (
        "import android.content.Context", "import app.universal.patch.manager.R")), encoding="utf-8")
    java, cp = ns["JAVA"], ns["cp"]
    split_sources = local["split_sources"](manager, work, small_split_limit=True)
    # Count discovery opens, not later base extraction or ABI scans.
    preparer = work / "SplitApkPreparer.kt"
    discovery = preparer.read_text(encoding="utf-8")
    assert discovery.count("openArchive: (File) -> ZipFile = ::ZipFile") == 1
    # The placeholder-manifest path opens the wrapper directly, outside openArchive.
    direct = "ZipFile(source).use { zip ->"
    assert discovery.split("    internal fun splitApkEntryNames(")[0].count(direct) == 1
    discovery = discovery.replace(direct, "DiscoveryZip(source).use { zip ->", 1)
    preparer.write_text(discovery.replace("    internal fun splitApkEntryNames(", """
    val discoveryStreams = java.util.concurrent.atomic.AtomicInteger()
    private class DiscoveryZip(file: File) : ZipFile(file) {
        override fun getInputStream(entry: ZipEntry): java.io.InputStream {
            if (entry.name.endsWith(".apk")) discoveryStreams.incrementAndGet()
            return super.getInputStream(entry)
        }
    }
    internal fun splitApkEntryNames(""").replace("openArchive: (File) -> ZipFile = ::ZipFile",
                 "openArchive: (File) -> ZipFile = ::DiscoveryZip"), encoding="utf-8")
    # Interrupt the actual base output stream only in the disposable inspector copy.
    inspector = manager / "patcher/split/SplitApkInspector.kt"
    probe = work / inspector.name
    probe.write_text(inspector.read_text(encoding="utf-8").replace(
        "object SplitApkInspector {",
        "object SplitApkInspector {\n    var beforeBaseCopy: ((File, File, java.io.OutputStream) -> Unit)? = null"
        "\n    var onWriteFailure: (() -> Unit)? = null"
    ).replace(
        "input.copyToBounded(", "beforeBaseCopy?.invoke(source, temp, output)\n                                input.copyToBounded(", 1
    ).replace(
        "output.write(buffer, 0, count)",
        "try { output.write(buffer, 0, count) } catch (e: IOException) { SplitApkInspector.onWriteFailure?.invoke(); throw e }"
    ), encoding="utf-8")
    split_sources[split_sources.index(inspector)] = probe
    # Pause after package inspection, before IO hands the loaded result back to the selector.
    support = work / "PickerSupport.kt"
    support.write_text(support.read_text(encoding="utf-8").replace(
        "fun getVersionCode(info: PackageInfo) = info.code",
        "var onVersion: () -> Unit = {}\n    fun getVersionCode(info: PackageInfo) = info.code.also { onVersion() }"
    ), encoding="utf-8")
    subprocess.run([java, "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(deps), "-d", classes,
                    root / "app/src/test/java/app/universal/patch/manager/ui/viewmodel/ApkArchitectureCheckTest.kt",
                    src, build, abi, manager / "data/platform/SharedApkFiles.kt",
                    manager / "data/platform/PatchWorkspaceCleanup.kt", manager / "data/platform/DisposableFileCleanup.kt",
                    manager / "domain/storage/CacheCleanupGuard.kt", vm / "ApkArchitectureCheck.kt", *split_sources,
                    shared / "SplitApkFiles.kt", shared / "SplitManifestInspector.kt"], check=True, timeout=90)
    exits = []
    for flags in ([], ["-ea"]):
        exits.append(subprocess.run([java, *flags, "-Djava.io.tmpdir=" + str(work), "-cp", cp([classes] + deps),
                                     "org.junit.runner.JUnitCore", "PickerRace",
                                     "app.universal.patch.manager.ui.viewmodel.ApkArchitectureCheckTest"], timeout=45).returncode)
    raise SystemExit(max(exits))
