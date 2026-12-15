"""Exercise the repository callbacks and pending manual notification against a later refresh."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
namespace = {"__file__": str(Path(__file__).with_name("bundle-ui-issues-test.py"))}
exec(Path(namespace["__file__"]).read_text().split('(ROOT / "build").mkdir')[0], namespace)
compiler, deps, JAVA, cp = (namespace[key] for key in ("compiler", "deps", "JAVA", "cp"))
base = ROOT / "app/src/main/java/app/universal/patch/manager"
repo = (base / "domain/repository/PatchBundleRepository.kt").read_text(encoding="utf-8")
worker = (base / "patcher/worker/BundleUpdateNotificationWorker.kt").read_text(encoding="utf-8")


def section(source, start, end):
    begin = source.index(start)
    return source[begin:source.index(end, begin)]


repository = "\n".join([
    section(repo, "    private fun RemotePatchBundle.isManualUpdateEligible(", "    private suspend fun cancelUpdateJob("),
    section(repo, "    suspend fun <T> withManualUpdateSnapshot(", "    suspend fun redownloadRemoteBundles("),
    section(repo, "    suspend fun fetchUpdatesAndNotify(", "    /**\n     * Retarget only recognized legacy"),
    section(repo, "    private suspend fun checkManualUpdates(", "    suspend fun reorderBundles("),
    section(repo, "    class ManualBundleUpdateInfo(", "    private companion object {"),
])
# Keep both callback paths, the last locked snapshot, ordering and the actual arguments to notify.
manual = section(worker, "            val manualUpdates =", "                when {\n                    updatedAny ->")
helpers = "\n".join([
    section(worker, "    private data class BundleUpdateNotificationEntry(", "    private fun buildNotification("),
    section(worker, "    private fun Collection<BundleUpdateNotificationEntry>.orderBySource(", "    private fun buildDismissPendingIntent("),
    worker[worker.index("    private fun List<BundleUpdateNotificationEntry>.dismissalMarkers("):worker.rindex("\n}")],
])
fixture = '''
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.*

class Context
object Log { fun d(tag: String, text: String) {}; fun e(tag: String, text: String, error: Exception) { throw error } }
object PatchBundleSource { sealed interface State { data object Available : State } }
class ReVancedAsset(val version: String, val gitLabNotesGeneration: String?) { val pageUrl: String? = null }
class Credentials { val generation = MutableStateFlow<String?>("original") }
open class RemotePatchBundle(val uid: Int, val credentials: Credentials, val lastNotifiedVersion: String? = null) {
    val searchUpdate = true; val enabled = true; val updatesAutomatically = false
    val state: PatchBundleSource.State = PatchBundleSource.State.Available
    val name = "bundle$uid"; val displayTitle = name; val endpoint = name
    var beforeFetch: suspend () -> Unit = {}
    var afterFetch: () -> Unit = {}
    var readFailure: Exception? = null
    var notesGeneration: String? = null
    fun releaseCredentialGeneration(): String? {
        readFailure?.let { throw it }
        return if (uid == 1) credentials.generation.value else null
    }
    fun isUpdateAvailable(info: ReVancedAsset, forNotification: Boolean) = true
    suspend fun fetchAvailableUpdateInfo(refresh: Boolean = false): ReVancedAsset {
        beforeFetch()
        val isPrivate = releaseCredentialGeneration() == "original" && notesGeneration != ""
        return ReVancedAsset(if (isPrivate) "v2+private" else "v2+public", notesGeneration).also { afterFetch() }
    }
}
class JsonPatchBundle(c: Credentials, last: String?) : RemotePatchBundle(1, c, last) { val releaseSelectionKey = "stable" }
class ExternalGraphqlPatchBundle(c: Credentials) : RemotePatchBundle(3, c) {
    fun artifactDiffers(info: ReVancedAsset, hash: String) = false
    fun artifactNotificationIdentity(info: ReVancedAsset): String? = null
}
class State(val sources: Map<Int, RemotePatchBundle>)
class Store(val state: MutableStateFlow<State>)
enum class BundleUpdateNetworkBlock { METERED, OFFLINE }
fun bundleVersionCheckBlock(block: BundleUpdateNetworkBlock?, userInitiated: Boolean) = block
object R { object string { val bundle_update_metered = 1; val bundle_update_offline = 2; val patch_bundle_discovery_error = 3 } }
object app { fun getString(id: Int) = "failure" }
fun Exception.simpleMessage(): String? = message
class Repository(last: String?) {
    val gitLabCredentials = Credentials()
    val first = JsonPatchBundle(gitLabCredentials, last)
    val second = RemotePatchBundle(2, gitLabCredentials)
    val sources = flowOf(listOf(first, second))
    val store = Store(MutableStateFlow(State(mapOf(1 to first, 2 to second))))
    val manualUpdateInfoFlow = MutableStateFlow(emptyMap<Int, ManualBundleUpdateInfo>())
    val tag = "fixture"
    private val lock = Mutex()
    suspend fun <T> withRemoteUpdatesIdleLock(block: suspend () -> T) = lock.withLock { block() }
    fun downloadNetworkBlock(): BundleUpdateNetworkBlock? = null
    fun migrateLegacyDiscoveryEndpoints(allowUnsafeNetwork: Boolean = false, predicate: (RemotePatchBundle) -> Boolean = { true }) {}
    suspend fun refreshFirst() = checkManualUpdates(1, userInitiated = true, refreshMetadata = true)
    fun installedBundleSha256(uid: Int) = ""
    fun updateLastNotifiedVersion(uid: Int, version: String, expectedSource: RemotePatchBundle, expectedInstalledSha256: String?) {}
    // REPOSITORY
}
object BundleUpdateNotificationDismissReceiver {
    fun dismissedMarkers(context: Context) = emptySet<String>()
    fun clearDismissedMarkers(context: Context, markers: Set<String>) {}
}
data class Posted(val rows: Map<Int, String?>, val text: String, val markers: List<String>)
class Worker(val patchBundleRepository: Repository) {
    val applicationContext = Context(); val canNotify = true
    val BUNDLE_MANUAL_UPDATE_NOTIFICATION_ID = 1
    val bundleNotificationChannel = this; val id = "channel"
    val notificationManager = this; var posted: Posted? = null
    fun notify(id: Int, value: Posted) { posted = value }
    fun cancel(id: Int) { posted = null }
    fun bundleNotificationTitle(count: Int) = "title"
    fun bundleNotificationAvailable(count: Int) = "header"
    fun buildPendingIntent(id: Int, uid: Int?, markers: Array<String>) {}
    private fun buildNotification(channelId: String, title: String, description: String, pendingIntent: Unit,
        ongoing: Boolean, progress: Nothing?, sections: List<BundleNotificationSection>, dismissalMarkers: Array<String>,
        manualBundleRows: Map<Int, String?>) = Posted(manualBundleRows, description, dismissalMarkers.toList())
    // HELPERS
    suspend fun run() {
        val updatedBundles = linkedMapOf<Int, BundleUpdateNotificationEntry>()
        // MANUAL
        }
    }
}
fun main() = runBlocking {
    val failed = mutableListOf<String>()
    for (background in listOf(false, true)) {
        val repo = Repository(null)
        val worker = Worker(repo)
        repo.first.afterFetch = { repo.first.readFailure = java.io.IOException("store unavailable") }
        val result = runCatching {
            if (background) worker.run() else check(repo.refreshFirst() != null)
        }
        if (result.isFailure || 1 in repo.manualUpdateInfoFlow.value ||
            (background && worker.posted?.rows != mapOf(2 to null))) {
            failed += if (background) "worker" else "manual"
        }
        val stop = CancellationException("stop")
        repo.first.readFailure = null
        repo.first.afterFetch = { repo.first.readFailure = stop }
        check(runCatching { if (background) worker.run() else repo.refreshFirst() }.exceptionOrNull() is CancellationException)
    }
    check(failed.isEmpty()) { "Failed after credential recheck: $failed" }
    val stale = mutableListOf<String>()
    for (last in listOf(null, "V2")) {
        for (active in listOf("original", null, "replacement")) {
            val repo = Repository(last)
            // A separate check publishes the same normalized release while the worker waits on UID 2.
            repo.second.beforeFetch = {
                repo.gitLabCredentials.generation.value = active
                check(repo.refreshFirst() == null)
                val live = repo.manualUpdateInfoFlow.value.getValue(1)
                check(live.notificationIdentity == "2" && live.credentialGeneration == active)
            }
            val worker = Worker(repo)
            worker.run()
            val alert = checkNotNull(worker.posted)
            check(alert.rows.containsKey(2) && alert.rows[2] == null && "bundle2 v2+public" in alert.text)
            val kept = active == "original"
            if (!kept && "private" in alert.text) {
                stale += "alreadyNotified=${last != null}, removed=${active == null}"
                continue
            }
            check(("private" in alert.text) == kept)
            check(alert.rows == if (kept) mapOf(1 to "original", 2 to null) else mapOf(2 to null))
            check(alert.markers == if (kept) listOf("1:2", "2:2") else listOf("2:2"))
        }
    }
    check(stale.isEmpty()) { "Stale release in pending notification: $stale" }
    println("PASS: pending manual updates retain their credential on both notification paths")

    // The fetch starts with a configured account. Only an explicitly anonymous response is public.
    val wrongOwner = mutableListOf<String>()
    for (origin in listOf(null, "original", "")) {
        for (active in listOf(null, "replacement")) {
            for (path in listOf("foreground", "new", "alreadyNotified")) {
                val repo = Repository(if (path == "alreadyNotified") "V2" else null)
                repo.first.notesGeneration = origin
                val worker = Worker(repo)
                if (path == "foreground") check(repo.refreshFirst() == null) else worker.run()
                val expected = if (origin == "") null else "original"
                val badge = repo.manualUpdateInfoFlow.value.getValue(1)
                if (badge.credentialGeneration != expected) wrongOwner += "$path badge"
                if (path != "foreground") {
                    val posted = checkNotNull(worker.posted)
                    if (posted.rows != mapOf(1 to expected, 2 to null)) wrongOwner += "$path rows"
                    if (origin == "") check("bundle1 v2+public" in posted.text)
                }
                repo.gitLabCredentials.generation.value = active
                val visible = repo.withManualUpdateSnapshot { 1 in it }
                if (visible != (origin == "")) wrongOwner += "$path visibility"
            }
        }
    }
    for (background in listOf(false, true)) {
        val repo = Repository(null)
        repo.first.notesGeneration = ""
        repo.first.afterFetch = { repo.gitLabCredentials.generation.value = "replacement" }
        val worker = Worker(repo)
        if (background) worker.run() else check(repo.refreshFirst() == null)
        check(1 !in repo.manualUpdateInfoFlow.value)
        if (background) check(worker.posted?.rows == mapOf(2 to null))
    }
    check(wrongOwner.isEmpty()) { "Wrong update ownership: ${wrongOwner.distinct()}" }
    println("PASS: anonymous retry badges and both alert paths survive rotation; stale fetches still expire")
}
'''.replace("// REPOSITORY", repository).replace("// HELPERS", helpers).replace("// MANUAL", manual)

(ROOT / "build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="bundle-notification-", dir=ROOT / "build") as directory:
    main = Path(directory) / "Main.kt"
    main.write_text(fixture, encoding="utf-8")
    classes = Path(directory) / "classes"
    subprocess.run([JAVA, "-cp", cp(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
                    "-no-reflect", "-jvm-target", "17", "-classpath", cp(deps), "-d", classes, main], check=True, timeout=120)
    subprocess.run([JAVA, "-cp", cp([classes] + deps), "MainKt"], check=True, timeout=30)
