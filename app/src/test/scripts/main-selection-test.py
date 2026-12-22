"""Exercise storage and Repatch handoffs to MainActivity navigation."""
from pathlib import Path
import subprocess
import tempfile


base = Path(__file__).with_name("bundle-ui-issues-test.py")
ns = {"__file__": str(base)}
exec(base.read_text().split('(ROOT / "build").mkdir')[0], ns)
root = ns["ROOT"]
manager = root / "app/src/main/java/app/universal/patch/manager"
vm = (manager / "ui/viewmodel/MainViewModel.kt").read_text(encoding="utf-8")
dashboard = (manager / "ui/screen/DashboardScreen.kt").read_text(encoding="utf-8")
repository = (manager / "domain/repository/DownloadedAppRepository.kt").read_text(encoding="utf-8")
activity = (manager / "MainActivity.kt").read_text(encoding="utf-8")
picker = (manager / "ui/viewmodel/SelectedAppInfoViewModel.kt").read_text(encoding="utf-8")
nav = (manager / "ui/model/navigation/Nav.kt").read_text(encoding="utf-8")


def section(text, start, end):
    pos = text.index(start)
    return text[pos:text.index(end, pos)]


fixture = '''
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

private typealias PatchSelection = String
private typealias PatchProfilePayload = String
sealed interface SelectedApp {
    data class Search(val packageName: String, val version: String?) : SelectedApp
    data class Local(val packageName: String, val version: String, val file: File, val temporary: Boolean,
                     val resolved: Boolean = true, val versionCode: Long? = null) : SelectedApp
}
data class InstalledApp(val repatchSourcePath: String? = null, val version: String = "1",
                       val currentPackageName: String = "variant", val selectionPayload: String = "payload",
                       val installType: InstallType = InstallType.SAVED)
fun batchOriginalPackageName(entry: InstalledApp) = "pkg"
data class DownloadedApp(val packageName: String, val version: String, val directory: File)
private object SharedApkFiles {
    fun resolve(file: File) = file
    fun identical(a: File, b: File, check: () -> Unit) = a.isFile && b.isFile && a.readText() == b.readText()
}
private object CacheCleanupGuard { suspend fun <T> withCacheInUse(block: suspend () -> T) = block() }
private object Log { fun w(tag: String, msg: String, e: Exception) {} }
private const val tag = "test"
private val SelectedApp.Local.versionName get() = version
private object SplitArchiveDisplayResolver {
    fun resolvePackageInfo(file: File, temp: File, pm: Main, check: () -> Unit) =
        SelectedApp.Local("pkg", "1", file, false).takeIf { file.isFile }
}
''' + section(vm, 'internal data class RepatchBuild', 'class MainViewModel(') + '''
private object SelectedApplicationInfo {
''' + section(nav.split('data object SelectedApplicationInfo :', 1)[1], '    data class ViewModelParams(', ' : Parcelable') + '''
}
private open class Lifecycle { open fun onCleared() {} }
private class Main(val viewModelScope: CoroutineScope, val uiTempDir: File) : Lifecycle() {
    val fs = this
    val json = this
    val downloadedAppRepository = this
    val tempDir = uiTempDir
    val pm = this
    val dao = this
    var row: DownloadedApp? = null
    var beforeMark: () -> Unit = {}
    val used = mutableListOf<File>()
    fun getVersionCode(local: SelectedApp.Local) = local.file.readText().toLong()
    fun getApkFileForApp(item: DownloadedApp) = item.directory.resolve("base.apk").also { check(it.isFile) }
    suspend fun suggestedVersion(pkg: String) = "1"
    suspend fun getLatest(pkg: String, markUsed: Boolean) = get(pkg, "1", markUsed)
    suspend fun get(packageName: String, version: String, markUsed: Boolean = false): DownloadedApp? =
        row?.takeIf { it.packageName == packageName && it.version == version }?.also {
            if (markUsed) { beforeMark(); row?.let { used.add(it.directory) } }
        }
    suspend fun markUsedIfCurrent(pkg: String, version: String, directory: File): Int {
        beforeMark()
        if (row != DownloadedApp(pkg, version, directory)) return 0
        used.add(directory)
        return 1
    }
''' + section(repository, '    suspend fun markUsedIfCurrent(', '    suspend fun getLatest(') + '''
    val installedAppRepository = this
    val useMount = false
    val lookup = CompletableDeferred<Unit>()
    suspend fun get(key: String): Main? { if (key != "entry") return this; lookup.complete(Unit); awaitCancellation() }
    fun encodeToString(value: String) = value

''' + section(vm, '    private val appSelectChannel', '    private val legacyImportActivityChannel') + section(
    vm, '    private suspend fun findDownloadedApp(', '    fun selectApp(\n        packageName:') + '''
}
enum class InstallType { SAVED, MOUNT }
private data class Entry(val currentPackageName: String, val selectionPayload: String?, val installType: InstallType)
private class Picker(val input: SelectedApplicationInfo.ViewModelParams) {
    private val sourceEntryKey = input.sourceEntryKey
    private val profileId = input.profileId
    private val inputSelectionPayload = input.selectionPayloadJson
    private val optionsRepository = this
    private fun storedOptionPayload(key: String) = mapOf("pkg" to "green").getValue(key)
    val scopeReady = CompletableDeferred<Unit>()
    private suspend fun awaitScopedBundles() = scopeReady.await()
    var restored: String? = null
    private fun applySavedSelectionPayload(payload: String, patches: String): Job {
        restored = payload
        return Job().apply { complete() }
    }
    private fun loadOptionsFromRepository() {
        val target = input.app as SelectedApp.Local
''' + section(picker, '                    val rows = optionsRepository.storedOptionPayload(', '\n') + '''
        restored = "${input.patches}:$rows"
    }
    suspend fun restore(installedApp: Entry?) {
''' + section(picker, '            if (profileId == null && input.patches != null) {', '\n        }\n        savedConfigurationLoadJob') + '''
    }
}
private class Queue : CoroutineDispatcher() {
    val tasks = ArrayDeque<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.addLast(block) }
    fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
}
class MainSelection {
    private val dir = kotlin.io.path.createTempDirectory().toFile()
    private val ui = dir.resolve("ui").apply { mkdir() }
    private val queue = Queue()
    private val scope = CoroutineScope(SupervisorJob() + queue)
    private val vm = Main(scope, ui)
    private val args = this
    val batchQueue = true
    private val forward: (SelectedApp.Local) -> Job = ''' + section(
    activity,
    '{ app ->\n                    vm.selectApp(app, batchQueue', ',\n') + '''
    private fun pick(parent: File = ui, prefix: String = "selector-", temporary: Boolean = true) =
        SelectedApp.Local("pkg", "1", File.createTempFile(prefix, ".apk", parent).apply { writeText("apk") },
                          temporary, resolved = false)
    private val app = pick()
    private fun clear() { composableScope.cancel(); scope.cancel(); vm.onCleared(); queue.drain() }
    @org.junit.After fun cleanup() { clear(); dir.deleteRecursively() }

    @Test fun legacyVariantDoesNotBorrowBasePayloadOrOptions() = checkSource("pkg__bundle_0123456789ab", null, "variant:green")
    @Test fun savedVariantKeepsItsOptions() = checkSource("pkg__bundle_0123456789ab", "variant:blue", "variant:blue")
    @Test fun emptySavedPayloadWins() = checkSource("pkg__bundle_0123456789ab", "[]", "[]")
    @Test fun unkeyedSavedFallback() = checkSource(null, null, "base:red")
    @Test fun matchingSavedFallback() = checkSource("pkg", null, "base:red")
    private fun checkSource(key: String?, payload: String?, expected: String) {
        vm.selectApp(app, patches = "variant", selectionPayload = payload, sourceEntryKey = key, resolvedRepatch = true)
        queue.drain()
        val params = runBlocking { vm.appSelectFlow.first() }
        assertEquals(key, params.sourceEntryKey)
        assertEquals(payload, params.selectionPayloadJson)
        assertEquals("variant", params.patches)
        val picker = Picker(params)
        runBlocking {
            val restoration = launch(start = CoroutineStart.UNDISPATCHED) {
                picker.restore(Entry("pkg", "base:red", InstallType.SAVED))
            }
            assertNull(picker.restored)
            picker.scopeReady.complete(Unit)
            withTimeout(5_000) { restoration.join() }
        }
        assertEquals(expected, picker.restored)
    }
    @Test fun checkedTargetIsNotReplaced() {
        vm.selectApp(app, resolvedRepatch = true); queue.drain()
        assertEquals(app, runBlocking { vm.appSelectFlow.first().app })
        assertTrue(vm.used.isEmpty())
        val row = download("replacement", 2)
        vm.selectApp(SelectedApp.Search("pkg", "1"), batchQueue = true); queue.drain()
        assertEquals(row.directory.resolve("base.apk"), (runBlocking { vm.appSelectFlow.first().app } as SelectedApp.Local).file)
        assertEquals(listOf(row.directory), vm.used)
    }
    private fun download(name: String, code: Long): DownloadedApp {
        val folder = dir.resolve(name).apply { mkdir() }
        folder.resolve("base.apk").writeText(code.toString())
        return DownloadedApp("pkg", "1", folder).also { vm.row = it }
    }
    private val mainVm = vm
    private val composableScope = CoroutineScope(Dispatchers.Unconfined)
    private var pendingRepatchSourceWarning: Pair<String?, () -> Unit>? = null
    private val checked = mutableListOf<SelectedApp>()
    private enum class RepatchBlock { EMPTY }
    private fun repatchBlock(target: SelectedApp): RepatchBlock? {
        checked.add(target)
        return RepatchBlock.EMPTY.takeIf { (target as? SelectedApp.Local)?.versionCode == 2L }
    }
''' + section(dashboard, '    fun runRepatchOrWarn(', '        val block = withContext(') + '''
        val block = repatchBlock(target.app)
        when (block) {
            RepatchBlock.EMPTY -> Unit
''' + section(dashboard, '            null -> runRepatchOrWarn(', '    LaunchedEffect(announcementSystemEnabled)') + '''
    private fun warning() {
        runBlocking { launchRepatch(InstalledApp(), "patches") }
        assertNotNull(pendingRepatchSourceWarning)
        assertTrue(vm.used.isEmpty())
        assertEquals(1L, (checked.single() as SelectedApp.Local).versionCode)
        assertTrue((checked.single() as SelectedApp.Local).resolved)
    }
    private fun confirm() {
        val state = checkNotNull(pendingRepatchSourceWarning)
''' + section(dashboard.split('    pendingRepatchSourceWarning?.let { state ->', 1)[1],
              '                val action = state.second', '            },') + '''
        runBlocking { composableScope.coroutineContext.job.children.toList().joinAll() }
        queue.drain()
        assertNull(pendingRepatchSourceWarning)
    }
    private fun receive() = runBlocking { withTimeoutOrNull(500) { vm.appSelectFlow.first() } }
    private fun declined() {
        val delivered = receive()
        assertTrue("stale launch=$delivered usage=${vm.used}", delivered == null && vm.used.isEmpty())
    }
    @Test fun confirmationChecksReplacementBeforeLaunching() {
        val old = download("old", 1); warning()
        check(old.directory.deleteRecursively()); download("blocked", 2)
        confirm(); declined()
        assertEquals(listOf(1L, 2L), checked.map { (it as SelectedApp.Local).versionCode })
    }
    @Test fun confirmationUsesAllowedReplacement() {
        val old = download("old", 1); warning()
        check(old.directory.deleteRecursively()); val fresh = download("fresh", 3)
        confirm()
        val params = checkNotNull(receive())
        assertEquals(fresh.directory.resolve("base.apk"), (params.app as SelectedApp.Local).file)
        assertEquals(listOf(fresh.directory), vm.used)
        assertEquals(listOf(1L, 3L), checked.map { (it as SelectedApp.Local).versionCode })
    }
    @Test fun replacementWhileBufferedDoesNotUseEitherRow() {
        val old = download("old", 1); warning(); confirm()
        check(old.directory.deleteRecursively()); download("new", 1); declined()
    }
    @Test fun replacementDuringUsageDoesNotLaunch() {
        download("old", 1); warning()
        vm.beforeMark = { download("new", 1) }
        confirm(); declined()
        assertEquals("new", vm.row!!.directory.name)
    }
    @Test fun cancelledConfirmationDoesNotUsePreview() {
        download("old", 1); warning()
        composableScope.cancel()
        confirm(); declined()
    }
    @Test fun sameBytesDifferentDirectoryDoNotAuthorizeBufferedSelection() {
        val row = download("old", 1); warning(); confirm()
        download("other", 1)
        check(row.directory.resolve("base.apk").isFile)
        declined()
    }
    @Test fun missingBufferedFileDoesNotLaunch() {
        val old = download("old", 1); warning(); confirm()
        check(old.directory.deleteRecursively()); declined()
    }
    @Test fun validConfirmationUsesCheckedRowOnce() {
        val row = download("old", 1); warning(); confirm()
        val params = checkNotNull(receive())
        assertEquals(checked.last(), params.app)
        assertEquals("variant", params.sourceEntryKey)
        assertEquals("payload", params.selectionPayloadJson)
        assertEquals(listOf(row.directory), vm.used)
    }
    @Test fun dismissDoesNotUseCachedRow() {
        download("old", 1); warning(); pendingRepatchSourceWarning = null; queue.drain(); declined()
    }
    @Test fun rememberedFileSkipsWarningAndDownloadUsage() {
        val row = download("old", 1)
        val file = row.directory.resolve("base.apk")
        runBlocking { launchRepatch(InstalledApp(file.path), "patches") }; queue.drain()
        assertNull(pendingRepatchSourceWarning)
        assertFalse((checkNotNull(receive()).app as SelectedApp.Local).resolved)
        assertTrue(vm.used.isEmpty())
    }
    @Test fun bufferedClear() {
        val job = forward(app); queue.drain()
        assertTrue(job.isCompleted && !job.isCancelled && app.file.exists())
        clear()
        assertFalse("buffered selector leaked", app.file.exists())
    }
    @Test fun receiverCancelledBeforeResume() {
        var received = false
        val receiver = scope.launch { vm.appSelectFlow.first(); received = true }
        queue.drain()
        forward(app); queue.tasks.removeFirst().run()
        assertTrue(queue.tasks.isNotEmpty())
        receiver.cancel(); queue.drain()
        assertFalse(received)
        assertFalse("receiver lost selector", app.file.exists())
    }
    @Test fun neverStarted() {
        val job = vm.selectApp(app)
        job.cancel(); queue.drain()
        assertTrue(job.isCancelled)
        assertFalse("unstarted job leaked selector", app.file.exists())
    }
    @Test fun cancelledDuringLookup() {
        val job = vm.selectApp(app, sourceEntryKey = "entry"); queue.drain()
        assertTrue(vm.lookup.isCompleted && job.isActive)
        job.cancel(); queue.drain()
        assertFalse("lookup leaked selector", app.file.exists())
    }
    @Test fun suspendedSendCancelled() {
        forward(pick()); val job = forward(app); queue.drain()
        assertTrue(job.isActive)
        job.cancel(); queue.drain()
        assertFalse("pending send leaked selector", app.file.exists())
    }
    @Test fun deliveredBeforeSenderResumes() {
        val first = pick()
        forward(first); val job = forward(app); queue.drain()
        assertTrue(job.isActive)
        runBlocking {
            assertEquals(first, vm.appSelectFlow.first().app)
            val params = vm.appSelectFlow.first()
            assertTrue(params.batchQueue)
            assertEquals(app, params.app)
        }
        clear()
        assertEquals("apk", app.file.readText())
        assertEquals("apk", first.file.readText())
    }
    private fun preserved(other: SelectedApp.Local) {
        forward(other).cancel(); queue.drain()
        assertEquals("apk", other.file.readText())
        val job = forward(other); queue.drain()
        assertTrue(job.isCompleted && !job.isCancelled)
        clear()
        assertEquals("apk", other.file.readText())
    }
    @Test fun durable() = preserved(pick(temporary = false))
    @Test fun outside() = preserved(pick(dir))
    @Test fun differentPrefix() = preserved(pick(prefix = "other-"))
    @Test fun nested() = preserved(pick(ui.resolve("nested").apply { mkdir() }))
}
object RunSelection {
    @JvmStatic fun main(args: Array<String>) {
        val core = org.junit.runner.JUnitCore()
        core.addListener(object : org.junit.runner.notification.RunListener() {
            private val failed = mutableSetOf<String>()
            override fun testFailure(failure: org.junit.runner.notification.Failure) {
                failed.add(failure.description.methodName)
                println(failure.trace)
            }
            override fun testFinished(test: org.junit.runner.Description) {
                println((if (test.methodName in failed) "FAIL " else "PASS ") + test.methodName)
            }
        })
        val result = core.run(MainSelection::class.java)
        println("OK (${result.runCount} tests)".takeIf { result.wasSuccessful() } ?: "FAILED")
        if (!result.wasSuccessful()) kotlin.system.exitProcess(1)
    }
}
'''
work_root = root / "build/devupdate"
work_root.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(prefix="main-select-", dir=work_root) as directory:
    work = Path(directory)
    src, classes = work / "Selection.kt", work / "classes"
    src.write_text(fixture, encoding="utf-8")
    java, cp, deps = ns["JAVA"], ns["cp"], ns["deps"]
    tmp = "-Djava.io.tmpdir=" + str(work)
    subprocess.run([java, tmp, "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(deps),
                    "-d", classes, src], check=True, timeout=90)
    exits = []
    for flags in ([], ["-ea"]):
        print("MODE", flags or "plain", flush=True)
        exits.append(subprocess.run([java, *flags, tmp, "-Dkotlinx.coroutines.channels.defaultBuffer=1",
                                     "-cp", cp([classes] + deps), "RunSelection"],
                                    timeout=30).returncode)
    raise SystemExit(max(exits))
