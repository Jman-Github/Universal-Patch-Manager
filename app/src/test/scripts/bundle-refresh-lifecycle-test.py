"""Run production pull-refresh orchestration against delayed updates and failures."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
# Both bundle layouts must render the repository's update decision directly: Discovery can
# replace an artifact without changing its version label, including on a metadata-only refresh.
item = (ROOT / "app/src/main/java/app/universal/patch/manager/ui/component/bundle/BundleItem.kt").read_text(encoding="utf-8")
assert "is PatchBundleSource.State.Available -> manualUpdateInfo?.let" in item, "List hides a confirmed bundle update"
assert "manualUpdateInfo?.let { info ->" in item, "Card hides a confirmed bundle update"
namespace = {"__file__": str(Path(__file__).with_name("bundle-ui-issues-test.py"))}
exec(Path(namespace["__file__"]).read_text().split('(ROOT / "build").mkdir')[0], namespace)
compiler, deps, JAVA = namespace["compiler"], namespace["deps"], namespace["JAVA"]
deps = deps + [namespace["artifact"]("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2")]
cp = namespace["cp"]
source = (ROOT / "app/src/main/java/app/universal/patch/manager/domain/repository/PatchBundleRepository.kt").read_text(encoding="utf-8")
method = source[source.index("    suspend fun updateCheck("):source.index("\n    suspend fun fetchUpdatesAndNotify(")]
planning = source[source.index("    internal suspend fun planSelectedDownloads("):source.index("    private val RemotePatchBundle.downloadSelectionKey:")]
download = source[source.index("    suspend fun updateSelectedBundles("):source.index("    /** Check the actual selected artifact")]
harness = """
import kotlinx.coroutines.*
import app.universal.patch.manager.domain.repository.*
import app.universal.patch.manager.domain.bundles.legacyDiscoveryEndpoint
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
object R { object string {
    const val patches_download_fail = 1
    const val bundle_update_manual_available = 2
    const val patches_update_success = 3
    const val patches_update_unavailable = 4
} }
class Bundle(val updatesAutomatically: Boolean = true)
data class Result(val updated: Boolean = false, val error: String? = null)
typealias RemoteUpdateResult = Result
data class RemotePatchBundle(val uid: Int, val endpoint: String) {
    val downloadSelectionKey get() = endpoint
}
class BundleStore(val sources: Map<Int, RemotePatchBundle>) {
    val state get() = this
    val value get() = this
}
class State { var value = emptyMap<Int, String>() }
internal class Repository(val scope: CoroutineScope) {
    val installed = mutableMapOf<Int, RemotePatchBundle>()
    val store = BundleStore(installed)
    val checked = mutableListOf<RemotePatchBundle>()
    val registry = "https://registry.example/bundle?v=latest"
    suspend fun needsBundleDownload(bundle: RemotePatchBundle): Boolean {
        checked += bundle
        check(bundle.endpoint == registry) { "Version check requested the retired legacy manifest" }
        return true
    }
    val pendingDownloads = PendingBundleDownloads()
    suspend fun migrateLegacyDiscoveryEndpoints(allowUnsafeNetwork: Boolean,
        predicate: (RemotePatchBundle) -> Boolean) {
        check(allowUnsafeNetwork)
        for (old in installed.values.toList().filter(predicate)) {
            check(old.uid == 1) { "Migrated a source outside the request" }
            installed[old.uid] = old.copy(endpoint = registry)
            reconcileDiscoverySelection(old.uid, old.endpoint, old.downloadSelectionKey, registry, true,
                pendingDownloads::migrated) {}
        }
    }
    val queued = CompletableDeferred<Unit>()
    val committed = CompletableDeferred<Unit>()
    var forced = emptyList<RemotePatchBundle>()
    suspend fun updateNowResult(force: Boolean, showToast: Boolean, allowUnsafeNetwork: Boolean,
        selectedDownloads: SelectedBundleDownloads) {
        check(force && showToast && !allowUnsafeNetwork)
        queued.complete(Unit)
        committed.await()
        forced = installed.values.filter { selectedDownloads.matches(it.uid, it.downloadSelectionKey) }
    }
    val started = CompletableDeferred<Unit>()
    val finishDownload = CompletableDeferred<Unit>()
    var automatic = Result()
    var manualError: String? = null
    val manualUpdateInfoFlow = State()
    val messages = mutableListOf<Pair<Int, String?>>()
    var networkBlock: BundleUpdateNetworkBlock? = null
    var checkedAutomaticMetadata = false
    fun downloadNetworkBlock() = networkBlock
    suspend fun awaitReady() {}
    suspend fun updateNowResult(predicate: (Bundle) -> Boolean, refreshMetadata: Boolean): Result {
        check(refreshMetadata && predicate(Bundle()) && !predicate(Bundle(false)))
        started.complete(Unit)
        finishDownload.await()
        return automatic
    }
    suspend fun checkManualUpdates(refreshMetadata: Boolean, userInitiated: Boolean, includeAutomatic: Boolean): String? {
        check(refreshMetadata)
        check(!includeAutomatic || userInitiated)
        checkedAutomaticMetadata = includeAutomatic
        return manualError
    }
    fun toast(id: Int, error: String? = null) { messages += id to error }
    // PRODUCTION
}
fun main() = runBlocking {
    suspend fun verify(result: Result, manual: String?, available: Boolean, expected: Int) {
        val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repo = Repository(background)
            repo.automatic = result
            repo.manualError = manual
            if (available) repo.manualUpdateInfoFlow.value = mapOf(1 to "v2")
            val refresh = launch { repo.updateCheck(showToast = true) }
            repo.started.await()
            yield()
            check(!refresh.isCompleted && repo.messages.isEmpty())
            repo.finishDownload.complete(Unit)
            refresh.join()
            check(repo.messages.single().first == expected) { repo.messages.toString() }
        } finally { background.cancel() }
    }
    verify(Result(error = "download failed"), null, false, R.string.patches_download_fail)
    verify(Result(), "metadata failed", true, R.string.patches_download_fail)
    verify(Result(), null, true, R.string.bundle_update_manual_available)
    verify(Result(true), null, false, R.string.patches_update_success)
    verify(Result(), null, false, R.string.patches_update_unavailable)
    val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val repo = Repository(background)
        repo.networkBlock = BundleUpdateNetworkBlock.METERED
        val selected = RemotePatchBundle(1, "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/example/patches/latest")
        repo.installed[1] = selected
        repo.installed[2] = selected.copy(uid = 2)
        val forced = launch { repo.updateSelectedBundles(listOf(selected), force = true, allowMeteredOnce = false) }
        repo.queued.await()
        val plan = repo.planSelectedDownloads(listOf(selected), force = false)
        repo.committed.complete(Unit)
        forced.join()
        val migrated = selected.copy(endpoint = repo.registry)
        check(repo.forced == listOf(migrated)) { "Forced request lost its selection while queued" }
        check(plan == ManualBundleDownload.Confirm(listOf(migrated)))
        check(repo.checked == listOf(migrated) && repo.installed[2]?.endpoint == selected.endpoint)
        repo.updateCheck(userInitiated = true)
        check(repo.checkedAutomaticMetadata && !repo.started.isCompleted) { "Restricted manual refresh started a download" }
        repo.networkBlock = null
        val refresh = launch { repo.updateCheck(true) }
        repo.started.await()
        refresh.cancelAndJoin()
        repo.finishDownload.complete(Unit)
        withTimeout(3000) {
            while (repo.messages.isEmpty()) delay(10)
        }
        check(repo.messages.single().first == R.string.patches_update_unavailable)
    } finally { background.cancel() }
    println("PASS: metered legacy metadata preflight, refresh feedback, and continuation after screen exit")
}
""".replace("    // PRODUCTION", method + planning + download)
with tempfile.TemporaryDirectory(prefix="bundle-refresh-", dir=ROOT / "build") as directory:
    work = Path(directory)
    fixture = work / "Main.kt"
    fixture.write_text(harness, encoding="utf-8")
    classes = work / "classes"
    subprocess.run(list(map(str, [JAVA, "-cp", cp(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(deps),
        "-d", classes, fixture, *[ROOT / ("app/src/main/java/app/universal/patch/manager/" + path) for path in (
            "domain/repository/BundleUpdateNetworkPolicy.kt", "domain/bundles/LegacyDiscoveryMigration.kt",
            "network/api/ExternalBundlesEndpoints.kt")]])), check=True, timeout=90)
    subprocess.run(list(map(str, [JAVA, "-cp", cp([classes] + deps), "MainKt"])), check=True, timeout=20)
