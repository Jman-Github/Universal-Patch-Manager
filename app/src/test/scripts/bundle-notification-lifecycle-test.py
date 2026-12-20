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


service = (base / "network/service/HttpService.kt").read_text(encoding="utf-8")
policy = (base / "domain/repository/BundleUpdateNetworkPolicy.kt").read_text(encoding="utf-8")
request_policy = section(service, "internal class CatalogRequestPolicy(", "internal class BundleRequestGuard(")
version_policy = section(policy, "internal fun bundleVersionCheckBlock(", "/** A manual Update")
remote = (base / "domain/bundles/RemotePatchBundle.kt").read_text(encoding="utf-8")
download_types = section(remote, "data class PatchBundleDownloadResult(", "sealed class RemotePatchBundle(")
download_methods = section(remote, "    open suspend fun downloadLatest(", "    // Notification discovery")
badge_cleanup = section(policy, "/** A pin's badge", "/** Only the original selection")
# Keep the timeout, metadata preflight, download decision, exception mapping and cleanup together.
download_attempt = section(repo, "                    var bundleFailed = false", "                    when {\n                        result != null -> progressNotification")
repository = "\n".join([
    section(repo, "    private fun RemotePatchBundle.isManualUpdateEligible(", "    private suspend fun cancelUpdateJob("),
    section(repo, "    suspend fun <T> withManualUpdateSnapshot(", "    suspend fun redownloadRemoteBundles("),
    section(repo, "    suspend fun fetchUpdatesAndNotify(", "    /**\n     * Retarget only recognized legacy"),
    section(repo, "    private val RemotePatchBundle.downloadSelectionKey:", "    suspend fun updateSelectedBundles("),
    section(repo, "    private suspend fun needsBundleDownload(", "    suspend fun reorderBundles("),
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
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

// REQUEST POLICY

class Context
// DOWNLOAD TYPES
// BADGE CLEANUP
class Progress { fun cancel() {} }
private const val REMOTE_BUNDLE_UPDATE_TIMEOUT_MS = 3000L
object Log {
    fun w(tag: String, text: String, error: Throwable) { throw error }
    fun d(tag: String, text: String) {}
    fun e(tag: String, text: String, error: Exception) {
        if (error !is java.io.IOException && error !is NoSuchElementException && error !is TimeoutCancellationException) throw error
    }
}
object PatchBundleSource { sealed interface State { data object Available : State } }
class ReVancedAsset(val version: String, val gitLabNotesGeneration: String?) { val pageUrl: String? = null }
class Credentials { val generation = MutableStateFlow<String?>("original") }
open class RemotePatchBundle(val uid: Int, val credentials: Credentials, var lastNotifiedVersion: String? = null) {
    var searchUpdate = true; val enabled = true; var autoUpdate = false
    var installedVersionSignature: String? = "v1"; var updatedAt: Long? = 1L
    val state: PatchBundleSource.State = PatchBundleSource.State.Available
    val name = "bundle$uid"; val displayTitle = name; val endpoint = name
    var beforeFetch: suspend () -> Unit = {}
    var afterFetch: () -> Unit = {}
    var readFailure: Exception? = null
    var notesGeneration: String? = null
    var onCredentialRead: (suspend () -> Unit)? = null
    suspend fun releaseCredentialGeneration(): String? {
        readFailure?.let { throw it }
        onCredentialRead?.invoke()
        return if (uid == 1) credentials.generation.value else null
    }
    var available = true
    var availabilityByVersion: MutableMap<String, Boolean> = mutableMapOf()
    fun isUpdateAvailable(info: ReVancedAsset, forNotification: Boolean = false) =
        availabilityByVersion[info.version] ?: available
    data class PublishedRelease(val asset: ReVancedAsset?, val generation: String?, val timestamp: Long)
    companion object {
        private val publishedReleases = mutableMapOf<String, PublishedRelease>()
        private val newestPublishedRequest = mutableMapOf<String, Int>()
        private var publicationClock = 0L
        private var requestClock = 0L
        private fun nextPublicationRequest(): Int = synchronized(publishedReleases) { ++requestClock }.toInt()
        private fun recordPublication(key: String, request: Int, answer: ReVancedAsset?, generation: String?) {
            synchronized(publishedReleases) {
                if (request < (newestPublishedRequest[key] ?: 0)) return
                newestPublishedRequest[key] = request
                publishedReleases[key] = PublishedRelease(answer, generation, ++publicationClock)
            }
        }
    }
    open suspend fun latestInfoCacheIdentity(): String = "default"
    open suspend fun latestPublicationCacheIdentity(): String = latestInfoCacheIdentity()
    suspend fun latestPublicationKey(): String = "$uid|${latestPublicationCacheIdentity()}"
    fun latestPublishedRelease(publicationKey: String): PublishedRelease? =
        synchronized(publishedReleases) { publishedReleases[publicationKey] }
    suspend fun latestPublishedRelease(): PublishedRelease? = latestPublishedRelease(latestPublicationKey())
    open fun latestReleaseVersion(): String = latest
    var latest = "v1"; var manualVersion: String? = null
    var cacheAvailable = false
    private var cachedAnswer: ReVancedAsset? = null
    private var cachedGeneration: String? = null
    var lookups = 0; var payloads = 0; var manualLookups = 0
    var payloadFailure: Exception? = null
    suspend fun changelogHistoryIdentity() = endpoint + releaseCredentialGeneration()
    suspend fun fetchLatestReleaseInfo(refresh: Boolean = false): ReVancedAsset {
        val request = nextPublicationRequest()
        val generation = releaseCredentialGeneration()
        val key = "$uid|${latestInfoCacheIdentity()}"
        lookups++
        try {
            beforeFetch()
        } catch (empty: NoAvailableBundleException) {
            recordPublication(key, request, null, generation)
            throw empty
        }
        val answer = ReVancedAsset(latestReleaseVersion(), null)
        recordPublication(key, request, answer, generation)
        return answer.also { afterFetch() }
    }
    suspend fun download(info: ReVancedAsset, progress: PatchBundleDownloadProgress?,
        beforeDownload: suspend () -> Unit, generation: String?): PatchBundleDownloadResult {
        beforeDownload()
        payloads++
        payloadFailure?.let { throw it }
        return PatchBundleDownloadResult(info.version, null, info)
    }
    // DOWNLOAD METHODS
    suspend fun publishExternalAnswer(version: String) {
        val key = "$uid|${latestInfoCacheIdentity()}"
        val request = nextPublicationRequest()
        val generation = if (uid == 1) credentials.generation.value else null
        recordPublication(key, request, ReVancedAsset(version, null), generation)
    }
    open suspend fun fetchAvailableUpdateInfo(refresh: Boolean = false): ReVancedAsset {
        if (cacheAvailable && !refresh) {
            val generation = releaseCredentialGeneration()
            cachedAnswer?.takeIf { cachedGeneration == generation }?.let { return it }
        }
        check(refresh) { "Manual update notification reused cached release metadata" }
        val request = nextPublicationRequest()
        val generation = releaseCredentialGeneration()
        val key = "$uid|${latestInfoCacheIdentity()}"
        manualLookups++
        val answer = try {
            beforeFetch()
            val isPrivate = releaseCredentialGeneration() == "original" && notesGeneration != ""
            ReVancedAsset(manualVersion ?: if (isPrivate) "v2+private" else "v2+public", notesGeneration)
        } catch (empty: NoAvailableBundleException) {
            recordPublication(key, request, null, generation)
            throw empty
        }
        recordPublication(key, request, answer, generation)
        if (cacheAvailable) {
            cachedAnswer = answer
            cachedGeneration = generation
        }
        return answer.also { afterFetch() }
    }
}
class JsonPatchBundle(c: Credentials, last: String?) : RemotePatchBundle(1, c, last) {
    var useSpecificVersion = false; var selectedVersion: ReVancedAsset? = null
    var releaseSelectionKey = "stable"
    var pinVersion: String? = null
    var simulatePinnedPublication = false
    override suspend fun latestInfoCacheIdentity(): String =
        if (useSpecificVersion) "pinned:${pinVersion ?: selectedVersion?.version ?: releaseSelectionKey}" else "unpinned"
    override suspend fun latestPublicationCacheIdentity(): String =
        if (useSpecificVersion) "unpinned" else latestInfoCacheIdentity()
    override fun latestReleaseVersion(): String =
        if (useSpecificVersion && pinVersion != null) pinVersion!! else latest
    override suspend fun fetchAvailableUpdateInfo(refresh: Boolean): ReVancedAsset {
        if (!useSpecificVersion || !simulatePinnedPublication) return super.fetchAvailableUpdateInfo(refresh)
        check(refresh) { "Manual update notification reused cached release metadata" }
        val copy = JsonPatchBundle(credentials, lastNotifiedVersion).also {
            it.useSpecificVersion = false
            it.latest = latest
            it.beforeFetch = beforeFetch
            it.afterFetch = afterFetch
            it.readFailure = readFailure
        }
        return copy.fetchLatestReleaseInfo(refresh)
    }
}
class ExternalGraphqlPatchBundle(c: Credentials) : RemotePatchBundle(3, c) {
    fun artifactDiffers(info: ReVancedAsset, hash: String) = false
    fun artifactNotificationIdentity(info: ReVancedAsset): String? = null
}
class State(val sources: Map<Int, RemotePatchBundle>)
class Store(val state: MutableStateFlow<State>)
enum class BundleUpdateNetworkBlock { METERED, OFFLINE }
// VERSION POLICY
object R { object string { val bundle_update_metered = 1; val bundle_update_offline = 2; val patch_bundle_discovery_error = 3 } }
object app { fun getString(id: Int) = "failure" }
fun Exception.simpleMessage(): String? = message
class Repository(last: String?, lastPublic: String? = null) {
    val gitLabCredentials = Credentials()
    val first = JsonPatchBundle(gitLabCredentials, last)
    val second = RemotePatchBundle(2, gitLabCredentials, lastPublic)
    val sources = flowOf(listOf(first, second))
    val store = Store(MutableStateFlow(State(mapOf(1 to first, 2 to second))))
    val manualUpdateInfoFlow = MutableStateFlow(emptyMap<Int, ManualBundleUpdateInfo>())
    val tag = "fixture"
    private val updateJobMutex = Mutex()
    suspend fun <T> withRemoteUpdatesIdleLock(block: suspend () -> T) = updateJobMutex.withLock { block() }
    var networkBlock: BundleUpdateNetworkBlock? = null
    fun downloadNetworkBlock(): BundleUpdateNetworkBlock? = networkBlock
    fun migrateLegacyDiscoveryEndpoints(allowUnsafeNetwork: Boolean = false, predicate: (RemotePatchBundle) -> Boolean = { true }) {}
    suspend fun refreshFirst() = checkManualUpdates(1, userInitiated = true, refreshMetadata = true)
    suspend fun refreshFirstCached() = checkManualUpdates(1, userInitiated = true, refreshMetadata = false)
    suspend fun refreshSecond() = checkManualUpdates(2, userInitiated = true, refreshMetadata = true)
    suspend fun refreshAll() = checkManualUpdates(userInitiated = true, refreshMetadata = true)
    fun installedBundleSha256(uid: Int) = ""
    fun updateLastNotifiedVersion(uid: Int, version: String?, expectedSource: RemotePatchBundle, expectedInstalledSha256: String? = null) {
        if (store.state.value.sources[uid] === expectedSource) expectedSource.lastNotifiedVersion = version
    }
    var cleanup: (Set<Int>) -> Unit = {}
    fun removeUpdatedBundleNotifications(context: app, updatedUids: Set<Int>) {
        check(updateJobMutex.isLocked)
        cleanup(updatedUids)
    }
    suspend fun seedAutomatic() = checkManualUpdates(1, refreshMetadata = true, includeAutomatic = true)
    suspend fun meteredCheck() = needsBundleDownload(first)
    var cancelled = false
    private fun isRemoteUpdateCancelled(uid: Int) = cancelled
    private class BundleUpdateCancelled(val uid: Int) : Exception()
    suspend fun attempt(bundle: RemotePatchBundle, force: Boolean, refreshMetadata: Boolean,
        selectionOverrides: Map<Int, RemotePatchBundle> = emptyMap()): Throwable? {
        val progressNotification: Progress? = null
        val onProgress: PatchBundleDownloadProgress = { _, _ -> }
        suspend fun requireDownloadNetwork() {}
        var hadBundleFailures = false; var updateFailed = false; var lastUpdateError: Throwable? = null
        // DOWNLOAD ATTEMPT
        check(result == null && bundleFailed == hadBundleFailures && bundleFailed == updateFailed)
        check(bundleFailed == (lastUpdateError != null))
        return lastUpdateError
    }
    // REPOSITORY
}
object BundleUpdateNotificationDismissReceiver {
    const val EXTRA_DISMISSAL_MARKERS = "dismissal_markers"
    val dismissed = mutableSetOf<String>()
    fun dismissedMarkers(context: Context) = dismissed.toSet()
    fun clearDismissedMarkers(context: Context, markers: Set<String>) { dismissed.removeAll(markers) }
}
const val EXTRA_MANUAL_BUNDLE_UIDS = "manual_bundle_uids"
const val EXTRA_MANUAL_BUNDLE_GENERATIONS = "manual_bundle_generations"
data class Posted(val rows: Map<Int, String?>, val text: String, val markers: List<String>) {
    val extras get() = this
    fun getIntArray(key: String) = rows.keys.toIntArray().also { check(key == EXTRA_MANUAL_BUNDLE_UIDS) }
    fun getStringArray(key: String) = when (key) {
        EXTRA_MANUAL_BUNDLE_GENERATIONS -> rows.values.map { it.orEmpty() }.toTypedArray()
        BundleUpdateNotificationDismissReceiver.EXTRA_DISMISSAL_MARKERS -> markers.toTypedArray()
        else -> error("unknown extra")
    }
}
class Active(val id: Int, val tag: String?, val notification: Posted)
class Worker(val patchBundleRepository: Repository) {
    val applicationContext = Context(); val canNotify = true
    val BUNDLE_MANUAL_UPDATE_NOTIFICATION_ID = 1
    val bundleNotificationChannel = this; val id = "channel"
    val notificationManager = this; var posted: Posted? = null
    val cleaned = mutableListOf<Set<Int>>()
    val activeNotifications get() = listOfNotNull(posted?.let { Active(BUNDLE_MANUAL_UPDATE_NOTIFICATION_ID, null, it) })
    init {
        patchBundleRepository.cleanup = { removed ->
            cleaned += removed.toSet()
            posted = posted?.let { old ->
                val remaining = old.rows - removed
                if (remaining.isEmpty()) null else old.copy(rows = remaining,
                    markers = old.markers.filter { it.substringBefore(':').toInt() in remaining })
            }
        }
    }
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
private suspend fun checkNewerCheckSurvivesEarlierCommit() = coroutineScope {
    run {
        val repo = Repository("V2", "2")
        val source = repo.first
        val badges = repo.manualUpdateInfoFlow
        val firstStarted = CompletableDeferred<Unit>()
        val firstResume = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondResume = CompletableDeferred<Unit>()
        source.beforeFetch = {
            when (source.manualLookups) {
                1 -> { firstStarted.complete(Unit); firstResume.await() }
                2 -> { secondStarted.complete(Unit); secondResume.await() }
            }
        }
        val first = async { repo.refreshFirst() }
        firstStarted.await()
        val second = async { repo.refreshFirst() }
        secondStarted.await()
        source.manualVersion = "v2"
        firstResume.complete(Unit)
        var spins = 0
        while (badges.value[1]?.latestVersion != "v2" && spins < 1000) { spins++; yield() }
        check(badges.value[1]?.latestVersion == "v2")
        source.manualVersion = "v3"
        secondResume.complete(Unit)
        first.await(); second.await()
        check(badges.value[1]?.latestVersion == "v3") { "newer foreground check lost to older commit: ${badges.value[1]?.latestVersion}" }
    }
    run {
        val repo = Repository("V2", "2")
        val worker = Worker(repo)
        val source = repo.first
        val badges = repo.manualUpdateInfoFlow
        val firstStarted = CompletableDeferred<Unit>()
        val firstResume = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondResume = CompletableDeferred<Unit>()
        source.beforeFetch = {
            when (source.manualLookups) {
                1 -> { firstStarted.complete(Unit); firstResume.await() }
                2 -> { secondStarted.complete(Unit); secondResume.await() }
            }
        }
        val first = async { repo.refreshFirst() }
        firstStarted.await()
        val second = async { worker.run() }
        secondStarted.await()
        source.manualVersion = "v2"
        firstResume.complete(Unit)
        var spins = 0
        while (badges.value[1]?.latestVersion != "v2" && spins < 1000) { spins++; yield() }
        check(badges.value[1]?.latestVersion == "v2")
        source.manualVersion = "v3"
        secondResume.complete(Unit)
        first.await(); second.await()
        check(badges.value[1]?.latestVersion == "v3") { "newer worker check lost to older commit: ${badges.value[1]?.latestVersion}" }
        check("bundle1 v3" in checkNotNull(worker.posted).text) { "newer worker check did not post v3" }
    }
    run {
        val repo = Repository("V2", "2")
        val source = repo.first
        val badges = repo.manualUpdateInfoFlow
        val oldBadge = Repository.ManualBundleUpdateInfo("v3", null, "3", "original")
        badges.value = mapOf(1 to oldBadge)
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        source.beforeFetch = {
            if (source.manualLookups == 1) { started.complete(Unit); resume.await() }
        }
        val check = async { repo.refreshFirst() }
        started.await()
        badges.value = emptyMap()
        source.manualVersion = "v4"
        resume.complete(Unit)
        check.await()
        check(badges.value[1]?.latestVersion == "v4") { "newer check lost after installed update cleared badge: ${badges.value[1]?.latestVersion}" }
    }
    println("PASS: newer checks survive an earlier commit and a successful install clearing the badge")
}

private suspend fun checkWithdrawalRevalidationIsAtomic() = coroutineScope {
    val failures = mutableListOf<String>()
    run {
        val repo = Repository("V2", "2")
        val source = repo.first
        val badge = Repository.ManualBundleUpdateInfo("v2", null, "2", "original")
        repo.manualUpdateInfoFlow.value = mapOf(1 to badge)
        source.manualVersion = "v2"
        source.availabilityByVersion["v2"] = false
        val fetched = CompletableDeferred<Unit>()
        source.afterFetch = { if (source.manualLookups == 1) fetched.complete(Unit) }
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch { repo.withRemoteUpdatesIdleLock { held.complete(Unit); release.await() } }
        held.await()
        val planning = async { repo.meteredCheck() }
        fetched.await()
        repeat(5) { yield() }
        source.publishExternalAnswer("v3")
        release.complete(Unit)
        holder.join()
        val needed = planning.await()
        if (!needed || repo.manualUpdateInfoFlow.value[1] !== badge) failures += "planning"
    }
    run {
        val repo = Repository("V2", "2")
        val source = repo.first
        val badge = Repository.ManualBundleUpdateInfo("v2", null, "2", "original")
        repo.manualUpdateInfoFlow.value = mapOf(1 to badge)
        source.latest = "v2"
        source.availabilityByVersion["v2"] = false
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var fetches = 0
        val fetched = CompletableDeferred<Unit>()
        source.afterFetch = { fetches++; if (fetches == 2) fetched.complete(Unit) }
        val holder = launch { repo.withRemoteUpdatesIdleLock { held.complete(Unit); release.await() } }
        held.await()
        val attempt = async { repo.attempt(source, force = false, refreshMetadata = true) }
        fetched.await()
        repeat(5) { yield() }
        source.publishExternalAnswer("v3")
        release.complete(Unit)
        holder.join()
        attempt.await()
        if (repo.manualUpdateInfoFlow.value[1] !== badge) failures += "attempt-positive"
    }
    run {
        val repo = Repository("V2", "2")
        val source = repo.first
        val badge = Repository.ManualBundleUpdateInfo("v2", null, "2", "original")
        repo.manualUpdateInfoFlow.value = mapOf(1 to badge)
        source.latest = "v2"
        var calls = 0
        val thrown = CompletableDeferred<Unit>()
        source.beforeFetch = {
            calls++
            if (calls == 2) {
                thrown.complete(Unit)
                throw NoAvailableBundleException("empty")
            }
        }
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch { repo.withRemoteUpdatesIdleLock { held.complete(Unit); release.await() } }
        held.await()
        val attempt = async { repo.attempt(source, force = false, refreshMetadata = true) }
        thrown.await()
        repeat(5) { yield() }
        source.publishExternalAnswer("v3")
        release.complete(Unit)
        holder.join()
        attempt.await()
        if (repo.manualUpdateInfoFlow.value[1] !== badge) failures += "attempt-empty"
    }
    check(failures.isEmpty()) { "Withdrawal revalidation was not atomic: $failures" }
    println("PASS: withdrawal revalidation runs under the update idle lock")
}

private suspend fun checkCachedRecheckRestoresRemovedBadge() = coroutineScope {
    val repo = Repository("V2", "2")
    val source = repo.first
    source.cacheAvailable = true
    source.manualVersion = "v2"
    repo.refreshFirst()
    check(1 in repo.manualUpdateInfoFlow.value)
    repo.manualUpdateInfoFlow.value = emptyMap()
    repo.refreshFirstCached()
    check(repo.manualUpdateInfoFlow.value[1]?.latestVersion == "v2") {
        "cached recheck left the removed badge missing"
    }
    println("PASS: cached recheck restores a badge removed without a new publication")
}

private suspend fun checkCredentialMismatchPlanningIsInconclusive() = coroutineScope {
    val repo = Repository("V2", "2")
    val source = repo.first
    val badge = Repository.ManualBundleUpdateInfo("v2", null, "2", "original")
    repo.manualUpdateInfoFlow.value = mapOf(1 to badge)
    source.manualVersion = "v2"
    source.beforeFetch = {
        if (source.manualLookups == 1) {
            repo.gitLabCredentials.generation.value = "replacement"
            source.publishExternalAnswer("v3")
            throw NoAvailableBundleException("empty")
        }
    }
    val failure = runCatching { repo.meteredCheck() }.exceptionOrNull()
    check(failure != null) { "credential generation mismatch was reported as no update needed" }
    check(repo.manualUpdateInfoFlow.value[1] === badge) { "mismatch planning check cleared the badge" }
    println("PASS: credential generation mismatch stays inconclusive during download planning")
}

private suspend fun checkWorkerNotifiesForegroundAppliedPublication() = coroutineScope {
    val repo = Repository("V2", "2")
    val worker = Worker(repo)
    worker.run()
    val initial = checkNotNull(worker.posted)
    check("bundle1 v2" in initial.text)
    val source = repo.first
    val before = source.manualLookups
    val started = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    source.manualVersion = "v2"
    source.beforeFetch = {
        if (source.manualLookups == before + 1) {
            started.complete(Unit)
            resume.await()
        }
    }
    val delayed = async { worker.run() }
    started.await()
    source.manualVersion = "v3"
    check(repo.refreshFirst() == null)
    check(repo.manualUpdateInfoFlow.value.getValue(1).latestVersion == "v3")
    source.manualVersion = "v2"
    resume.complete(Unit)
    delayed.await()
    val posted = checkNotNull(worker.posted)
    check(posted.rows.containsKey(1) && "bundle1 v3" in posted.text) {
        "worker did not notify foreground-applied publication: rows=${posted.rows} text=${posted.text}"
    }
    println("PASS: worker notifies a foreground-applied publication missing from lastNotifiedVersion")
}

private suspend fun checkNewerPublicationProtectsWithdrawals() = coroutineScope {
    val failures = mutableListOf<String>()
    run {
        val repo = Repository("V2", "2")
        val source = repo.first
        val badge = Repository.ManualBundleUpdateInfo("v2", null, "2", "original")
        repo.manualUpdateInfoFlow.value = mapOf(1 to badge)
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        source.beforeFetch = {
            if (source.manualLookups == 1) {
                started.complete(Unit)
                resume.await()
                throw NoAvailableBundleException("empty")
            }
        }
        val planning = async { repo.meteredCheck() }
        started.await()
        source.publishExternalAnswer("v3")
        check(source.latestPublishedRelease()?.asset?.version == "v3")
        resume.complete(Unit)
        val needed = planning.await()
        if (!needed || repo.manualUpdateInfoFlow.value[1] !== badge) failures += "planning"
    }
    run {
        val repo = Repository("V2", "2")
        val source = repo.first
        val badge = Repository.ManualBundleUpdateInfo("v2", null, "2", "original")
        repo.manualUpdateInfoFlow.value = mapOf(1 to badge)
        source.latest = "v2"
        var calls = 0
        source.beforeFetch = {
            calls++
            if (calls == 2) {
                source.beforeFetch = {}
                source.publishExternalAnswer("v3")
                throw NoAvailableBundleException("empty")
            }
        }
        repo.attempt(source, force = false, refreshMetadata = true)
        if (repo.manualUpdateInfoFlow.value[1] !== badge) failures += "attempt"
    }
    check(failures.isEmpty()) { "Older empty lookup cleared newer publication: $failures" }
    println("PASS: newer published answer protects planning and download withdrawal")
}

private suspend fun checkDownloadWithdrawals() {
    val withdrawn = setOf("empty", "forcedEmpty", "coldEmpty", "emptyWithoutPreflight", "rollback",
        "autoEmpty", "autoRollback", "meteredEmpty", "meteredRollback")
    val controls = listOf("offline", "missing", "timeout", "cancel", "cancelledUid", "payloadFailed",
        "pinnedEmpty", "pinnedCurrent", "dismissed", "changedSelection", "changedInstall", "newBadge",
        "ineligible", "invalidVersion", "autoInvalidVersion", "meteredInvalidVersion", "autoNewBadge",
        "overrideEmpty", "cachedInvalidVersion", "autoCachedInvalidVersion")
    val failures = mutableListOf<String>()
    for (case in withdrawn + controls) {
        val repo = Repository("V2", "2")
        val worker = Worker(repo)
        val source = repo.first
        source.autoUpdate = case.startsWith("auto")
        worker.run()
        if (source.autoUpdate) check(repo.seedAutomatic() == null)
        val before = checkNotNull(worker.posted)
        check(before.rows == if (source.autoUpdate) mapOf(2 to null) else mapOf(1 to "original", 2 to null))
        val badges = repo.manualUpdateInfoFlow
        var expectedBadge: Repository.ManualBundleUpdateInfo? = badges.value.getValue(1)
        val sibling = badges.value.getValue(2)
        if (case == "coldEmpty" || case == "ineligible") {
            badges.value = badges.value - 1
            expectedBadge = null
        }
        source.available = case == "payloadFailed"
        source.useSpecificVersion = case.startsWith("pinned") || case == "dismissed"
        if (case.startsWith("pinned")) source.selectedVersion = ReVancedAsset("v1", null)
        when (case) {
            "offline" -> source.beforeFetch = { throw java.io.IOException("offline") }
            "missing" -> source.beforeFetch = { throw NoSuchElementException("malformed") }
            "timeout" -> source.beforeFetch = { withTimeout(1) { awaitCancellation() } }
            "cancel" -> source.beforeFetch = { throw CancellationException("stop") }
            "cancelledUid" -> source.afterFetch = { repo.cancelled = true }
            "payloadFailed" -> source.payloadFailure = java.io.IOException("download failed")
            "ineligible" -> source.searchUpdate = false
            "invalidVersion", "autoInvalidVersion", "cachedInvalidVersion", "autoCachedInvalidVersion" -> source.latest = " "
            "meteredInvalidVersion" -> source.manualVersion = " "
            "changedSelection", "changedInstall" -> source.afterFetch = {
                val replacement = JsonPatchBundle(repo.gitLabCredentials, "V2")
                if (case == "changedInstall") replacement.installedVersionSignature = "v3"
                else replacement.releaseSelectionKey = "preview"
                repo.store.state.value = State(mapOf(1 to replacement, 2 to repo.second))
            }
            "newBadge", "autoNewBadge" -> source.afterFetch = {
                val replacement = Repository.ManualBundleUpdateInfo("v2", null, "2", "original")
                expectedBadge = replacement
                badges.value = badges.value + (1 to replacement)
            }
            else -> if (case.contains("empty", ignoreCase = true)) {
                source.beforeFetch = { throw NoAvailableBundleException("empty") }
            }
        }
        val error = if (case.startsWith("metered")) {
            check(!repo.meteredCheck()); null
        } else try {
            repo.attempt(source, force = case == "forcedEmpty" || case == "overrideEmpty",
                refreshMetadata = case !in setOf("emptyWithoutPreflight", "cachedInvalidVersion", "autoCachedInvalidVersion"),
                selectionOverrides = if (case == "overrideEmpty") mapOf(1 to source) else emptyMap())
        } catch (cancel: CancellationException) {
            check(case == "cancel"); cancel
        }
        val correctError = when (case) {
            "offline", "payloadFailed" -> error is java.io.IOException
            "missing" -> error is NoSuchElementException && error !is NoAvailableBundleException
            "timeout" -> error is TimeoutCancellationException
            "cancel" -> error is CancellationException
            "pinnedEmpty", "overrideEmpty" -> error is NoAvailableBundleException
            else -> error == null
        }
        if (case in withdrawn) expectedBadge = null
        val rows = if (case in withdrawn) mapOf(2 to null) else before.rows
        val immediate = worker.posted
        check(badges.value[2] === sibling && source.payloads == if (case == "payloadFailed") 1 else 0)
        if (!case.startsWith("metered")) check((source.lookups == 0) == (case == "dismissed"))
        val badgeMatches = badges.value[1] === expectedBadge
        if (case in withdrawn) {
            repo.networkBlock = BundleUpdateNetworkBlock.OFFLINE
            worker.run()
        }
        val correct = correctError && badgeMatches && immediate?.rows == rows && worker.posted?.rows == rows &&
            immediate.markers == rows.keys.map { "$it:2" }
        println("download $case matched=$correct")
        if (!correct) {
            failures += "$case(error=${error?.javaClass?.simpleName}, badgeMatches=$badgeMatches, rows=${immediate?.rows?.keys})"
        }
    }
    check(failures.isEmpty()) { "Download withdrawals: $failures" }
    println("PASS: confirmed download withdrawals retire only the matching badge and eligible alert")
}
private suspend fun checkManualAlertCommits() = coroutineScope {
    val failures = mutableListOf<String>()
    fun verify(case: String, correct: Boolean) {
        println("alert $case matched=$correct")
        if (!correct) failures += case
    }
    fun checkCancelled(error: Throwable?, stop: CancellationException) {
        // Coroutine stack recovery can wrap the original cancellation when JVM assertions are enabled.
        check(error is CancellationException && (error === stop || error.cause === stop))
    }
    // UID 1 returns before the worker starts. UID 2 holds the foreground batch open until it posts.
    for (case in listOf("emptyNew", "emptyReplaced", "emptyEquivalent", "rollbackNew", "positiveReplaced",
        "positiveAfterClear", "positiveColdAfterClear", "emptyUnchanged", "coldEmptyUnchanged", "rollbackUnchanged", "positiveUnchanged")) {
        val repo = Repository("V2", "2")
        val worker = Worker(repo)
        val badges = repo.manualUpdateInfoFlow
        if (!case.endsWith("New")) worker.run()
        if (case == "coldEmptyUnchanged" || case == "positiveColdAfterClear") badges.value = emptyMap()
        val before = badges.value[1]
        val firstDone = CompletableDeferred<Unit>()
        val secondWaiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val positive = case.startsWith("positive")
        val rollback = case.startsWith("rollback")
        repo.first.manualVersion = if (rollback) "v1" else "v3"
        if (positive || rollback) repo.first.afterFetch = { firstDone.complete(Unit) }
        else repo.first.beforeFetch = {
            firstDone.complete(Unit)
            throw NoAvailableBundleException("empty")
        }
        repo.second.beforeFetch = { secondWaiting.complete(Unit); resume.await() }
        val refresh = async { repo.refreshAll() }
        firstDone.await(); secondWaiting.await()
        check(!refresh.isCompleted && badges.value[1] === before)
        repo.first.beforeFetch = {}; repo.first.afterFetch = {}; repo.second.beforeFetch = {}
        val concurrent = !case.endsWith("Unchanged")
        if (concurrent) {
            repo.first.manualVersion = if (case == "emptyEquivalent") "v2+private" else "v4"
            if (case.endsWith("AfterClear")) repo.first.available = false
            worker.run()
            if (case == "positiveColdAfterClear") check(before == null && 1 !in badges.value)
            else check(badges.value[1] !== before)
            val markers = when (case) {
                "positiveAfterClear", "positiveColdAfterClear" -> listOf("2:2")
                "emptyEquivalent" -> listOf("1:2", "2:2")
                else -> listOf("1:4", "2:2")
            }
            check(worker.posted?.markers == markers)
        }
        val committed = badges.value[1]
        val posted = checkNotNull(worker.posted)
        repo.first.available = !rollback
        resume.complete(Unit)
        check(refresh.await() == null)
        val badgeOk = when {
            concurrent -> badges.value[1] === committed
            positive -> badges.value[1]?.latestVersion == "v3"
            else -> 1 !in badges.value
        }
        val rowsOk = if (concurrent || positive) worker.posted == posted
            else worker.posted?.rows == mapOf(2 to null) && worker.posted?.markers == listOf("2:2")
        verify("foreground/$case", badgeOk && rowsOk && 2 in badges.value)
    }
    // Delay the worker's first lookup, commit a newer check, then deliver the old response.
    for (case in listOf("emptyEquivalent", "emptyCold", "emptyChanged", "emptyReposted", "emptyUnposted",
        "emptyDismissed", "rollbackEquivalent", "positiveEquivalent", "positiveWithdrawn", "positiveColdWithdrawn",
        "emptyUnchanged", "rollbackUnchanged", "positiveUnchanged", "positiveSibling", "cancel")) {
        val repo = Repository("V2", "2")
        val worker = Worker(repo)
        val badges = repo.manualUpdateInfoFlow
        val source = repo.first
        worker.run()
        val original = checkNotNull(worker.posted)
        check(original.markers == listOf("1:2", "2:2"))
        if ("Cold" in case) badges.value = emptyMap()
        if (case == "emptyUnposted") worker.posted = null
        val before = badges.value[1]
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val stop = CancellationException("cancel worker lookup")
        val positive = case.startsWith("positive")
        val rollback = case.startsWith("rollback")
        source.beforeFetch = {
            waiting.complete(Unit)
            resume.await()
            if (!positive && !rollback) throw NoAvailableBundleException("Reseam index has no release in the selected channel.")
        }
        val delayed = async { worker.run() }
        waiting.await()
        check(!delayed.isCompleted && badges.value[1] === before && source.manualLookups == 2)
        source.beforeFetch = {}
        val unchanged = case.endsWith("Unchanged") || case == "positiveSibling"
        val withdrawn = case.endsWith("Withdrawn")
        when {
            case == "positiveSibling" -> {
                repo.second.beforeFetch = { throw NoAvailableBundleException("empty") }
                check(repo.refreshSecond() == null && worker.posted?.markers == listOf("1:2"))
                repo.second.beforeFetch = {}
            }
            case == "emptyReposted" -> {
                source.manualVersion = "v4"
                worker.run()
                check(worker.posted?.markers == listOf("1:4", "2:2"))
            }
            !unchanged -> {
                if (withdrawn) source.beforeFetch = { throw NoAvailableBundleException("empty") }
                if (case == "emptyChanged") source.manualVersion = "v4"
                check(repo.refreshFirst() == null)
                source.beforeFetch = {}
                if (withdrawn) check(1 !in badges.value && worker.posted?.markers == listOf("2:2"))
                else check(badges.value.getValue(1) !== before && badges.value.getValue(1).latestVersion ==
                    if (case == "emptyChanged") "v4" else "v2+private")
            }
        }
        if (case == "emptyDismissed") BundleUpdateNotificationDismissReceiver.dismissed += "1:2"
        val committed = badges.value[1]
        val last = source.lastNotifiedVersion
        val cleanups = worker.cleaned.size
        source.manualVersion = if (rollback) "v1" else "v3"
        source.available = !rollback
        if (case == "cancel") delayed.cancel(stop)
        resume.complete(Unit)
        val result = runCatching { delayed.await() }
        if (case == "cancel") checkCancelled(result.exceptionOrNull(), stop) else result.getOrThrow()
        check(source.manualLookups == if (unchanged) 2 else 3)
        val retired = unchanged && !positive
        val expectedVersion = when {
            retired || withdrawn || case in setOf("emptyUnposted", "emptyDismissed") -> null
            case == "emptyChanged" -> "v4"
            unchanged -> "v3"
            case == "emptyReposted" -> "v4"
            else -> "v2+private"
        }
        val rows = if (expectedVersion == null) mapOf(2 to null) else mapOf(1 to "original", 2 to null)
        val markers = listOfNotNull(expectedVersion?.let { "1:${it.removePrefix("v").substringBefore('+')}" }, "2:2")
        val alert = worker.posted
        val badgeOk = when {
            retired -> 1 !in badges.value
            unchanged -> badges.value.getValue(1).latestVersion == "v3"
            else -> badges.value[1] === committed
        }
        val postedOk = alert != null && alert.rows.entries.toList() == rows.entries.toList() && alert.markers == markers &&
            "bundle2 v2+public" in alert.text && (if (expectedVersion == null) "bundle1" !in alert.text
                else "bundle1 $expectedVersion" in alert.text)
        val cleanupOk = worker.cleaned.drop(cleanups) == if (retired) listOf(setOf(1)) else emptyList<Set<Int>>()
        val lastOk = source.lastNotifiedVersion == when {
            unchanged && positive -> "3"
            case == "emptyChanged" -> "4"
            else -> last
        }
        if (!badgeOk || !postedOk || !cleanupOk || !lastOk) {
            println("delayedWorker/$case badge=$badgeOk posted=$postedOk cleanup=$cleanupOk last=$lastOk")
        }
        verify("delayedWorker/$case", badgeOk && postedOk && cleanupOk && lastOk)
        BundleUpdateNotificationDismissReceiver.dismissed.clear()
    }
    // A worker can also finish UID 1 but wait on UID 2 while a second worker posts a newer row.
    for (case in listOf("new", "alreadyNotified", "empty", "sameIdentity", "foregroundOnly", "dismissed")) {
        val repo = Repository("V2", "2")
        val worker = Worker(repo)
        worker.run()
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        if (case == "empty") repo.first.beforeFetch = { throw NoAvailableBundleException("empty") }
        if (case != "alreadyNotified") repo.first.manualVersion = "v3"
        repo.second.beforeFetch = { waiting.complete(Unit); resume.await() }
        val delayed = async { worker.run() }
        waiting.await()
        check(!delayed.isCompleted && repo.first.manualLookups == 2)
        check(repo.first.lastNotifiedVersion == if (case == "empty" || case == "alreadyNotified") "V2" else "3")
        repo.first.beforeFetch = {}; repo.second.beforeFetch = {}
        val newer = if (case == "sameIdentity") "v3+new" else "v4"
        val identity = if (case == "sameIdentity") "3" else "4"
        repo.first.manualVersion = newer
        if (case == "foregroundOnly") check(repo.refreshFirst() == null) else {
            worker.run()
            val posted = checkNotNull(worker.posted)
            check(posted.markers == listOf("1:$identity", "2:2") && repo.first.lastNotifiedVersion == identity)
            check("bundle1 $newer" in posted.text)
        }
        val committed = repo.manualUpdateInfoFlow.value.getValue(1)
        check(committed.latestVersion == newer)
        if (case == "dismissed") BundleUpdateNotificationDismissReceiver.dismissed += "1:4"
        resume.complete(Unit)
        delayed.await()
        val keep = case != "foregroundOnly" && case != "dismissed"
        val rows = if (keep) mapOf(1 to "original", 2 to null) else mapOf(2 to null)
        val markers = if (keep) listOf("1:$identity", "2:2") else listOf("2:2")
        val alert = worker.posted
        verify("pending/$case", repo.manualUpdateInfoFlow.value[1] === committed &&
            alert != null && alert.rows.entries.toList() == rows.entries.toList() && alert.markers == markers &&
            (if (keep) "bundle1 $newer" in alert.text else "bundle1" !in alert.text))
        BundleUpdateNotificationDismissReceiver.dismissed.clear()
    }
    for (case in listOf("recheck", "invalid", "fetchFailure", "superseded", "empty", "rollback", "cancel")) {
        val repo = Repository("V2")
        val stop = CancellationException("cancel recheck")
        when (case) {
            "recheck" -> repo.first.afterFetch = { repo.first.readFailure = java.io.IOException("unavailable") }
            "invalid" -> repo.first.manualVersion = "v+build"
            "superseded" -> repo.first.beforeFetch = {
                repo.first.beforeFetch = {}
                check(repo.refreshFirst() == null)
                throw NoAvailableBundleException("empty")
            }
            "fetchFailure" -> repo.first.beforeFetch = { throw java.io.IOException("offline") }
            "empty" -> repo.first.beforeFetch = { throw NoAvailableBundleException("empty") }
            "rollback" -> repo.first.available = false
            "cancel" -> repo.first.afterFetch = { repo.first.readFailure = stop }
        }
        val inconclusive = mutableListOf<Int>()
        val result = runCatching {
            repo.fetchUpdatesAndNotify(Context(), predicate = { it.uid == 1 }, onInconclusive = { inconclusive += it },
                onAlreadyNotified = { _, _, _, _ -> error("unexpected existing row") }) { _, _, _, _ -> error("unexpected new row") }
        }
        if (case == "cancel") checkCancelled(result.exceptionOrNull(), stop) else check(!result.getOrThrow())
        val expected = if (case in setOf("recheck", "invalid", "fetchFailure", "superseded")) listOf(1) else emptyList()
        verify("onInconclusive/$case", inconclusive == expected)
    }
    for (case in listOf("recheck", "invalid", "coldRecheck", "coldInvalid", "rotatedRecheck", "rotatedInvalid", "cancel")) {
        val original = Repository("V2", "2")
        val initial = Worker(original)
        initial.run()
        val repo = if (case.startsWith("cold")) Repository("V2", "2") else original
        val worker = Worker(repo).apply { posted = checkNotNull(initial.posted) }
        val badge = repo.manualUpdateInfoFlow.value[1]
        val rotated = case.startsWith("rotated")
        val stop = CancellationException("cancel recheck")
        var reads = 0
        val invalid = case.endsWith("invalid", ignoreCase = true)
        repo.first.manualVersion = if (invalid) " " else "v3"
        repo.first.afterFetch = {
            reads++
            if (!invalid) repo.first.readFailure = if (case == "cancel") stop else java.io.IOException("unavailable")
        }
        if (rotated) repo.second.beforeFetch = { repo.gitLabCredentials.generation.value = "replacement" }
        val attempt = runCatching { worker.run() }
        if (case == "cancel") checkCancelled(attempt.exceptionOrNull(), stop) else attempt.getOrThrow()
        check(reads == 1 && repo.first.lastNotifiedVersion == "V2" && repo.manualUpdateInfoFlow.value[1] === badge)
        val rows = if (rotated) mapOf(2 to null) else mapOf(1 to "original", 2 to null)
        val alert = checkNotNull(worker.posted)
        verify("worker/$case", alert.rows.entries.toList() == rows.entries.toList() &&
            alert.markers == rows.keys.map { "$it:2" } && "v3" !in alert.text && (!rotated || "bundle1" !in alert.text))
        repo.first.readFailure = null
        repo.first.afterFetch = { reads++ }
        repo.first.manualVersion = "v4"
        worker.run()
        val updated = checkNotNull(worker.posted)
        verify("retry/$case", reads == 2 && repo.first.lastNotifiedVersion == "4" &&
            repo.manualUpdateInfoFlow.value.getValue(1).latestVersion == "v4" && "bundle1 v4" in updated.text &&
            updated.rows == mapOf(1 to repo.gitLabCredentials.generation.value, 2 to null) &&
            updated.markers == listOf("1:4", "2:2"))
    }
    check(failures.isEmpty()) { "Manual alert commits: $failures" }
    println("PASS: delayed refresh and inconclusive checks preserve eligible manual alerts")
}
private suspend fun checkPublicationDuringCommitCredentialRead() = coroutineScope {
    val repo = Repository("V2", "2")
    val source = repo.first
    source.manualVersion = "v2"
    var reads = 0
    source.onCredentialRead = {
        reads++
        if (reads == 4) source.publishExternalAnswer("v4")
    }
    check(repo.refreshFirst() == null)
    check(repo.manualUpdateInfoFlow.value[1]?.latestVersion == "v4") {
        "publication during commit credential read was lost: reads=$reads badge=${repo.manualUpdateInfoFlow.value[1]?.latestVersion}"
    }
}

private suspend fun checkPublicationScopes() = coroutineScope {
    run {
        val repo = Repository("V2", "2")
        val source = repo.first
        source.availabilityByVersion["v1"] = false
        source.useSpecificVersion = true
        source.pinVersion = "v1"
        source.latest = "v2"
        source.simulatePinnedPublication = true
        check(source.fetchLatestReleaseInfo(true).version == "v1")
        check(repo.refreshFirst() == null)
        check(repo.manualUpdateInfoFlow.value[1]?.latestVersion == "v2") {
            "pinned publication used the pin stream: ${repo.manualUpdateInfoFlow.value[1]?.latestVersion}"
        }
    }
    run {
        val repo = Repository("V2", "2")
        repo.second.latest = "v9"
        check(repo.second.fetchLatestReleaseInfo(true).version == "v9")
        repo.first.manualVersion = "v2"
        check(repo.refreshFirst() == null)
        check(repo.manualUpdateInfoFlow.value[1]?.latestVersion == "v2") {
            "another source publication leaked into the manual check: ${repo.manualUpdateInfoFlow.value[1]?.latestVersion}"
        }
    }
    println("PASS: release publication scopes stay per source and per pinned update stream")
}

private suspend fun checkOlderWorkerCannotBeatNewerRefresh() = coroutineScope {
    for (installedResponse in listOf(false, true)) {
        val repo = Repository("V2", "2")
        val worker = Worker(repo)
        val source = repo.first
        val badges = repo.manualUpdateInfoFlow
        if (installedResponse) source.availabilityByVersion["v1"] = false
        val firstWaiting = CompletableDeferred<Unit>()
        val firstResume = CompletableDeferred<Unit>()
        source.manualVersion = "v2"
        source.beforeFetch = {
            if (source.manualLookups == 1) {
                firstWaiting.complete(Unit)
                firstResume.await()
            }
        }
        val delayed = async { worker.run() }
        firstWaiting.await()

        val secondWaiting = CompletableDeferred<Unit>()
        val secondResume = CompletableDeferred<Unit>()
        val newerVersion = if (installedResponse) "v1" else "v3"
        source.manualVersion = newerVersion
        repo.second.beforeFetch = {
            if (repo.second.manualLookups == 1) {
                secondWaiting.complete(Unit)
                secondResume.await()
            }
        }
        val foreground = async { repo.refreshAll() }
        secondWaiting.await()
        var spins = 0
        while (source.latestPublishedRelease()?.asset?.version != newerVersion && spins < 1000) {
            spins++
            yield()
        }
        check(source.latestPublishedRelease()?.asset?.version == newerVersion)
        check(!foreground.isCompleted && delayed.isActive)

        source.manualVersion = "v2"
        firstResume.complete(Unit)
        delayed.await()
        check(!foreground.isCompleted)
        val afterWorker = checkNotNull(worker.posted)
        if (installedResponse) {
            check(1 !in badges.value) { "older worker committed v2 over an installed-version refresh" }
            check("bundle1" !in afterWorker.text) { "alert advertised v2 after an installed-version refresh" }
        } else {
            check(badges.value[1]?.latestVersion == "v3") { "older worker committed ${badges.value[1]?.latestVersion} over v3" }
            check("bundle1 v3" in afterWorker.text) { "alert did not advertise v3" }
        }
        secondResume.complete(Unit)
        check(foreground.await() == null)
        val finalAlert = checkNotNull(worker.posted)
        if (installedResponse) {
            check(1 !in badges.value)
            check(finalAlert.rows.keys == setOf(2) && finalAlert.markers == listOf("2:2"))
            check("bundle1" !in finalAlert.text)
        } else {
            check(badges.value[1]?.latestVersion == "v3")
            check(finalAlert.rows.keys == setOf(1, 2) && finalAlert.markers == listOf("1:3", "2:2"))
            check("bundle1 v3" in finalAlert.text)
        }
    }
    println("PASS: an older worker lookup cannot override a newer foreground refresh")
}

fun main() = runBlocking {
    checkDownloadWithdrawals()
    val lost = mutableListOf<String>()
    for (scenario in listOf("emptyWorker", "emptyForeground", "rollbackForeground")) {
        val repo = Repository("V2", "2")
        val worker = Worker(repo)
        worker.run()
        check(worker.posted?.rows == mapOf(1 to "original", 2 to null))
        if (scenario == "rollbackForeground") repo.first.available = false
        else repo.first.beforeFetch = { throw NoAvailableBundleException("empty") }
        if (scenario != "emptyWorker") {
            val error = repo.refreshFirst()
            if (error != null || worker.posted?.rows != mapOf(2 to null)) lost += "immediate:$scenario"
            repo.networkBlock = BundleUpdateNetworkBlock.OFFLINE
        }
        worker.run()
        if (worker.posted?.rows != mapOf(2 to null) || 1 in repo.manualUpdateInfoFlow.value) lost += scenario
    }
    for (scenario in listOf("coldBlocked", "coldFailed", "coldRotated", "coldConfirmed", "overlap", "swiped")) {
        val original = Repository("V2", "2")
        val initial = Worker(original)
        initial.run()
        check(initial.posted?.rows == mapOf(1 to "original", 2 to null))
        val repo = if (scenario.startsWith("cold")) Repository("V2", "2") else original
        val worker = Worker(repo).apply { posted = initial.posted }
        when (scenario) {
            "coldBlocked", "coldRotated" -> {
                repo.networkBlock = BundleUpdateNetworkBlock.METERED
                if (scenario == "coldRotated") repo.gitLabCredentials.generation.value = "another"
            }
            "coldFailed" -> repo.second.beforeFetch = { throw java.io.IOException("offline") }
            "coldConfirmed" -> repo.second.available = false
            "overlap" -> repo.first.beforeFetch = {
                repo.first.beforeFetch = {}
                check(repo.refreshFirst() == null)
                throw java.io.IOException("offline")
            }
            "swiped" -> repo.second.beforeFetch = {
                worker.posted = null
                BundleUpdateNotificationDismissReceiver.dismissed += setOf("1:2", "2:2")
                throw java.io.IOException("offline")
            }
        }
        worker.run()
        val expected = when (scenario) {
            "swiped" -> emptyMap()
            "coldConfirmed" -> mapOf(1 to "original")
            "coldRotated" -> mapOf(2 to null)
            else -> mapOf(1 to "original", 2 to null)
        }
        if (worker.posted?.rows.orEmpty().entries.toList() != expected.entries.toList() ||
            worker.posted?.markers.orEmpty() != expected.keys.map { "$it:2" }) lost += scenario
        BundleUpdateNotificationDismissReceiver.dismissed.clear()
    }
    for (scenario in listOf("one", "both", "dismissed", "removed", "installed", "rotation", "neverPosted", "blocked")) {
        val repo = Repository("V2")
        val worker = Worker(repo)
        worker.run()
        check(worker.posted?.rows == mapOf(1 to "original", 2 to null))
        repo.second.beforeFetch = { throw java.io.IOException("unavailable") }
        when (scenario) {
            "both" -> repo.first.beforeFetch = repo.second.beforeFetch
            "dismissed" -> BundleUpdateNotificationDismissReceiver.dismissed += "2:2"
            "removed" -> repo.store.state.value = State(mapOf(1 to repo.first))
            "installed" -> {
                // A successful install clears both the Room marker and the in-memory badge.
                repo.second.lastNotifiedVersion = null
                repo.manualUpdateInfoFlow.value = repo.manualUpdateInfoFlow.value - 2
            }
            "rotation" -> {
                repo.first.beforeFetch = repo.second.beforeFetch
                repo.gitLabCredentials.generation.value = "replacement"
            }
            "neverPosted" -> worker.posted = null
            "blocked" -> repo.networkBlock = BundleUpdateNetworkBlock.METERED
        }
        worker.run()
        val expected = when (scenario) {
            "rotation" -> mapOf(2 to null)
            "dismissed", "removed", "installed", "neverPosted" -> mapOf(1 to "original")
            else -> mapOf(1 to "original", 2 to null)
        }
        if (worker.posted?.rows != expected || worker.posted?.markers != expected.keys.map { "$it:2" }) lost += scenario
        BundleUpdateNotificationDismissReceiver.dismissed.clear()
        repo.first.beforeFetch = {}; repo.second.beforeFetch = {}; repo.networkBlock = null
        repo.first.available = false; repo.second.available = false
        worker.run()
        check(worker.posted == null) { "definitive result retained a stale alert" }
    }
    check(lost.isEmpty()) { "inconclusive alert rows: $lost" }
    for (background in listOf(true, false)) {
        val repo = Repository(null)
        var ran = false
        repo.first.beforeFetch = {
            val policy = checkNotNull(currentCoroutineContext()[CatalogRequestPolicy]) { "missing update request policy" }
            check(policy.blockReason() == null)
            repo.networkBlock = BundleUpdateNetworkBlock.METERED
            check((policy.blockReason() != null) == background)
            repo.networkBlock = BundleUpdateNetworkBlock.OFFLINE
            check(policy.blockReason() != null)
            repo.networkBlock = null
            ran = true
        }
        if (background) Worker(repo).run() else check(repo.refreshFirst() == null)
        check(ran && currentCoroutineContext()[CatalogRequestPolicy] == null)
    }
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
    checkManualAlertCommits()
    checkOlderWorkerCannotBeatNewerRefresh()
    checkPublicationScopes()
    checkPublicationDuringCommitCredentialRead()
    checkNewerPublicationProtectsWithdrawals()
    checkNewerCheckSurvivesEarlierCommit()
    checkWithdrawalRevalidationIsAtomic()
    checkCachedRecheckRestoresRemovedBadge()
    checkCredentialMismatchPlanningIsInconclusive()
    checkWorkerNotifiesForegroundAppliedPublication()
}
'''.replace("// REPOSITORY", repository).replace("// HELPERS", helpers).replace("// MANUAL", manual)
fixture = fixture.replace("// REQUEST POLICY", request_policy).replace("// VERSION POLICY", version_policy)
fixture = fixture.replace("// DOWNLOAD TYPES", download_types).replace("// DOWNLOAD METHODS", download_methods)
fixture = fixture.replace("// BADGE CLEANUP", badge_cleanup).replace("// DOWNLOAD ATTEMPT", download_attempt)

(ROOT / "build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="bundle-notification-", dir=ROOT / "build") as directory:
    main = Path(directory) / "Main.kt"
    main.write_text(fixture, encoding="utf-8")
    classes = Path(directory) / "classes"
    subprocess.run([JAVA, "-cp", cp(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
                    "-no-reflect", "-jvm-target", "17", "-classpath", cp(deps), "-d", classes, main], check=True, timeout=120)
    subprocess.run([JAVA, "-cp", cp([classes] + deps), "MainKt"], check=True, timeout=30)
