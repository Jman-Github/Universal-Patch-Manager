"""Exercise the production selection orchestration with delayed, failed and successful downloads."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
namespace = {"__file__": str(Path(__file__).with_name("bundle-ui-issues-test.py"))}
exec(Path(namespace["__file__"]).read_text().split('(ROOT / "build").mkdir')[0], namespace)
compiler, deps, JAVA, cp = (namespace[key] for key in ("compiler", "deps", "JAVA", "cp"))
deps = deps + [namespace["artifact"]("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2")]
source = (ROOT / "app/src/main/java/app/universal/patch/manager/domain/repository/PatchBundleRepository.kt").read_text(encoding="utf-8")
method = source[source.index("    suspend fun JsonPatchBundle.updateRepositorySelection("):source.index("    suspend fun JsonPatchBundle.setRepositoryReleaseChannel(")]
toggles = source[source.index("    suspend fun RemotePatchBundle.setAutoUpdate("):source.index("    /** Download a candidate first;")]
eligibility = source[source.index("    private fun RemotePatchBundle.isManualUpdateEligible("):source.index("    private suspend fun cancelUpdateJob(")]
snapshot = source[source.index("    suspend fun <T> withManualUpdateSnapshot("):source.index("    suspend fun redownloadRemoteBundles(")]
badge = source[source.index("    class ManualBundleUpdateInfo("):source.index("    private fun normalizeVersionForCompare(")]
harness = """
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
data class RepositoryBundleSettings(val latest: Boolean = false, val useSpecificVersion: Boolean = false, val selectedVersion: String? = null)
typealias RemotePatchBundle = JsonPatchBundle
class Credentials { val generation = MutableStateFlow<String?>(null) }
// BADGE
object PatchBundleSource { sealed interface State { data object Available : State } }
data class JsonPatchBundle(val uid: Int = 1, val repositorySettings: RepositoryBundleSettings = RepositoryBundleSettings(), val denyAccess: Boolean = false, val autoUpdate: Boolean = true, val searchUpdate: Boolean = true) {
    val enabled = true
    val name = "fixture"
    val state: PatchBundleSource.State = PatchBundleSource.State.Available
    val updatesAutomatically get() = autoUpdate && !repositorySettings.useSpecificVersion
    val releaseSelectionKey get() = repositorySettings.toString()
    fun withRepositorySettings(settings: RepositoryBundleSettings) = copy(repositorySettings = settings)
    suspend fun fetchAvailableVersions(): List<String> {
        Lookup.duringFetch?.invoke()
        if (denyAccess) error("rate limited")
        return emptyList() // An unavailable latest channel must not prevent an empty pin.
    }
}
object Lookup { var duringFetch: (() -> Unit)? = null }
data class State(val sources: Map<Int, JsonPatchBundle>)
class Box<T>(var value: T) { fun update(transform: (T) -> T) { value = transform(value) } }
fun <K,V> Map<K,V>.put(key: K, value: V) = this + (key to value)
fun Throwable.simpleMessage() = message
enum class BundleUpdateNetworkBlock { OFFLINE, METERED }
object R { object string { const val patches_download_fail = 1; const val bundle_update_offline = 2 } }
object RepositoryBundleSettingsStore {
    var writes = 0
    fun write(dir: Int, settings: RepositoryBundleSettings) { writes++ }
}
class Repository {
    val gitLabCredentials = Credentials()
    val manualUpdateInfoFlow = Box(mapOf(1 to ManualBundleUpdateInfo("v2", null, "v2")))
    fun updateDb(uid: Int, change: (JsonPatchBundle) -> JsonPatchBundle) {}
    fun checkManualUpdates(uid: Int, userInitiated: Boolean) {}
    val store = objectStore
    val lock = Mutex()
    suspend fun <T> withRemoteUpdatesIdleLock(block: suspend () -> T) = lock.withLock { block() }
    val started = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    var success = false
    var candidate: JsonPatchBundle? = null
    var usedMeteredConsent = false
    var errors = 0
    fun directoryOf(uid: Int) = uid
    var networkBlock: BundleUpdateNetworkBlock? = null
    fun downloadNetworkBlock() = networkBlock
    fun toast(id: Int, error: String? = null) { errors++ }
    suspend fun notifyQueuedBundleSetting() {}
    suspend fun <T> withRemoteUpdateReservation(onQueued: suspend () -> Unit, block: suspend () -> T): T = lock.withLock { block() }
    suspend fun dispatchAction(name: String, action: (State) -> State) { store.state.value = action(store.state.value) }
    suspend fun performRemoteUpdate(force: Boolean, showToast: Boolean, allowUnsafeNetwork: Boolean,
        showProgress: Boolean, onPerBundleProgress: Any?, onBundleUpdated: Any?,
        predicate: (JsonPatchBundle) -> Boolean, refreshMetadata: Boolean,
        selectionOverrides: Map<Int, JsonPatchBundle>) {
        check(force && showProgress && showToast && refreshMetadata)
        usedMeteredConsent = allowUnsafeNetwork
        candidate = selectionOverrides.getValue(1)
        check(predicate(candidate!!))
        started.complete(Unit)
        finish.await()
        if (success) {
            RepositoryBundleSettingsStore.write(1, candidate!!.repositorySettings)
            store.state.value = State(mapOf(1 to candidate!!))
        }
    }
    // PRODUCTION
}
object objectStore { val state = Box(State(mapOf(1 to JsonPatchBundle()))) }
fun main() = runBlocking {
    // A known update is still pending when switching between manual and automatic tracking.
    val badgeRepo = Repository()
    with(badgeRepo) {
        val initial = JsonPatchBundle(autoUpdate = false)
        objectStore.state.value = State(mapOf(1 to initial))
        fun current() = objectStore.state.value.sources.getValue(1)
        check(withManualUpdateSnapshot { it[1]?.latestVersion } == "v2")
        val public = manualUpdateInfoFlow.value.getValue(1)
        val privateBadge = ManualBundleUpdateInfo("v3", null, "v3", credentialGeneration = "first")
        gitLabCredentials.generation.value = "first"
        manualUpdateInfoFlow.value = mapOf(1 to privateBadge)
        check(withManualUpdateSnapshot { it[1] } === privateBadge)
        lock.lock()
        val queued = async(start = CoroutineStart.UNDISPATCHED) { withManualUpdateSnapshot { it } }
        check(!queued.isCompleted)
        gitLabCredentials.generation.value = "second"
        lock.unlock()
        check(queued.await().isEmpty()) { "Queued notification used the previous account's update" }
        gitLabCredentials.generation.value = null
        check(withManualUpdateSnapshot { it }.isEmpty())
        manualUpdateInfoFlow.value = mapOf(1 to public)
        // Another bundle still holds the update lock when the worker queues its final snapshot.
        lock.lock()
        val notification = async(start = CoroutineStart.UNDISPATCHED) { withManualUpdateSnapshot { it } }
        check(!notification.isCompleted)
        initial.setAutoUpdate(true, userInitiated = true)
        check(manualUpdateInfoFlow.value[1] === public) { "Enabling auto updates hid the pending download" }
        current().setSearchUpdate(false, userInitiated = true)
        check(manualUpdateInfoFlow.value[1] === public) { "Changing background checks hid the pending automatic download" }
        lock.unlock()
        check(notification.await().isEmpty()) { "An automatic bundle triggered a stale manual update alert" }
        check(manualUpdateInfoFlow.value[1] === public)
        current().setAutoUpdate(false, userInitiated = true)
        check(manualUpdateInfoFlow.value.isEmpty()) { "Disabled tracking retained an ineligible update" }
    }
    for (old in listOf(false, true)) for (succeed in listOf(false, true)) {
        val initial = JsonPatchBundle(repositorySettings = RepositoryBundleSettings(latest = old))
        objectStore.state.value = State(mapOf(1 to initial))
        RepositoryBundleSettingsStore.writes = 0
        val repo = Repository()
        repo.success = succeed
        val change = async { with(repo) { initial.updateRepositorySelection { it.repositorySettings.copy(latest = !old) } } }
        repo.started.await()
        check(repo.store.state.value.sources[1] == initial) { "Published a toggle before download completed" }
        check(RepositoryBundleSettingsStore.writes == 0)
        check(repo.candidate!!.repositorySettings.latest == !old)
        repo.finish.complete(Unit)
        check(change.await() == succeed && !repo.usedMeteredConsent)
        check(repo.store.state.value.sources[1]!!.repositorySettings.latest == if (succeed) !old else old)
        check(RepositoryBundleSettingsStore.writes == if (succeed) 1 else 0)
    }
    val offline = Repository().apply { networkBlock = BundleUpdateNetworkBlock.OFFLINE }
    val offlineBundle = JsonPatchBundle()
    objectStore.state.value = State(mapOf(1 to offlineBundle))
    var lookups = 0
    Lookup.duringFetch = { lookups++ }
    check(!with(offline) { offlineBundle.updateRepositorySelection { it.repositorySettings.copy(useSpecificVersion = true) } })
    check(lookups == 0 && offline.errors == 1 && offline.candidate == null)
    Lookup.duringFetch = null
    for (limited in listOf(false, true)) for (search in listOf(false, true)) {
        val initial = JsonPatchBundle(denyAccess = limited, searchUpdate = search)
        objectStore.state.value = State(mapOf(1 to initial))
        val repo = Repository().apply { networkBlock = BundleUpdateNetworkBlock.METERED }
        val accepted = with(repo) { initial.updateRepositorySelection { it.repositorySettings.copy(useSpecificVersion = true) } }
        check(accepted == !limited)
        check(repo.store.state.value.sources[1]!!.repositorySettings.useSpecificVersion == !limited)
        check(repo.candidate == null) { "Empty pin should not download a bundle" }
        check((repo.manualUpdateInfoFlow.value[1]?.latestVersion == "v2") == (limited || search)) {
            "Only a committed pin without manual tracking should clear the pending update"
        }
    }
    val initial = JsonPatchBundle()
    objectStore.state.value = State(mapOf(1 to initial))
    Lookup.duringFetch = {
        objectStore.state.value = State(mapOf(1 to initial.copy(autoUpdate = false)))
    }
    val repo = Repository()
    check(with(repo) { initial.updateRepositorySelection { it.repositorySettings.copy(useSpecificVersion = true) } })
    check(!repo.store.state.value.sources[1]!!.autoUpdate) { "Pinning overwrote a concurrent auto-update change" }
    Lookup.duringFetch = null
    // Consent for a previous release selection must not download a changed target.
    objectStore.state.value = State(mapOf(1 to initial.copy(repositorySettings = RepositoryBundleSettings(latest = true))))
    check(!with(repo) { initial.updateRepositorySelection(allowMeteredOnce = true) { it.repositorySettings.copy(latest = false) } })
    check(repo.candidate == null)
    val current = objectStore.state.value.sources.getValue(1)
    val consented = Repository().apply { success = true; finish.complete(Unit) }
    check(with(consented) { current.updateRepositorySelection(allowMeteredOnce = true) { it.repositorySettings.copy(latest = false) } })
    check(consented.usedMeteredConsent)
    println("PASS: manual notification eligibility, update badge preference transitions, pending/successful/failed toggles, empty pin, and rate-limited pin")
}
""".replace("// BADGE", badge).replace("    // PRODUCTION", method + toggles + eligibility + snapshot)
with tempfile.TemporaryDirectory(prefix="bundle-selection-", dir=ROOT / "build") as directory:
    work = Path(directory)
    main = work / "Main.kt"
    main.write_text(harness, encoding="utf-8")
    classes = work / "classes"
    subprocess.run(list(map(str, [JAVA, "-cp", cp(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(deps),
        "-d", classes, main])), check=True, timeout=90)
    subprocess.run(list(map(str, [JAVA, "-cp", cp([classes] + deps), "MainKt"])), check=True, timeout=30)
