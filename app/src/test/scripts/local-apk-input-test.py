"""Exercise setup replacement and split install inputs with the production archive readers."""
from pathlib import Path
import subprocess
import tempfile
import tomllib


def section(text, start, end):
    left = text.index(start)
    return text[left:text.index(end, left)]


def split_sources(manager, work, *, small_split_limit=False):
    """Keep both pickers on the same archive code without compiling the Android merger or UI."""
    split = manager / "patcher/split"
    prep = (split / "SplitApkPreparer.kt").read_text(encoding="utf-8")
    prep = (prep[:prep.index("    suspend fun prepareIfNeeded(")]
            + section(prep, "    private fun resolveSplitApkEntryNames(", "    private object defaultLogger")
            + "}\n" + prep[prep.index("internal fun IOException.isZipDeviceUnavailable("):])
    prep = "\n".join(line for line in prep.splitlines() if not line.startswith("import app.universal.patch.manager.patcher."))
    if small_split_limit:
        # Exercise real, fully readable modules at the boundary without inflating 4 GiB.
        limit = "internal const val MAX_TOTAL_EXTRACTED_BYTES ="
        assert prep.count(limit) == 1
        prep = prep.replace(limit, "@Volatile internal var MAX_TOTAL_EXTRACTED_BYTES =")
    preparer = work / "SplitApkPreparer.kt"
    preparer.write_text(prep + """
private object RuntimeDevice {
    val supportedAbis = emptyList<String>(); val locales = emptyList<Locale>(); val densityDpi = 320
}
""", encoding="utf-8")
    resolver = (split / "SplitArchiveDisplayResolver.kt").read_text(encoding="utf-8")
    constants = (manager / "util/Constants.kt").read_text(encoding="utf-8")
    copy = (manager / "domain/installer/InstallApkFiles.kt").read_text(encoding="utf-8")
    support = work / "PickerSupport.kt"
    support.write_text("""
import app.universal.patch.manager.patcher.split.*
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.*
import java.util.zip.*
import kotlinx.coroutines.*
""" + section(constants, "val APK_FILE_EXTENSIONS =", "val SPLIT_ARCHIVE_FILE_EXTENSIONS =") + section(
        resolver, "object SplitArchiveDisplayResolver {", "    suspend fun resolve("
    ) + "}\n" + section(copy, "internal suspend fun InputStream.copyInstallPayloadTo(", "\n}") + """
}

data class PackageInfo(val packageName: String, val versionName: String? = null, val code: Long = 1)
class PM {
    var outer: PackageInfo? = null
    var reads = 0
    fun getPackageInfo(name: String): PackageInfo? = error(name)
    var cancelInspection = false
    var rejectBase = false
    fun getPatchInputInfo(file: File): PackageInfo? {
        reads++
        if (!file.name.startsWith("inspect-")) return outer
        if (cancelInspection) throw CancellationException("inspection cancelled")
        if (rejectBase) return null
        return readPackage(file)
    }
    fun readPackage(file: File): PackageInfo = ZipFile(file).use { zip ->
        val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use { AndroidManifestBlock.load(it) }
        check(!manifest.isSplit)
        PackageInfo(requireNotNull(manifest.packageName), manifest.versionName, requireNotNull(manifest.versionCode).toLong())
    }
    fun getVersionCode(info: PackageInfo) = info.code
}
fun manifest(pkg: String, split: String? = null) = AndroidManifestBlock().apply {
    getOrCreateElement("manifest"); packageName = pkg; versionCode = 1
    if (split != null) setSplit(split, true)
    refreshFull()
}.bytes
fun apk(split: String? = null) = ByteArrayOutputStream().also { bytes ->
    ZipOutputStream(bytes).use { zip ->
        zip.putNextEntry(ZipEntry("AndroidManifest.xml")); zip.write(manifest("test.splits", split))
    }
}.toByteArray()
fun aggregateBundle(file: File, over: Boolean) {
    check(SplitApkPreparer.MAX_TOTAL_EXTRACTED_BYTES == 96L * 1024L)
    ZipOutputStream(file.outputStream()).use { out ->
        for (name in listOf("base", "config.en", "config.fr")) {
            val module = apk(name.takeUnless { it == "base" })
            val length = 32 * 1024 + if (over && name == "config.fr") 1 else 0
            // Pad via the ZIP comment, leaving the manifest and directory intact.
            val bytes = module.copyOf(length)
            java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putShort(module.size - 2, (length - module.size).toShort())
            out.putNextEntry(ZipEntry("splits/$name.apk")); out.write(bytes)
        }
        out.putNextEntry(ZipEntry("standalones/alternate.apk")); out.write(apk())
    }
    ZipFile(file).use { zip ->
        val names = SplitApkPreparer.splitApkEntryNames(file)
        check(names.size == 3)
        val total = names.sumOf { name -> zip.getEntry(name).also(SplitApkPreparer::requireSupportedSplitEntry).size }
        check(total == SplitApkPreparer.MAX_TOTAL_EXTRACTED_BYTES + if (over) 1 else 0)
    }
}
fun bundle(file: File, root: ByteArray? = byteArrayOf(1, 2, 3), config: ByteArray = apk("config.en")) {
    ZipOutputStream(file.outputStream()).use { zip ->
        if (root != null) { zip.putNextEntry(ZipEntry("AndroidManifest.xml")); zip.write(root) }
        zip.putNextEntry(ZipEntry("split_config.en.apk")); zip.write(config)
        zip.putNextEntry(ZipEntry("base.apk")); zip.write(apk())
    }
}
""", encoding="utf-8")
    if small_split_limit:
        with support.open("a", encoding="utf-8") as out:
            out.write("""
internal inline fun <T> withSmallSplitLimit(block: () -> T): T {
    val original = SplitApkPreparer.MAX_TOTAL_EXTRACTED_BYTES
    SplitApkPreparer.MAX_TOTAL_EXTRACTED_BYTES = 96L * 1024L
    return try { block() } finally { SplitApkPreparer.MAX_TOTAL_EXTRACTED_BYTES = original }
}
""")
    return [preparer, split / "SplitApkInspector.kt", support]


def preview_sources(manager, shared, work):
    # Keep the real picker routing and both paths to the base. Stop at Android's resource APIs.
    sources = split_sources(manager, work, small_split_limit=True)
    dialog = (manager / "ui/component/patches/PathSelectorDialog.kt").read_text(encoding="utf-8")
    resolver = (manager / "patcher/split/SplitArchiveDisplayResolver.kt").read_text(encoding="utf-8")
    pm = (manager / "util/PM.kt").read_text(encoding="utf-8")
    support = work / "PickerSupport.kt"
    profile = (manager / "ui/screen/PatchProfilesScreen.kt").read_text(encoding="utf-8")
    activity = (manager / "MainActivity.kt").read_text(encoding="utf-8")
    selected = (manager / "ui/viewmodel/SelectedAppInfoViewModel.kt").read_text(encoding="utf-8")
    patches = (manager / "ui/viewmodel/PatchesSelectorViewModel.kt").read_text(encoding="utf-8")
    batch = (manager / "domain/batch/BatchPlanResolver.kt").read_text(encoding="utf-8")
    filesystem = (manager / "data/platform/Filesystem.kt").read_text(encoding="utf-8")
    remembered = section(batch, "        val rememberedSourceFile =", "        val profiles =")
    icons = (section(dialog, "private data class ApkIconInfo(", "@Composable")
             + section(profile, "private data class PatchProfileApkIconInfo(", "\n}\n"))
    icons = (icons.replace("android.content.pm.PackageInfo", "PackageInfo")
             .replace("android.graphics.drawable.Drawable", "Drawable").replace("pm: PM", "pm: PreviewPM"))
    code = support.read_text(encoding="utf-8").replace("versionCode = 1\n", 'versionCode = 1; versionName = "1"\n') + """
object Build {
    object VERSION { const val SDK_INT = 33 }
    object VERSION_CODES { const val P = 28; const val TIRAMISU = 33 }
}
class ApplicationInfo {
    var packageName = ""; var sourceDir = ""; var publicSourceDir = ""
    var nonLocalizedLabel: String? = null; var labelRes = 0
}
class PackageManager {
    companion object {
        const val GET_META_DATA = 128; const val GET_ACTIVITIES = 1
        const val GET_SIGNATURES = 64; const val GET_SIGNING_CERTIFICATES = 134217728
    }
    object PackageInfoFlags { fun of(flags: Long) = flags.toInt() }
    var reads = 0
    var afterParse: ((File) -> Unit)? = null
    var rejectAndCancelFallback = false
    fun getPackageArchiveInfo(path: String, flags: Int): PackageInfo? {
        reads++
        if (rejectAndCancelFallback) {
            check(File(path).delete())
            PreviewZip.cancel = true
            return null
        }
        return PM().readPackage(File(path)).also { afterParse?.invoke(File(path)) }
    }
}
class PreviewPM(val cacheDir: File) {
    val app = this
    val application = cacheDir
    val packageManager = PackageManager()
    fun readPackage(file: File) = PM().readPackage(file)
""" + section(pm, "    fun getPatchInputInfo(file:", "\n    /**").replace(
        "android.content.pm.ApplicationInfo", "ApplicationInfo"
    ) + """
}
"""
    code = code.replace("data class PackageInfo(val packageName: String, val versionName: String? = null, val code: Long = 1)", """
data class PackageInfo(var packageName: String = "", var versionName: String? = null, val code: Long = 1) {
    var versionCode = 0; var applicationInfo: ApplicationInfo? = ApplicationInfo()
}
""")
    code = code.replace("object SplitArchiveDisplayResolver {", """
object SplitArchiveDisplayResolver {
""" + section(resolver, "    suspend fun resolve(", "            packageInfo = pm.getPatchInputInfo(baseApk)").replace(
        "app: Application", "app: File"
    ).replace("pm: PM", "pm: PreviewPM") + """
            ResolvedSplitArchiveDisplay(pm.readPackage(baseApk))
        } finally { extractionDir.deleteRecursively() }
    }
""" + section(resolver, "    internal fun extractRelevantApks(", "    private data class ResourcesSession("))
    support.write_text("""
import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.util.FilenameUtils
import java.util.Locale
import java.util.UUID
import java.nio.file.Path
""" + code + """
class Filesystem(val tempDir: File) {
    fun originalAppPackageDir(packageName: String) = tempDir.resolve(packageName)
    fun isManagedPatchedAppFile(file: File) = false
""" + section(filesystem, "    fun findOriginalAppFiles(", "    fun isManagedPatchedAppFile(") + """
}
""" + section(filesystem, "internal fun retainedOriginalFileStem(", "internal fun isPatchOptionInputLeaseExpired(") + """
class Drawable
class ResolvedSplitArchiveDisplay(val packageInfo: PackageInfo, val icon: Drawable? = null, val label: String = "")
""" + icons + """
}
""" + section(selected, "internal object ApprovedLocalInputs {", "internal fun selectionRecommendedVersion(") + """
// Keep the real Required Options callback, submission guards and cancellation handling.
// Count successful handoffs instead of starting a worker or writing to the batch queue.
private object SelectedApplicationInfo { object Main; object RequiredOptions }
private class NavBackStackEntry(val destination: Any, val lifecycleScope: CoroutineScope)
private inline fun <reified T> Any.hasRoute() = this is T
private class NavController(val stack: MutableList<NavBackStackEntry>) {
    val currentBackStackEntry get() = stack.last()
    val previousBackStackEntry get() = stack.getOrNull(stack.lastIndex - 1)
    fun interface OnDestinationChangedListener { fun changed(controller: NavController, route: Any, args: Any?) }
    val listeners = mutableSetOf<OnDestinationChangedListener>()
    fun addOnDestinationChangedListener(listener: OnDestinationChangedListener) { listeners.add(listener) }
    fun removeOnDestinationChangedListener(listener: OnDestinationChangedListener) { listeners.remove(listener) }
    fun popBackStack() {
        stack.removeAt(stack.lastIndex)
        listeners.toList().forEach { it.changed(this, currentBackStackEntry.destination, null) }
    }
}
""" + section(activity, "private fun NavController.popCurrentEntry(", "@Composable") + """
private suspend fun checkOptionsRoute(mode: String, setup: ProfileSetup) = coroutineScope {
    val main = NavBackStackEntry(SelectedApplicationInfo.Main, this)
    val required = NavBackStackEntry(SelectedApplicationInfo.RequiredOptions, this)
    val stack = mutableListOf(main)
    if (mode == "unrelated-parent") stack.add(NavBackStackEntry("other", this))
    if (mode != "main") stack.add(required)
    val navController = NavController(stack)
    val it = stack.last()
    val selectedAppInfoVm = setup
    val parentArgs = object { val batchQueue = false }
    val data = object { val currentSelection = "original" }
    val patchSubmissions = mutableMapOf<NavBackStackEntry, Unit>()
    var launched = 0
""" + section(activity, "    fun submitPatch(", "                if (params.selectedPatches.values.none").replace(
        "SelectedAppInfoViewModel", "ProfileSetup"
    ) + """
                launched++
""" + section(section(activity, "    fun submitPatch(", "    BatchPatcherHostEffects("),
              "            } catch (", "            } catch (error: Exception)").replace(
        "SelectedAppInfoViewModel", "ProfileSetup"
    ) + """
""" + section(section(activity, "    fun submitPatch(", "    BatchPatcherHostEffects("),
              "            } finally {", "\n\n") + """
    val onContinue: (String, String, Set<String>) -> Unit =
""" + section(section(activity, "                RequiredOptionsScreen(", "                    vm = koinViewModel"),
              "                    onContinue = ", "},\n").split("onContinue = ", 1)[1] + """
    }
    repeat(2) {
        if (mode == "main") submitPatch(main, setup, false)
        else onContinue("patch", "entered", setOf("pending"))
    }
    setup.started.await()
    if (mode == "left") stack.add(NavBackStackEntry("other", this))
    setup.resume.complete(Unit)
    coroutineContext.job.children.toList().joinAll()
    check(patchSubmissions.isEmpty() && navController.listeners.isEmpty())
    check(setup.attempts == 1 && launched == (if (mode == "valid") 1 else 0))
    if (mode != "main") check(setup.edits == listOf("entered"))
    when (mode) {
        "left" -> check(stack.last().destination == "other" && stack.size == 3)
        "cancel", "valid", "unrelated-parent" -> check(stack.last() === required)
        else -> {
            check(stack.singleOrNull() === main && setup.showSourceSelector) { "chooser hidden: $mode" }
            check(!setup.shouldAutoLaunchProfile() && !setup.shouldAutoPatchProfile()) { "pending auto launch: $mode" }
        }
    }
    true
}
private open class ViewModel { open fun onCleared() {} }
private class ProfileSetup(val pm: PreviewPM, val packageName: String, private val profileId: Int? = 1) : ViewModel() {
    var splitWorkspace = pm.cacheDir
    private val temporaryLocalCleanupPaths = linkedSetOf<String>()
    private val _selectedApp get() = selectedApp
    private val pendingOptionInputOwnership = this
    fun releaseAll() {}
    private var preparedApkCleanup: (() -> Unit)? = null
    suspend fun openTemporary(file: File) {
        selectedApp = SelectedApp.Local(packageName, "1", file, true, 1L)
        trackApprovedInput(selectedApp)
        val preview = SelectedPreview(pm, splitWorkspace)
        preparedApkCleanup = preview::close
        check(preview.read(file)?.packageName == packageName)
    }
""" + section(selected, "    private fun trackApprovedInput(", "    internal suspend fun awaitPatchConfiguration(") + """
    private var autoLaunchProfilePatcher = true
    private var autoPatchProfile = false
""" + section(selected, "    fun shouldAutoLaunchProfile()", "    data class ProfileLaunchState(") + """
    val edits = mutableListOf<String>()
    fun updateConfiguration(patches: String, options: String, pendingInputs: Set<String>, initialSelection: String) {
        check(patches == "patch" && pendingInputs == setOf("pending") && initialSelection == "original")
        edits.add(options)
    }
    val started = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    var attempts = 0
    var cancel = false
    suspend fun getPatcherParams(): SelectedApp {
        attempts++
        started.complete(Unit)
        resume.await()
        if (cancel) throw CancellationException("Profile needs an APK")
        return submit()
    }
    var requiresSourceSelection = false
    var showSourceSelector = false
    lateinit var selectedApp: SelectedApp
    val app = this
    fun toast(text: String) {}
    fun getString(text: String) = text
    val applyingSource = false
    fun launch(file: File) {
        val launchData = object { val profile = object { val packageName = this@ProfileSetup.packageName } }
        val apkFile: File? = file.takeIf { it.exists() }
        val resolvedVersion = "1"
""" + section(activity, "                    val selectedApp = if (apkFile != null)", "                    } else {") + """
                    } else SelectedApp.Search(packageName, null)
        this.selectedApp = selectedApp
    }
    fun autoPatch(file: File): Boolean {
        val profile = object { val autoPatch = true; val apkPath = file.path }
        val autoPatchProfile: Boolean
""" + section(selected, "            autoPatchProfile = profile.autoPatch", "            val configuration = remappedPayload") + """
        return autoPatchProfile
    }
    fun preview() = run preview@{
        val resolution = object { val packageInfo = pm.getPatchInputInfo((selectedApp as SelectedApp.Local).file) }
""" + section(selected, "            val unresolvedLocal =", "            if (\n                unresolvedLocal?.resolved").replace("return@launch", "return@preview") + """
        if (resolution.packageInfo != null) selectedApp = (selectedApp as SelectedApp.Local).copy(resolved = true)
    }
""" + section(selected, "        }.filterNotNull().first(::isCurrentPatchConfiguration)", "    suspend fun getPatcherParams()").split("\n", 1)[1] + """
    suspend fun submit(): SelectedApp {
        val target = selectedApp
""" + section(selected, "        val (target, bundles, allowIncompatible) = awaitPatchConfiguration()", "        val profileInstallerToken =").split("\n", 1)[1] + """
        return inputForSubmission(target)
    }
    private fun cancelSourcePick() {}
    private var inputSubmission: Job? = null
""" + section(selected, "    private suspend fun inputForSubmission(", "    var options: Options") + """
}
class SelectedPreview(val pm: PreviewPM, val splitWorkspace: File) {
    val app = splitWorkspace
    private var preparedApkCleanup: (() -> Unit)? = null
    private var selectedAppInfo: PackageInfo? = null
    private var selectedAppInfoLabelOverride: String? = null
    private var selectedAppInfoIconOverride: Drawable? = null
    var selectedApp: SelectedApp.Local? = null
    suspend fun read(file: File, temporary: Boolean = true): PackageInfo? {
        selectedApp = SelectedApp.Local("test.splits", "1", file, temporary, 1L)
        run refresh@{
""" + section(selected, "        val appToResolve = selectedApp", "                is SelectedApp.Installed -> withContext").replace(
        "when (val app = appToResolve) {\n                is SelectedApp.Local ->", "requireNotNull(appToResolve).let { app ->"
    ) + """
            }
""" + section(selected, "            if (selectedApp != appToResolve) {", "            val unresolvedLocal =").replace(
        "return@launch", "return@refresh"
    ) + section(selected, "            val previousCleanup = preparedApkCleanup", "        val current = selectedApp") + """
        }
        return selectedAppInfo
    }
    fun close() {
""" + section(selected, "        preparedApkCleanup?.invoke()", "        (_selectedApp as?") + """
    }
""" + section(selected, "    private suspend fun resolveLocalPackageInfo(", "    private sealed interface LocalApkLoadResult") + """
}

private object Log { fun w(tag: String, message: String, error: Throwable) {} }
private class SavedPreview(val filesystem: Filesystem) {
    val pm = PM()
    val tag = "preview"
    lateinit var selectedApp: SelectedApp
    suspend fun read(file: File): PackageInfo? {
        selectedApp = SelectedApp.Local("test.splits", "", file, false, 1L)
        return resolveSelectedAppInfo()
    }
""" + section(patches, "    private suspend fun resolveSelectedAppInfo(", "    private fun defaultFilterFlags(") + """
}
private enum class InstallType { SAVED }
private class Record(val currentPackageName: String, val repatchSourcePath: String?, val installType: InstallType = InstallType.SAVED)
private object PackageInfoCompat { fun getLongVersionCode(info: PackageInfo) = info.code }
""" + section(batch, "internal class BatchProfileInputs(", "// Code adapted from Morphe") + """
private typealias InstalledApp = Record
private enum class BatchItemState { NEEDS_APK, READY }
private data class BatchPatchItem(val state: BatchItemState, val input: SelectedApp.Local? = null, val key: String = "")
private data class Profile(val apkPath: String?)
""" + section(batch, "internal fun automaticBatchSourceMatchesTarget(", "internal fun preferredBatchRecord(").replace(
        "internal fun", "private fun"
    ) + """
private class ProfilePlan(val fs: Filesystem, val slots: Map<String, File>) {
    val pm = PM()
    private fun blocked(packageName: String, appName: String, state: BatchItemState,
                        sourceEntryKey: String, signatureWorkflow: Boolean) = BatchPatchItem(state)
    private fun appName(info: Nothing?, name: String) = name
""" + section(batch, "    internal suspend fun resolve(", "    internal suspend fun resolveRetry(") + """
    private suspend fun resolveItem(sourceEntryKey: String, forcedUseMount: Boolean?, planDownloads: Boolean,
                                    profileInputs: BatchProfileInputs?) = withContext(Dispatchers.IO) {
        val resolvedPackageName = "test.splits"
        val installedRecord: Record? = null
        val installedInfo = null
        val signatureWorkflow = false
        val targetVersion = "1"
        val targetVersionCode = 1L
        val profile = slots[sourceEntryKey]?.also { check(it.isFile) }?.let { Profile(it.path) }
        val input = when {
""" + section(batch, "            profile != null -> {", "            installedInfo != null &&") + """
            else -> null
        }
""" + section(batch, "        if (input == null) {", "            // A saved variant needs") + """
            error("Unexpected download planning")
        }
        BatchPatchItem(BatchItemState.READY, input)
    }
}
private class BatchPreview(val fs: Filesystem) {
    val pm = PM()
    val originals = fs.originalAppPackageDir("test.splits").apply { mkdirs() }
    suspend fun read(remembered: File?, retained: File?, attachedInput: SelectedApp.Local? = null): SelectedApp.Local? {
        val owner = retained?.copyTo(originals.resolve("1_1_original.${retained.extension}"))
        return try { resolve(remembered, attachedInput) } finally { owner?.delete() }
    }
    suspend fun resolve(remembered: File?, attachedInput: SelectedApp.Local? = null) = withContext(Dispatchers.IO) {
        val resolvedPackageName = "test.splits"
        val installedRecord = remembered?.let { Record(resolvedPackageName, it.path) }
        val deviceInstalledRecord: Record? = null
        val targetVersion: String? = "1"
        val targetVersionCode: Long? = 1L
        val installedRetry: SelectedApp.Installed? = null
        val replanInstalled = false
        val profileInputs: BatchProfileInputs? = null
        val hasExplicitInput = false
""" + remembered + section(batch, "        val retainedOriginal", "                if (attachedInput.packageName") + """
                check(attachedInput.packageName == resolvedPackageName)
                attachedInput
            }
""" + section(batch, "            validRememberedSource != null ->", "            profile != null ->") + """
            else -> null
        }
        input
    }
}

// Keep the nested modules readable but vary the config's declared size in the ZIP directory.
fun boundaryConfig(file: File, reason: String, over: Boolean) {
    ZipOutputStream(file.outputStream()).use { out ->
        out.putNextEntry(ZipEntry("base.apk")); out.write(apk())
        out.putNextEntry(ZipEntry("split_config.en.apk")); out.write(apk("config.en"))
    }
    val bytes = java.nio.ByteBuffer.wrap(file.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    val first = bytes.getInt(bytes.capacity() - 22 + 16)
    val directory = first + 46 + bytes.getShort(first + 28) + bytes.getShort(first + 30) + bytes.getShort(first + 32)
    check(bytes.getInt(directory) == 0x02014b50)
    val size = if (reason == "size") SplitApkPreparer.MAX_EXTRACTED_ENTRY_BYTES + (if (over) 1 else 0)
               else 70_000L * (if (over) 1001 else 1000)
    bytes.putInt(directory + 24, size.toInt())
    bytes.putInt(directory + 20, if (reason == "size") size.toInt() else 70_000)
    file.writeBytes(bytes.array())
    ZipFile(file).use { zip ->
        val config = zip.getEntry("split_config.en.apk")
        check(config.size == size && config.size + zip.getEntry("base.apk").size < SplitApkPreparer.MAX_TOTAL_EXTRACTED_BYTES)
        val error = runCatching { SplitApkPreparer.requireSupportedSplitEntry(config) }.exceptionOrNull()
        if (over) check(error is IllegalArgumentException && error.message!!.contains(if (reason == "size") "size limit" else "compressed"))
        else check(error == null)
    }
}

suspend fun checkProfileSubmitCache() {
    val failures = mutableListOf<String>()
    for (ext in listOf("apks", "apk")) for (mode in listOf("repeat", "cancel", "changed", "aggregate", "denied")) {
        val id = "temporary-profile-submit-$ext-$mode"
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            val pm = PreviewPM(root)
            val other = root.resolve("other.apk").also { bundle(it, root = null) }
            val shared = File(checkNotNull(pm.getPatchInputInfo(other)?.applicationInfo).sourceDir)
            val sibling = SelectedPreview(pm, root)
            val icon = File(checkNotNull(sibling.read(other)?.applicationInfo).sourceDir)
            check(shared != icon && shared.isFile && icon.isFile)
            val before = root.walk().toSet()
            repeat(2) { index ->
                val file = other.copyTo(root.resolve("input-$index.$ext"))
                val setup = ProfileSetup(pm, "test.splits")
                setup.openTemporary(file)
                val target = setup.selectedApp
                val displayed = root.walk().toSet()
                pm.packageManager.reads = 0
                PreviewZip.opens = 0
                try {
                    when (mode) {
                        "repeat" -> repeat(2) {
                            check(coroutineScope { setup.submit() } === target && !setup.showSourceSelector)
                            check(pm.packageManager.reads == it + 1)
                        }
                        "cancel" -> coroutineScope {
                            val attempt = async(start = CoroutineStart.LAZY) { setup.submit() }
                            pm.packageManager.afterParse = { base ->
                                check(base.isFile && base != file)
                                attempt.cancel(CancellationException("cancel after extraction"))
                            }
                            val error = runCatching { attempt.await() }.exceptionOrNull()
                            check(error is CancellationException && error.message == "cancel after extraction")
                            check(pm.packageManager.reads == 1 && !setup.showSourceSelector && setup.selectedApp === target)
                        }
                        else -> {
                            when (mode) {
                                "aggregate" -> aggregateBundle(file, over = true)
                                "denied" -> setup.splitWorkspace = other // Not a directory. Never fall back to shared storage.
                                else -> ZipOutputStream(file.outputStream()).use { outer ->
                                    for (split in listOf(null, "config.en")) {
                                        outer.putNextEntry(ZipEntry(if (split == null) "base.apk" else "split_config.en.apk"))
                                        val nested = ByteArrayOutputStream()
                                        ZipOutputStream(nested).use { module ->
                                            module.putNextEntry(ZipEntry("AndroidManifest.xml"))
                                            module.write(manifest("other.app", split))
                                        }
                                        outer.write(nested.toByteArray())
                                    }
                                }
                            }
                            val error = runCatching { coroutineScope { setup.submit() } }.exceptionOrNull()
                            if (error !is CancellationException || error.message != "Invalid profile APK" ||
                                !setup.showSourceSelector || !setup.requiresSourceSelection || setup.selectedApp !is SelectedApp.Search
                            ) failures += "$id-not-rejected"
                            if (mode == "changed") check(pm.packageManager.reads == 1)
                            else if (pm.packageManager.reads != 0 || PreviewZip.opens != 0) failures += "$id-unexpected-read"
                        }
                    }
                    if (root.walk().toSet() != displayed) failures += "$id-before-close"
                } finally {
                    pm.packageManager.afterParse = null
                    setup.onCleared()
                }
                check(!file.exists() && pm.readPackage(shared).packageName == "test.splits" && pm.readPackage(icon).packageName == "test.splits")
                val extra = root.walk().toSet() - before
                if (extra.isNotEmpty()) failures += "$id-after-close:${extra.map { it.extension }}"
            }
            sibling.close()
            println("manual $id ok=${failures.none { it.startsWith(id) }}")
        } finally { root.deleteRecursively() }
    }
    check(failures.isEmpty()) { "profile submit cache: $failures" }
}

suspend fun checkSelectorCache() {
    val root = kotlin.io.path.createTempDirectory().toFile()
    try {
        val pm = PreviewPM(root)
        val source = root.resolve("source.apk").apply { bundle(this, root = null) }
        val workspace = root.resolve("workspace").apply { mkdir() }
        val approved = root.resolve("approved").apply { mkdir() }
        suspend fun pick(): File {
            val staged = requireNotNull(Picker(workspace).pick(source, false))
            check(staged.file.extension == "apk" && staged.packageName == "test.splits")
            return staged.file.promoteApprovedInput(approved, "selector-") {}
        }
        fun PackageInfo?.iconSource(): File {
            check(this?.packageName == "test.splits")
            return File(requireNotNull(applicationInfo).sourceDir).also {
                check(pm.readPackage(it).packageName == "test.splits")
            }
        }
        val first = pick()
        val shared = pm.getPatchInputInfo(first).iconSource()
        val live = SelectedPreview(pm, workspace)
        val retained = live.read(first).iconSource()
        val before = root.walk().filter { it.isFile }.toSet()
        val paths = mutableSetOf<File>()
        repeat(5) {
            val file = pick()
            check(paths.add(file))
            val owner = SelectedPreview(pm, workspace)
            val icon = owner.read(file).iconSource()
            check(file.delete() && icon.isFile)
            owner.close()
            check(retained.isFile && shared.isFile)
        }
        val leftovers = root.walk().filter { it.isFile && it !in before }.toList()
        println("selector-cache picks=${paths.size} bases=${leftovers.count { it.extension == "apk" }} markers=${leftovers.count { it.extension == "version" }} bytes=${leftovers.sumOf { it.length() }}")
        check(leftovers.isEmpty()) { "orphaned selector preview files: ${leftovers.size}" }
        // A different screen can own another preview of the same path.
        val other = SelectedPreview(pm, workspace)
        val sibling = other.read(first).iconSource()
        check(setOf(sibling, retained, shared).size == 3)
        other.close()
        check(!sibling.exists() && retained.isFile && shared.isFile)
        println("PASS: selector same-path owners")

        var displayed = retained
        for (cancel in listOf(true, false)) coroutineScope {
            val entered = CompletableDeferred<File>()
            val release = java.util.concurrent.CountDownLatch(1)
            pm.packageManager.afterParse = { file ->
                entered.complete(file)
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            val attempt = launch { live.read(first) }
            try {
                val pending = withTimeout(5000) { entered.await() }
                pm.packageManager.afterParse = null
                check(pending.isFile && displayed.isFile && pending != displayed)
                if (cancel) attempt.cancel() else {
                    val replacement = pick()
                    val next = live.read(replacement).iconSource()
                    check(!displayed.exists() && pending.isFile)
                    displayed = next
                }
                release.countDown()
                attempt.join()
                check(attempt.isCancelled == cancel)
                check(!pending.parentFile.exists() && displayed.isFile && shared.isFile)
                println("PASS: selector pending " + if (cancel) "cancelled" else "superseded")
            } finally {
                pm.packageManager.afterParse = null
                release.countDown()
                attempt.cancelAndJoin()
            }
        }
        live.close()
        check(!displayed.exists() && shared.isFile && first.isFile)
        check(workspace.listFiles()!!.isEmpty())
        println("PASS: selector preview released on clear")
    } finally { root.deleteRecursively() }
}

suspend fun checkPreviews() {
    val root = kotlin.io.path.createTempDirectory().toFile()
    val pm = PreviewPM(root)
    val fs = Filesystem(root)
    val failures = mutableListOf<String>()
    val saved = SavedPreview(fs)
    val batch = BatchPreview(fs)
    suspend fun priorReferences() {
        val valid = root.resolve("source.apks").also { bundle(it, root = null) }
        val replacement = SelectedApp.Local("test.splits", "2", valid, false, 2L)
        val exact = batch.originals.resolve("1_1_original.apks")
        val legacy = batch.originals.resolve("1_original.apks")
        val remembered = root.resolve("remembered.apks")
        val roots = listOf(batch.originals)
        suspend fun verify(id: String, test: suspend () -> Boolean) {
            val result = runCatching { test() }
            val ok = result.getOrNull() == true
            println("manual $id ok=$ok error=${result.exceptionOrNull()}")
            if (!ok) failures += id
        }
        suspend fun profile(kind: String, file: File, valid: Boolean, pkg: String = "test.splits") {
            verify("$kind-profile-launch") {
                val setup = ProfileSetup(pm, pkg)
                setup.launch(file)
                val original = setup.selectedApp as SelectedApp.Local
                pm.packageManager.reads = 0
                PreviewZip.opens = 0
                setup.preview()
                val autoPatch = setup.autoPatch(file)
                val result = runCatching { setup.submit() }
                if (valid) {
                    check(autoPatch)
                    check(result.getOrThrow() == original.copy(resolved = true) && !setup.showSourceSelector)
                } else {
                    check(!autoPatch && result.exceptionOrNull() is CancellationException && setup.selectedApp is SelectedApp.Search &&
                        setup.showSourceSelector && setup.requiresSourceSelection) { "submitted=$result selected=${setup.selectedApp}" }
                    if (kind != "wrong-package") check(pm.packageManager.reads == 0 && PreviewZip.opens == 0)
                    setup.selectedApp = replacement.copy(temporary = true)
                    if (pkg == replacement.packageName) {
                        check(setup.submit() == setup.selectedApp)
                    } else {
                        check(runCatching { setup.submit() }.exceptionOrNull() is CancellationException) {
                            "foreign temporary replacement submitted"
                        }
                        check(setup.selectedApp is SelectedApp.Search && setup.showSourceSelector)
                    }
                }
                true
            }
        }
        suspend fun preview(kind: String, file: File, validInput: Boolean) {
            profile(kind, file, validInput)
            val bytes = file.readBytes()
            val routes = mapOf<String, suspend () -> PackageInfo?>(
                "card" to { loadPatchProfileApkIconInfo(file, pm, fs)?.packageInfo },
                "setup" to { SelectedPreview(pm, root).read(file, temporary = false) },
                "temporary" to {
                    val owner = SelectedPreview(pm, root)
                    try { owner.read(file) } finally { owner.close() }
                },
                "signing" to { pm.getPackageInfo(file, includeSigning = true) }
            )
            for ((route, read) in routes) verify("$kind-preview-$route") {
                pm.packageManager.reads = 0
                PreviewZip.opens = 0
                val info = read()
                check(file.readBytes().contentEquals(bytes))
                if (validInput) info?.packageName == "test.splits"
                else info == null && pm.packageManager.reads == 0 && PreviewZip.opens == 0
            }
        }
        for (kind in listOf("malformed", "vanished")) {
            if (kind == "malformed") {
                remembered.writeText("UPM_SHARED_APK_V1\\ninvalid")
            } else {
                SharedApkFiles.copy(valid, remembered, roots)
                check(SharedApkFiles.resolve(remembered).delete())
            }
            preview(kind, remembered, validInput = false)
            verify("$kind-profile-cancel") {
                val inputs = BatchProfileInputs(root)
                var returned = false
                val result = runCatching {
                    coroutineScope {
                        val job = currentCoroutineContext().job
                        val source = object : File(remembered.path) {
                            override fun isFile(): Boolean {
                                job.cancel()
                                return super.isFile()
                            }
                        }
                        inputs.snapshot(source)
                        returned = true
                    }
                }
                inputs.retainOnly(emptySet())
                !returned && result.exceptionOrNull() is CancellationException && remembered.isFile
            }
            verify("$kind-profile-plan") {
                val copies = root.resolve("copies-$kind").apply { mkdir() }
                val inputs = BatchProfileInputs(copies)
                val slots = linkedMapOf("broken" to remembered, "valid" to valid)
                val original = remembered.readBytes()
                val plan = ProfilePlan(fs, slots)
                val rows = plan.resolve(slots.keys.toList(), inputs)
                check(rows.map { it.key } == slots.keys.toList())
                check(rows.first().state == BatchItemState.NEEDS_APK && rows.first().input == null)
                val copy = requireNotNull(rows.last().input).file
                check(rows.last().state == BatchItemState.READY && inputs.owns(copy))
                inputs.retainOnly(setOf(copy))
                check(copies.listFiles()!!.single() == copy && copy.readBytes().contentEquals(valid.readBytes()))
                inputs.retainOnly(emptySet())
                copies.listFiles()!!.isEmpty() && valid.isFile && remembered.readBytes().contentEquals(original)
            }
            verify("$kind-remembered-replacement") { batch.resolve(remembered, replacement) === replacement }
            remembered.copyTo(exact)
            verify("$kind-retained-replacement") { batch.resolve(null, replacement) === replacement }
            verify("$kind-no-input") { batch.resolve(remembered) == null }
            // Keep the legacy file unpooled so the missing blob stays missing.
            valid.copyTo(legacy)
            verify("$kind-retained-fallback") { batch.resolve(null)?.file == legacy }
            verify("$kind-remembered-fallback") {
                check(exact.delete())
                batch.resolve(remembered)?.file == legacy
            }
            check(legacy.delete())
        }
        boundaryConfig(exact, "size", over = true)
        valid.copyTo(legacy)
        verify("unreadable-retained-fallback") { batch.resolve(null)?.file == legacy }
        check(exact.delete() && legacy.delete())
        SharedApkFiles.copy(valid, exact, roots)
        val blob = SharedApkFiles.resolve(exact)
        valid.copyTo(legacy)
        verify("valid-retained-priority") { blob != exact && batch.resolve(null)?.file == blob }
        verify("valid-retained-replacement") { batch.resolve(null, replacement) === replacement }
        verify("valid-retained-cancel") {
            PreviewZip.cancel = true
            try { runCatching { batch.resolve(null) }.exceptionOrNull() is CancellationException }
            finally { PreviewZip.cancel = false }
        }
        legacy.writeText("UPM_SHARED_APK_V1\\ninvalid")
        verify("valid-before-malformed-retained") { batch.resolve(null)?.file == blob }
        check(exact.delete() && legacy.delete() && blob.isFile)
        SharedApkFiles.copy(valid, remembered, roots)
        verify("valid-remembered-reference") { batch.resolve(remembered)?.file == blob }
        preview("shared-split", remembered, validInput = true)
        val standalone = root.resolve("standalone.apk").apply { writeBytes(apk()) }
        preview("standalone", standalone, validInput = true)
        val reference = root.resolve("reference.apk")
        SharedApkFiles.copy(standalone, reference, roots)
        preview("shared-apk", reference, validInput = true)
        profile("wrong-package", reference, false, "other.app")
        verify("temporary-profile-preview-mismatch") {
            val setup = ProfileSetup(pm, "other.app")
            setup.selectedApp = replacement.copy(temporary = true)
            setup.preview()
            setup.selectedApp is SelectedApp.Search && setup.showSourceSelector
        }
        verify("temporary-profile-bytes-mismatch") {
            val setup = ProfileSetup(pm, "other.app")
            setup.selectedApp = replacement.copy(temporary = true, packageName = "other.app")
            runCatching { setup.submit() }.exceptionOrNull() is CancellationException && setup.showSourceSelector
        }
        verify("temporary-matching-profile-submit") {
            val setup = ProfileSetup(pm, "test.splits")
            setup.selectedApp = replacement.copy(temporary = true)
            setup.submit() == setup.selectedApp && !setup.showSourceSelector
        }
        verify("temporary-non-profile-submit") {
            val setup = ProfileSetup(pm, "other.app", null)
            setup.selectedApp = replacement.copy(temporary = true)
            setup.preview()
            setup.submit() == setup.selectedApp && !setup.showSourceSelector
        }
        for (mode in listOf("missing", "lost", "cancel", "valid", "unrelated-parent", "left", "main")) {
            verify("profile-options-$mode") {
                val setup = ProfileSetup(pm, "test.splits")
                if (mode == "lost" || mode == "valid") {
                    val copy = root.resolve("options-$mode.apk").also { reference.copyTo(it) }
                    setup.launch(copy)
                    setup.preview()
                    check((setup.selectedApp as SelectedApp.Local).resolved)
                    if (mode == "lost") check(copy.delete())
                } else {
                    setup.selectedApp = SelectedApp.Search("test.splits", "1")
                    setup.requiresSourceSelection = true
                    setup.cancel = mode == "cancel"
                    setup.showSourceSelector = setup.cancel
                }
                checkOptionsRoute(mode, setup)
            }
        }
        verify("lost-after-preview-profile-submit") {
            val setup = ProfileSetup(pm, "test.splits")
            val copy = root.resolve("late.apk").also { reference.copyTo(it) }
            setup.launch(copy)
            setup.preview()
            check((setup.selectedApp as SelectedApp.Local).resolved && setup.autoPatch(copy))
            copy.writeText("UPM_SHARED_APK_V1\\ninvalid")
            val result = runCatching { setup.submit() }
            check(result.exceptionOrNull() is CancellationException && setup.showSourceSelector) { "submitted=$result" }
            true
        }
        verify("profile-submit-cancel") {
            val setup = ProfileSetup(pm, "test.splits")
            setup.launch(reference)
            setup.preview()
            val interrupted = object : File(reference.path) {
                override fun isFile(): Boolean = throw CancellationException("profile read cancelled")
            }
            val current = (setup.selectedApp as SelectedApp.Local).copy(file = interrupted)
            setup.selectedApp = current
            val result = runCatching { setup.submit() }
            check(result.exceptionOrNull() is CancellationException && result.exceptionOrNull()?.message == "profile read cancelled") {
                "submitted=$result"
            }
            setup.selectedApp == current && !setup.showSourceSelector
        }
        verify("profile-submit-superseded") {
            val setup = ProfileSetup(pm, "test.splits")
            setup.launch(reference)
            setup.preview()
            pm.packageManager.afterParse = { setup.selectedApp = replacement }
            val result = try { runCatching { setup.submit() } } finally { pm.packageManager.afterParse = null }
            check(result.exceptionOrNull() is CancellationException && setup.selectedApp == replacement) { "submitted=$result" }
            !setup.showSourceSelector
        }
        verify("reference-preview-cancel") {
            val cancelled = object : File(reference.path) {
                override fun isFile(): Boolean = throw CancellationException("resolve cancelled")
            }
            val error = runCatching { pm.getPatchInputInfo(cancelled) }.exceptionOrNull()
            error is CancellationException && error.message == "resolve cancelled"
        }
        verify("profile-display-cancel") {
            val workspace = object : File(root.path) {
                override fun mkdirs(): Boolean = throw CancellationException("display cancelled")
            }
            val error = runCatching { loadPatchProfileApkIconInfo(valid, pm, Filesystem(workspace)) }.exceptionOrNull()
            error is CancellationException && error.message == "display cancelled"
        }
    }
    suspend fun manual(file: File, reason: String) {
        val routes = mapOf<String, suspend () -> String?>(
            "patches" to { saved.read(file)?.packageName },
            "remembered" to { batch.read(file, null)?.packageName },
            "retained" to { batch.read(null, file)?.packageName }
        )
        for ((route, read) in routes) {
            val id = "$reason-${file.extension}-$route"
            PreviewZip.opens = 0
            saved.pm.reads = 0
            batch.pm.reads = 0
            PreviewZip.cancel = reason == "cancel"
            val result = try { runCatching { read() } } finally { PreviewZip.cancel = false }
            val reads = saved.pm.reads + batch.pm.reads
            val opens = PreviewZip.opens
            val ok = when (reason) {
                "cancel" -> result.exceptionOrNull() is CancellationException && opens == 1 && reads == 0
                "exact", "exact-size", "exact-ratio" -> result.getOrNull() == "test.splits" && opens >= 3 && reads == 1
                else -> result.isSuccess && result.getOrNull() == null && opens == 0 && reads == 0
            }
            check(root.listFiles()!!.none { it.name.startsWith("inspect-") })
            println("manual $id ok=$ok opens=$opens reads=$reads error=${result.exceptionOrNull()}")
            if (!ok) failures += id
        }
    }
    suspend fun rejected(file: File, reason: String) {
        manual(file, reason)
        suspend fun generic(route: String, read: suspend () -> PackageInfo?) {
            PreviewZip.opens = 0
            pm.packageManager.reads = 0
            // Do not let a previous route's cached base hide a nested read.
            root.resolve("split-package-info").deleteRecursively()
            val result = runCatching { read() }
            val id = "$reason-${file.extension}-$route"
            val ok = result.isSuccess && result.getOrNull() == null && PreviewZip.opens == 0 && pm.packageManager.reads == 0
            println("preview $id generic=$ok opens=${PreviewZip.opens} error=${result.exceptionOrNull()}")
            if (!ok) failures += id
        }
        generic("picker") { loadApkIconInfo(file.toPath(), pm, fs)?.packageInfo }
        generic("profile") { loadPatchProfileApkIconInfo(file, pm, fs)?.packageInfo }
        generic("selected") { SelectedPreview(pm, root).read(file) }
    }
    val originalLimit = SplitApkFiles.MAX_METADATA_BYTES
    try {
        priorReferences()
        for (ext in listOf("apks", "apk")) {
            for (reason in listOf("size", "ratio")) {
                val file = root.resolve("$reason.$ext")
                boundaryConfig(file, reason, over = false)
                manual(file, "exact-$reason")
                boundaryConfig(file, reason, over = true)
                rejected(file, reason)
            }
        }
        withSmallSplitLimit {
            SplitApkFiles.MAX_METADATA_BYTES = SplitApkPreparer.MAX_TOTAL_EXTRACTED_BYTES
            checkProfileSubmitCache()
            val standalone = root.resolve("standalone.apk")
            bundle(standalone, root = manifest("outer.app"))
            PreviewZip.opens = 0
            check(loadApkIconInfo(standalone.toPath(), pm, fs)?.packageInfo?.packageName == "outer.app")
            check(PreviewZip.opens == 0)
            for (ext in listOf("apks", "apk")) {
                for (over in listOf(false, true)) {
                    val file = root.resolve("preview-$over.$ext")
                    aggregateBundle(file, over)
                    if (over) {
                        rejected(file, "aggregate")
                        val valid = root.resolve("preview-false.$ext")
                        val fallback = batch.read(file, valid)?.file == batch.originals.resolve("1_1_original.$ext")
                        println("manual fallback-$ext ok=$fallback")
                        if (!fallback) failures += "fallback-$ext"
                        val replacement = SelectedApp.Local("test.splits", "2", standalone, false, 2L)
                        check(batch.read(file, valid, replacement) === replacement)
                        println("manual replacement-$ext ok=true")
                        continue
                    }
                    manual(file, "exact")
                    manual(file, "cancel")
                    PreviewZip.cancel = true
                    try {
                        val error = runCatching { loadApkIconInfo(file.toPath(), pm, fs) }.exceptionOrNull()
                        check(error is CancellationException && error.message == "preview cancelled")
                        val pmError = runCatching { pm.getPatchInputInfo(file) }.exceptionOrNull()
                        check(pmError is CancellationException && pmError.message == "preview cancelled")
                        println("preview $ext cancellation propagated")
                    } finally { PreviewZip.cancel = false }
                    PreviewZip.opens = 0
                    val info = loadApkIconInfo(file.toPath(), pm, fs)
                    val opens = PreviewZip.opens
                    println("preview $ext over=$over opens=$opens package=${info?.packageInfo?.packageName}")
                    check(opens >= 3 && info?.packageInfo?.packageName == "test.splits")
                    check(pm.getPackageInfo(file)?.packageName == "test.splits")
                    pm.packageManager.rejectAndCancelFallback = true
                    val fallback = try { runCatching { pm.getPatchInputInfo(file) }.exceptionOrNull() }
                                   finally { PreviewZip.cancel = false; pm.packageManager.rejectAndCancelFallback = false }
                    val propagated = fallback is CancellationException && fallback.message == "preview cancelled"
                    println("preview $ext fallback cancellation=$propagated")
                    if (!propagated) failures += "$ext-fallback-cancellation"
                }
            }
        }
        check(failures.isEmpty()) { "Invalid previews: $failures" }
    } finally {
        SplitApkFiles.MAX_METADATA_BYTES = originalLimit
        root.deleteRecursively()
    }
}
""", encoding="utf-8")
    inspector = work / "SplitApkInspector.kt"
    original = next(source for source in sources if source.name == inspector.name)
    inspector.write_bytes(original.read_bytes())
    sources[sources.index(original)] = inspector
    # Count actual nested opens, including discovery, manifest scans and extraction.
    for name in ("SplitApkFiles.kt", "SplitManifestInspector.kt"):
        copy = work / name
        copy.write_text((shared / name).read_text(encoding="utf-8"), encoding="utf-8")
        sources.append(copy)
    for source in sources:
        if source.parent != work:
            continue
        code = source.read_text(encoding="utf-8").replace("ZipFile(source)", "PreviewZip(source)").replace(
            "= ::ZipFile", "= ::PreviewZip"
        )
        if source.name == "SplitApkFiles.kt":
            # Use the same adjustable aggregate cap in both readers.
            code = code.replace("const val MAX_METADATA_BYTES =", "var MAX_METADATA_BYTES =")
        source.write_text(code, encoding="utf-8")
    with (work / "SplitApkPreparer.kt").open("a", encoding="utf-8") as out:
        out.write("""
class PreviewZip(file: File) : ZipFile(file) {
    companion object {
        @Volatile var opens = 0
        @Volatile var cancel = false
    }
    override fun getInputStream(entry: ZipEntry): java.io.InputStream {
        if (entry.name.endsWith(".apk")) {
            opens++
            if (cancel) throw java.util.concurrent.CancellationException("preview cancelled")
        }
        return super.getInputStream(entry)
    }
}
""")
    return sources


def main():
    base = Path(__file__).with_name("bundle-ui-issues-test.py")
    ns = {"__file__": str(base)}
    exec(base.read_text().split('(ROOT / "build").mkdir')[0], ns)
    root = ns["ROOT"]
    manager = root / "app/src/main/java/app/universal/patch/manager"
    shared = root / "shared/merger/src/main/java/app/universal/patch/manager/patcher/split"
    vm = manager / "ui/viewmodel"
    setup = (vm / "SelectedAppInfoViewModel.kt").read_text(encoding="utf-8")
    installer = (vm / "SplitApkInstallerViewModel.kt").read_text(encoding="utf-8")
    selector = (vm / "AppSelectorViewModel.kt").read_text(encoding="utf-8")
    fixture = """
import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import java.io.*
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
""" + section(selector, "internal suspend fun File.promoteApprovedInput(", "class AppSelectorViewModel(") + """
class Uri(val file: File)
sealed interface SelectedApp {
    data class Local(val packageName: String, val version: String, val file: File, val temporary: Boolean, val versionCode: Long? = null, val resolved: Boolean = true) : SelectedApp
    data class Installed(val packageName: String, val version: String = "1", val versionCode: Long? = 1L) : SelectedApp
    object Download : SelectedApp
    data class Search(val packageName: String, val version: String?) : SelectedApp
}
object R { object string {
    const val failed_to_load_apk = "invalid"
    const val merge_split_apk_input_missing = "missing"; const val merge_split_apk_input_invalid = "invalid"
    const val split_installer_extracting = "extracting"
} }
data class Status(val statusMessage: String = "")
class Picker(val storageInputDir: File) {
    val splitWorkspace = storageInputDir; val pm = PM(); val app = this; val contentResolver = this
    val stateFlow = MutableStateFlow(Status()); val kept = mutableSetOf<File>()
    fun getString(text: String) = text
    fun appendLog(text: String) {}
    fun openInputStream(uri: Uri) = uri.file.inputStream()
    fun resolveExtension(uri: Uri) = uri.file.extension.takeIf { it in APK_FILE_EXTENSIONS }.orEmpty()
    fun trackTemporaryLocalCleanup(app: SelectedApp.Local) { check(app.temporary); kept += app.file }
""" + section(setup, "    private suspend fun loadLocalApk(uri:", "    private fun resolveExtension(") + section(
        setup, "    private sealed interface LocalApkLoadResult", "\n    }"
    ) + """
    }
    suspend fun pick(source: File, uri: Boolean): SelectedApp.Local? = when (
        val result = if (uri) loadLocalApk(Uri(source)) else loadLocalApk(source)
    ) {
        LocalApkLoadResult.Failed -> null
        LocalApkLoadResult.InvalidType -> error("unexpected unsupported input")
        is LocalApkLoadResult.Success -> result.app
    }
""" + section(installer, "    private suspend fun prepareSplitApkFiles(", '    @Suppress("DEPRECATION")') + """
    suspend fun extract(source: File, uri: Boolean, work: File): List<File> {
        val file = if (uri) stageSplitInstallInput(work, source.name, {}) { source.inputStream() } else source
        return prepareSplitApkFiles(file, work, uri)
    }
}
""" + section(installer, "internal fun stageSplitInstallInput(", "private val PACKAGE_NAME_PATTERN") + """
fun main() = runBlocking {
    checkPreviews()
    checkSelectorCache()
    for (uri in listOf(false, true)) {
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            val stage = root.resolve("stage").apply { mkdir() }
            val legacy = stage.resolve("profile_input.apk").apply { writeText("previous selection") }
            val picker = Picker(stage)
            val source = root.resolve("app.apk"); bundle(source)
            val original = source.readBytes()
            val previous = requireNotNull(picker.pick(source, uri))
            check(previous.packageName == "test.splits" && previous.versionCode == 1L)
            check(previous.file.extension == "apks" && previous.file.readBytes().contentEquals(original))
            check(picker.kept.single() == previous.file && source.readBytes().contentEquals(original))
            val work = root.resolve("installer").apply { mkdir() }
            val entries = picker.extract(source, uri, work)
            check(entries.map { it.name } == listOf("base.apk", "split_config.en.apk"))
            check(work.listFiles()!!.filter(File::isFile).single().extension == "apks")
            check(source.readBytes().contentEquals(original))
            for (extension in listOf("apks", "apk")) {
                val bad = root.resolve("bad.$extension")
                for (config in listOf(apk(), apk("config.en").copyOf(8))) {
                    bundle(bad, config = config)
                    check(picker.pick(bad, uri) == null && bad.isFile)
                }
            }
            check(picker.pick(root.resolve("missing.apk"), uri) == null)
            picker.pm.rejectBase = true
            check(picker.pick(source, uri) == null)
            picker.pm.rejectBase = false; picker.pm.cancelInspection = true
            check(runCatching { picker.pick(source, uri) }.exceptionOrNull() is CancellationException)
            picker.pm.cancelInspection = false
            check(stage.listFiles()!!.toSet() == setOf(previous.file, legacy))
            check(previous.file.readBytes().contentEquals(original) && legacy.readText() == "previous selection")
            for (platform in listOf(false, true)) {
                val carrier = root.resolve("carrier.apk")
                bundle(carrier, root = if (platform) byteArrayOf(1, 2, 3) else manifest("outer.app"))
                val bytes = carrier.readBytes()
                picker.pm.outer = if (platform) PackageInfo("outer.app") else null
                val selected = picker.pick(carrier, uri)
                if (platform) check(selected?.packageName == "outer.app" && selected.file.extension == "apk")
                else check(selected == null)
                val rejected = root.resolve("reject-$platform").apply { mkdir() }
                check(runCatching { picker.extract(carrier, uri, rejected) }.exceptionOrNull() is IOException)
                check(!rejected.resolve("apks").exists() && carrier.readBytes().contentEquals(bytes))
            }
        } finally { root.deleteRecursively() }
    }
}
"""
    versions = tomllib.loads((root / "gradle/libs.versions.toml").read_text())["versions"]
    deps = ns["deps"] + [ns["artifact"]("com.github.MorpheApp", "ARSCLib", versions["arsclib"]["strictly"])]
    with tempfile.TemporaryDirectory(prefix="local-apk-") as directory:
        work = Path(directory)
        src, classes = work / "Main.kt", work / "classes"
        src.write_text(fixture, encoding="utf-8")
        java, cp = ns["JAVA"], ns["cp"]
        subprocess.run([java, "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-classpath", cp(deps), "-d", classes, src,
                        manager / "data/platform/SharedApkFiles.kt", manager / "domain/storage/CacheCleanupGuard.kt",
                        manager / "util/FilenameUtils.kt",
                        *preview_sources(manager, shared, work)],
                       check=True, timeout=90)
        for flags in ([], ["-ea"]):
            subprocess.run([java, *flags, "-Djava.io.tmpdir=" + str(work), "-cp", cp([classes] + deps), "MainKt"],
                           check=True, timeout=30)


if __name__ == "__main__":
    main()
