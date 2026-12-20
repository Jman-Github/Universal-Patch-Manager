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
worker = (ROOT / "app/src/main/java/app/universal/patch/manager/patcher/worker/BundleUpdateNotificationWorker.kt").read_text(encoding="utf-8")
worker_update = worker.split("patchBundleRepository.updateNow(", 1)[1].split("onPerBundleProgress =", 1)[0]
assert "refreshMetadata = true" in worker_update, "Background bundle checks must request fresh metadata"
redownload = source.split("suspend fun redownloadRemoteBundles()", 1)[1].split("/**", 1)[0]
assert "refreshMetadata = true" in redownload, "Redownload must request fresh metadata"
method = source[source.index("    suspend fun updateCheck("):source.index("\n    suspend fun fetchUpdatesAndNotify(")]
planning = source[source.index("    internal suspend fun planSelectedDownloads("):source.index("    private val RemotePatchBundle.downloadSelectionKey:")]
download = source[source.index("    suspend fun updateSelectedBundles("):source.index("    /** Check the actual selected artifact")]
# Exercise the repository's actual decision to look up a replacement for a registry source.
lookup = source[source.index("                if (legacy == null && (registrySource == null ||"):]
lookup = lookup[:lookup.index("                val canLookup =")]
preflight = source.split("withTimeout(REMOTE_BUNDLE_UPDATE_TIMEOUT_MS) {", 1)[1].split("                            if (force) {", 1)[0]
# Block an automatic refresh in the update slot before the import publishes its source.
initial = source.split("    suspend fun createRemoteFromDiscovery(", 1)[1].split("    private fun externalBundleEndpoint(", 1)[0]
initial = initial.split("        val metadata = bundle.toExternalBundleMetadata(", 1)[1].split("\n        )", 1)[1]
initial = initial.rstrip().removesuffix("}")
reload_seed = source.split("            var effectiveEntity = entity", 1)[1].split("            val bundleVersion =", 1)[0]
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
        selectedDownloads: SelectedBundleDownloads, refreshMetadata: Boolean = false) {
        check(force && showToast && !allowUnsafeNetwork)
        check(refreshMetadata) { "Manual Update reused cached metadata" }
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
data class Metadata(val apiHost: String, val bundleId: Int, val iconUrl: String?, val ownerAvatarUrl: String?)
class ExternalGraphqlPatchBundle(val patchesJarFile: java.io.File)
data class ReloadRow(val versionHash: String?) { fun load() = this }
fun reloadVersion(file: java.io.File, stored: String?): String? {
    val entity = ReloadRow(stored)
    var effectiveEntity = entity
    val remote = ExternalGraphqlPatchBundle(file)
    val isExternal = true
    val uid = 1
    val sources = mutableMapOf(uid to entity)
    val ExternalBundleMetadataStore = object { fun read(id: Int) = object { val version = "historical" } }
    fun directoryOf(id: Int) = id
    var persisted = entity
    fun updateDb(id: Int, update: (ReloadRow) -> ReloadRow) { persisted = update(persisted) }
    // RELOAD_SEED
    check(sources[uid] == persisted && effectiveEntity == persisted)
    return persisted.versionHash
}
fun needsHydration(file: java.io.File, metadata: Metadata?, legacy: String? = null): Boolean {
    val registrySource: String? = "fixture"
    for (bundle in listOf<Any>(ExternalGraphqlPatchBundle(file))) {
        // LOOKUP
        return true
    }
    return false
}
class JsonPatchBundle(val useSpecificVersion: Boolean, val selectedVersion: String?) {
    var reads = 0
    fun fetchLatestReleaseInfo(refresh: Boolean) {
        check(refresh && (!useSpecificVersion || selectedVersion != null)) { "Refreshed a pin with no selection" }
        reads++
    }
}
suspend fun preflight(bundle: Any, refreshMetadata: Boolean, force: Boolean = false) {
    withTimeout(3000) {
        // PREFLIGHT
        Unit
    }
}
fun Any.fetchLatestReleaseInfo(refresh: Boolean) = (this as JsonPatchBundle).fetchLatestReleaseInfo(refresh)
class InitialImport {
    val slot = CompletableDeferred<Unit>()
    var reserved = false
    var created = false
    var installedVersion = ""
    val bundle = this; val bundleId = 17; val uid = bundleId
    val validatedUrl = "selection"; val autoUpdate = true; val searchUpdate = true
    val source = validatedUrl
    data class Selection(val version: String, val pendingDiscoveryEndpoint: String? = null)
    val metadata = Selection("historical"); val preferLatestAcrossChannels = false
    val onProgress: ((Long, Long?) -> Unit)? = null
    object SourceInfo { fun from(url: String) = url }
    var failMetadata = false
    val dao = this; val bundlesDir = this
    fun generateUid() = uid
    fun getProps(id: Int): Int? = if (created) uid else null
    fun resolve(name: String) = this
    fun exists() = created
    fun createEntity(name: String, url: String, autoUpdate: Boolean, searchUpdate: Boolean, uid: Int): InitialImport {
        check(uid == this.uid && url == validatedUrl)
        created = true
        return this
    }
    fun load() = RemotePatchBundle(uid, validatedUrl)
    fun directoryOf(id: Int) = id
    val ExternalBundleMetadataStore = this
    fun write(id: Int, metadata: Selection) {
        check(!created && id == uid)
        if (failMetadata) throw java.io.IOException("sidecar failed")
        check(metadata.pendingDiscoveryEndpoint == "selection" && metadata.version == "historical")
    }
    data class Rows(val row: RemotePatchBundle? = null) { fun put(id: Int, src: RemotePatchBundle) = Rows(src) }
    data class Store(val sources: Rows = Rows())
    var state = Store()
    fun dispatchAction(name: String, change: (Store) -> Store) { state = change(state) }
    val sources get() = listOf(listOfNotNull(state.sources.row))
    val downloadProgressNotifier = this
    fun discoveryImportLabel(bundle: InitialImport, latest: Boolean) = "selected"
    fun begin(label: String) = this
    fun update(bytes: Long, total: Long?) {}; fun complete() {}; fun cancel() {}; fun fail(): Nothing = error("failed")
    suspend fun <T> withRemoteUpdateReservation(block: suspend () -> T): T {
        slot.await(); reserved = true
        try { return block() } finally { reserved = false }
    }
    suspend fun updateNow(showProgress: Boolean, onPerBundleProgress: (RemotePatchBundle, Long, Long?) -> Unit,
        predicate: (RemotePatchBundle) -> Boolean): Boolean {
        check(!reserved); slot.await()
        if (installedVersion.isEmpty()) installedVersion = metadata.version
        return true
    }
    fun performRemoteUpdate(force: Boolean, showToast: Boolean, allowUnsafeNetwork: Boolean, showProgress: Boolean,
        onPerBundleProgress: (RemotePatchBundle, Long, Long?) -> Unit, onBundleUpdated: Any?,
        predicate: (RemotePatchBundle) -> Boolean, refreshMetadata: Boolean = false): Result {
        check(reserved && !refreshMetadata && !force && !allowUnsafeNetwork && predicate(load()))
        installedVersion = metadata.version
        return Result(updated = true)
    }
    suspend fun add() {
        // INITIAL
    }
}
fun main() = runBlocking {
    val incoming = InitialImport()
    val adding = async(start = CoroutineStart.UNDISPATCHED) { incoming.add() }
    val exposed = incoming.created
    if (incoming.state.sources.row != null) incoming.installedVersion = "latest"
    incoming.slot.complete(Unit); adding.await()
    check(!exposed && incoming.installedVersion == "historical") { "Automatic refresh captured the pending selection" }
    val failed = InitialImport().apply { failMetadata = true; slot.complete(Unit) }
    check(runCatching { failed.add() }.exceptionOrNull() is java.io.IOException)
    check(!failed.created && failed.state.sources.row == null) { "Published source before saving the selection" }
    val pinned = JsonPatchBundle(true, "v1")
    preflight(pinned, true); preflight(pinned, false)
    check(pinned.reads == 1)
    val normal = JsonPatchBundle(false, null)
    preflight(normal, true)
    check(normal.reads == 1)
    preflight(JsonPatchBundle(true, null), true)
    val file = java.io.File("selected.rvp")
    val selected = Metadata(ExternalBundlesEndpoints.REGISTRY_HOST, 1, null, null)
    check(!file.exists())
    check(reloadVersion(java.io.File("Main.kt"), null) == "historical")
    check(reloadVersion(file, "installed") == "installed")
    check(reloadVersion(file, null) == null) { "Reload marked a never-installed selection installed" }
    check(!needsHydration(file, selected)) { "Icon lookup can overwrite the initial historical selection" }
    check(needsHydration(file, selected.copy(bundleId = 0)))
    check(needsHydration(file, selected, "old-api"))
    check(needsHydration(java.io.File("Main.kt"), selected))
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
""".replace("    // PRODUCTION", method + planning + download).replace("// LOOKUP", lookup).replace("// PREFLIGHT", preflight)
harness = harness.replace("// INITIAL", initial).replace("// RELOAD_SEED", reload_seed)
(ROOT / "build").mkdir(exist_ok=True)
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
    subprocess.run(list(map(str, [JAVA, "-cp", cp([classes] + deps), "MainKt"])), cwd=work, check=True, timeout=20)
