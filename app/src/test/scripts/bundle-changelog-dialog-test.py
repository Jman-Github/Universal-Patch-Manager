"""Replay the dialog's keyed effects and content selection with an offline repository."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
seed = Path(__file__).with_name("bundle-ui-issues-test.py")
namespace = {"__file__": str(seed)}
exec(seed.read_text(encoding="utf-8").split('(ROOT / "build").mkdir')[0], namespace)
compiler, deps, java, cp = (namespace[k] for k in ("compiler", "deps", "JAVA", "cp"))
dialog = (ROOT / "app/src/main/java/app/universal/patch/manager/ui/component/bundle/BundleChangelogDialog.kt").read_text(encoding="utf-8")

code = r'''
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import io.ktor.http.Url
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.domain.bundles.legacyDiscoveryEndpoint
import app.universal.patch.manager.domain.bundles.discoveryRegistryMigration
import app.universal.patch.manager.domain.bundles.discoveryManifestEndpoint
import app.universal.patch.manager.domain.bundles.isDiscoveryV3Path
import app.universal.patch.manager.domain.bundles.registryBundleIconSource
import app.universal.patch.manager.domain.bundles.registryBundleQuery
import app.universal.patch.manager.domain.bundles.numericDiscoverySource
import app.universal.patch.manager.domain.bundles.sameDiscoveryRepository
import kotlinx.serialization.*
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KProperty
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.*

data class AppliedChangelogSource(val source: Dialog, val appliedVersion: String? = "1")
fun List<AppliedChangelogSource>.changelogPages(pending: Set<Int>) = map { it.source }
class GitLabCredentialReadException : Exception()
data class AppChangelogSubject(val name: String)
data class ReVancedAsset(val version: String, val description: String, val downloadUrl: String = "", val pageUrl: String? = null,
    val gitLabAssetKey: String? = null, val gitLabNotesGeneration: String? = null)
class NoAvailableBundleException : Exception()
data class GitHubRelease(val tagName: String, val body: String?, val prerelease: Boolean = false,
    val draft: Boolean = false, val publishedAt: String? = null, val createdAt: String? = null)
class UpmAPI(val lookup: suspend (String, String) -> GitHubRelease) {
    suspend fun getRepositoryReleaseByTag(repo: String, tag: String) = Result.success(lookup(repo, tag))
}
// RELEASE MODELS
enum class RepositoryBundleReleaseChannel { RELEASE, PRERELEASE, LATEST }
class JsonPatchBundle(val selectedVersion: ReVancedAsset?) : Dialog() {
    val useSpecificVersion = true
    val useLatest = false
    val usePrereleases = false
}
// STORE
@Serializable
data class PatchBundleChangelogEntry(val version: String, val description: String,
    val publishedAtMillis: Long? = version.toLongOrNull(), val pageUrl: String? = null,
    val hasReleaseBody: Boolean = false, val gitLabNotesPublic: Boolean? = null) {
    companion object {
        fun fromAsset(asset: ReVancedAsset, hasReleaseBody: Boolean) =
            PatchBundleChangelogEntry(asset.version, asset.description, pageUrl = asset.pageUrl, hasReleaseBody = hasReleaseBody)
    }
}
fun compareBundleVersions(a: String, b: String): Int? = a.toIntOrNull()?.let { left -> b.toIntOrNull()?.let(left::compareTo) }
fun String.sanitizePatchChangelogMarkdown() = this
fun String.appChangelogMarkdown(subject: AppChangelogSubject) = if (this == subject.name) this else ""
// MERGE
// FILTER
// STATES

typealias PatchBundleSource = Dialog
typealias RemotePatchBundle = Dialog
class ExternalGraphqlPatchBundle(cache: ReleaseCache = ReleaseCache()) : Dialog(cache) {
    suspend fun latestDiscoveryRelease(refresh: Boolean): PatchBundleChangelogResult {
        val value = getLatestInfo(releaseCredentialGeneration(), refresh)
        return PatchBundleChangelogResult(value, provisional = hasProvisionalSummary(value), discoveryOrigin = changelogOrigin())
            .also { if (!refresh) afterProduction() }
    }
    private val directory = File("build")
    var forgeLookup: () -> Unit = {}
    internal suspend fun getDiscoveryHistory(limit: Int): FetchedHistory? {
        val rows = getHistoricalChangelogEntries(limit)
        if (discardHistory) return null
        return FetchedHistory(historicalInfoCacheIdentity(), rows)
    }
    private fun resolveHistorySource(source: EndpointMetadata) = forgeLookup()
    // FORGE LOOKUP
    // HISTORY LOOKUP
    override suspend fun historicalInfoCacheIdentity(): String {
        // DISCOVERY
    }
}
data class NumericDiscoveryMigration(val uid: Int, val legacyEndpoint: String, val registryEndpoint: String)
data class Metadata(val ownerName: String? = null, val repoName: String? = null,
    val isPrerelease: Boolean? = null, val bundleId: Int = 42, val resolvedFromLookup: Boolean = true,
    val sourceUrl: String? = "https://github.com/owner/repo", val pendingDiscoveryEndpoint: String? = null,
    val numericMigration: NumericDiscoveryMigration? = null, val apiHost: String? = null)
typealias ExternalBundleMetadata = Metadata
object RepositoryBundleSettingsStore {
    const val FILE_NAME = "repository_bundle_settings.json"
    private val values = mutableMapOf<String, RepositoryBundleSettings>()
    fun read(directory: File): RepositoryBundleSettings = values[directory.absolutePath] ?: RepositoryBundleSettings()
    fun write(directory: File, value: RepositoryBundleSettings) {
        values[directory.absolutePath] = value
        directory.resolve(FILE_NAME).writeText("settings")
    }
    fun clear(directory: File) {
        values.remove(directory.absolutePath)
        directory.resolve(FILE_NAME).delete()
    }
}
object ExternalBundleMetadataStore {
    const val FILE_NAME = "external_bundle.json"
    private val values = mutableMapOf<String, Metadata>()
    fun read(directory: File): Metadata? = values[directory.absolutePath]
    fun write(directory: File, value: Metadata) {
        values[directory.absolutePath] = value
        directory.resolve(FILE_NAME).writeText("sidecar")
    }
    fun clear(directory: File) {
        values.remove(directory.absolutePath)
        directory.resolve(FILE_NAME).delete()
    }
}
data class RepositoryBundleSettings(val useSpecificVersion: Boolean = false,
    val useLatest: Boolean = false, val usePrereleases: Boolean = false)
typealias EndpointMetadata = Endpoint
class Endpoint(val owner: String? = null, val repo: String? = null, val hasExplicitChannel: Boolean = false,
    val prerelease: Boolean? = null, val sourceUrl: String? = null)
object PreferencesManager { const val MIN_BUNDLE_CHANGELOG_HISTORY_LIMIT = 1 }
class Limit(var value: Int) { fun get() = value }

class ReleaseCache {
    internal val entries = mutableMapOf<String, CachedChangelog>()
    internal val history = mutableMapOf<String, CachedChangelogHistory>()
    val mutex = Mutex()
}
open class Dialog(val cache: ReleaseCache = ReleaseCache()) {
    val uid = 1
    var endpoint = "example"
    protected val ambiguousRegistrySelection get() = registryBundleQuery(endpoint)?.ambiguous == true
    val createdAt = 1L
    var updatedAt = 2L
    val importBaseline: JsonPatchBundle? = null
    var installedVersionSignature = "2"
    var discardHistory = false
    var liveSource: Dialog = this
    var account = 1
    var identity = "original"
    val supportsHistoricalChangelog = true
    var asset = ReVancedAsset("3", "Latest")
    var hasReleaseBody = true
    val failure = Exception("offline")
    var online = false
    var syncFails = true
    var changeIdentity = false
    var fetches = 0
    var reads = 0
    var syncs = 0
    var metadata = Metadata()
    fun parseEndpointMetadata() = Endpoint()
    open suspend fun historicalInfoCacheIdentity() = identity
    suspend fun changelogHistoryIdentity() = historicalInfoCacheIdentity()
    var cachedLatest = false
    var switchOnLatest = false
    suspend fun fetchAvailableUpdateInfo() = asset
    private suspend fun pinNotes(forAvailableUpdate: Boolean): PatchBundleChangelogResult {
        // PIN LOOKUP
    }
    var byTag: UpmAPI? = null
    var afterLatest: suspend () -> Unit = {}
    var afterSync: suspend () -> Unit = {}
    private suspend fun discoveryNotes(forAvailableUpdate: Boolean): PatchBundleChangelogResult {
        // BY TAG
    }
    suspend fun fetchLatestChangelog(forAvailableUpdate: Boolean): PatchBundleChangelogResult {
        fetches++
        if (this is JsonPatchBundle && byTag == null) return pinNotes(forAvailableUpdate)
        if (!online) throw failure
        if (this is ExternalGraphqlPatchBundle && !cachedLatest) metadata = Metadata("owner", "repo", false)
        if (switchOnLatest) identity = "replacement"
        if (byTag != null) return discoveryNotes(forAvailableUpdate).also { afterLatest() }
        if (this is ExternalGraphqlPatchBundle) {
            val result = pinNotes(forAvailableUpdate)
            return result.copy(hasReleaseBody = hasReleaseBody && !result.provisional && changelogOrigin().forge == "github.com")
        }
        return PatchBundleChangelogResult(asset, hasReleaseBody)
    }
    private val CHANGELOG_CACHE_TTL = 600000L
    private val changelogCache = cache.entries
    private val pendingChangelogs = mutableMapOf<String, MutableList<Any>>()
    val publishedReleases = mutableMapOf<String, PublishedRelease>()
    open suspend fun latestInfoCacheIdentity() = endpoint
    fun releaseCredentialGeneration() = identity
    fun checkReleaseCredential(generation: String) = check(generation == identity)
    var afterProduction: suspend () -> Unit = {}
    var providerCalls = 0
    fun getLatestInfo(generation: String, refresh: Boolean): ReVancedAsset {
        providerCalls++
        if (refresh) metadata = metadata.copy(resolvedFromLookup = true)
        return asset
    }
    // RELEASE CACHE
    // PIN HELPER
    var duringHistory: (suspend () -> Unit)? = null
    var fetched = emptyList<PatchBundleChangelogEntry>()
    var requested = 0
    var resolveHistory = true
    private val changelogHistoryCacheMutex = cache.mutex
    private val changelogHistoryCache = cache.history
    // HISTORY CACHE
    suspend fun fetchHistoricalChangelogEntries(limit: Int) = if (this is ExternalGraphqlPatchBundle) {
        cachedHistory(limit)
    } else getHistoricalChangelogEntries(limit)
    suspend fun getHistoricalChangelogEntries(limit: Int): List<PatchBundleChangelogEntry> {
        syncs++
        duringHistory?.invoke()
        if (this is JsonPatchBundle) {
            // JSON HISTORY LOOKUP
        }
        if (this is ExternalGraphqlPatchBundle && cachedLatest && resolveHistory) metadata = metadata.copy(ownerName = "owner", repoName = "repo")
        requested = limit
        if (changeIdentity) identity = "replacement"
        if (syncFails) throw failure
        return fetched.take(limit)
    }
    val asRemoteOrNull: Dialog? get() = this
    // REVISIONS
    fun signalDiskChange() = notifyChangelogChanged(uid)
    val changelogHistoryMutex = Mutex()
    val prefs get() = this
    val bundleChangelogStorageLimit = Limit(20)
    val bundleChangelogFetchLimit = Limit(20)
    var disk = listOf(PatchBundleChangelogEntry("4", "Cached"), PatchBundleChangelogEntry("2", "Cached"))
    var diskKey: String? = "original"
    var failWrite = false
    var writes = 0
    val other by lazy { Dialog() }
    internal var store: BundleChangelogStore? = null
    fun filteredEntries(key: String?, entries: List<PatchBundleChangelogEntry>) =
        store?.filteredEntries(key, entries) ?: entries
    fun changelogStore(uid: Int) = if (uid == this.uid) this else other
    fun read(key: String?): List<PatchBundleChangelogEntry> {
        reads++
        if (!online && changeIdentity) identity = "replacement"
        return store?.read(key) ?: if (diskKey == key) disk else emptyList()
    }
    fun restore(key: String?, entries: List<PatchBundleChangelogEntry>, limit: Int) =
        checkNotNull(store).restore(key, entries, limit)
    fun write(key: String?, entries: List<PatchBundleChangelogEntry>, importedVersion: String? = null) {
        writes++
        if (failWrite) return
        store?.write(key, entries, importedVersion)
        diskKey = key
        disk = entries
    }

    data class Download(val changelogAsset: ReVancedAsset?)

    fun hydrateBeforeUpdate(candidate: Dialog?): Int {
        val selectionOverrides = if (candidate == null) emptyMap() else mapOf(uid to candidate)
        val allowUnsafeNetwork = false
        fun isTarget(source: Dialog) = source.uid == uid
        var activeRelease = 1
        // An installed Discovery bundle without icons can hydrate a newer active release.
        fun migrateLegacyDiscoveryEndpoints(allow: Boolean, predicate: (Dialog) -> Boolean) {
            if (predicate(liveSource)) activeRelease++
        }
        // SELECTION HYDRATION
        return activeRelease
    }

    suspend fun changeChannel(candidate: Dialog, fail: Boolean, replace: Boolean = false) {
        val selectionOverrides = mapOf(uid to candidate)
        val keepDownloadedRelease = false
        // SELECTION HISTORY
        val results = linkedMapOf<Dialog, Download>()
        val bundle = candidate
        val historyIdentity = runCatching { bundle.changelogHistoryIdentity() }.getOrNull()
        val result = Download(bundle.asset)
        // SELECTION DOWNLOAD
        check(writes == 0) { "Published before commit" }
        if (fail) return
        val updated = results
        liveSource = if (replace) this else candidate
        // SELECTION COMMIT
    }
    // REPOSITORY

    // Retain each slot until its keys change. Run effects after each render, then render again.
    private var slot = 0
    private val slots = mutableMapOf<Int, Pair<List<Any?>, Any?>>()
    private val pending = mutableListOf<suspend () -> Unit>()
    private class State<T>(var value: T)
    private operator fun <T> State<T>.getValue(owner: Any?, key: KProperty<*>) = value
    private operator fun <T> State<T>.setValue(owner: Any?, key: KProperty<*>, next: T) { value = next }
    private fun <T> StateFlow<T>.collectAsStateWithLifecycle() = State(value)
    private fun <T> mutableStateOf(value: T) = State(value)
    @Suppress("UNCHECKED_CAST")
    private fun <T> remember(vararg keys: Any?, init: () -> T): T {
        val index = slot++
        if (slots[index]?.first != keys.toList()) slots[index] = keys.toList() to init()
        return slots.getValue(index).second as T
    }
    private fun LaunchedEffect(vararg keys: Any?, effect: suspend () -> Unit) {
        remember(*keys) { pending.add(effect) }
    }
    var showingHistory = false
    var pages = emptyList<String?>()
    var notes = emptyList<String>()
    var warning: Throwable? = null
    var retry: (() -> Unit)? = null
    private fun BundleChangelogLoading(paddingValues: Unit) {}
    private fun BundleChangelogError(paddingValues: Unit, error: Throwable, onRetry: () -> Unit) {
        warning = error
        retry = onRetry
    }
    private fun BundleChangelogHistoryContent(paddingValues: Unit, entries: List<PatchBundleChangelogEntry>,
        refreshing: Boolean, error: Throwable?, onRetry: (() -> Unit)?) {
        showingHistory = true
        pages = entries.map { it.pageUrl }
        notes = entries.map { it.description }
        warning = error
        retry = onRetry
    }
    private fun BundleChangelogContent(paddingValues: Unit, asset: ReVancedAsset, subject: AppChangelogSubject?,
        error: Throwable? = null, onRetry: (() -> Unit)? = null) {
        showingHistory = false
        pages = listOf(asset.pageUrl)
        notes = listOf(asset.description)
        warning = error
        retry = onRetry
    }
    private fun SideEffect(effect: () -> Unit) = effect()
    data class Update(val notificationIdentity: String)
    val manualUpdateInfo = MutableStateFlow(emptyMap<Int, Update>())
    var manifestVersion = "2"
    var mounted = false
    private var selection: Dialog? = this
    fun dismiss() = run /* DISMISS */
    fun reload(loading: Boolean, live: List<Dialog> = listOf(this)) {
        val patchBundleRepository = object {
            val sources = flowOf(live)
            val allBundlesInfoFlow = flowOf(mapOf(uid to "2"))
            val reloadInProgress = flowOf(loading)
        }
        val bundleState = runBlocking { /* COMBINE */.first() }
        // BUNDLE STATE
        val unavailable = /* DETAILS GUARD */
        check(unavailable == loading && bundleInfo.isEmpty() == loading)
        details(if (unavailable) null else "Cached", bundleSources)
    }
    private fun action(applied: List<AppliedChangelogSource>?, bundleSources: List<Dialog>, label: String) {
        val repository = this
        val retained = selection
        // ACTION
        mounted = true
        render(label, /* DETAILS LOADING */ appliedVersion = page.appliedVersion, src = selected,
            /* UPDATE IDENTITY */ forAvailableUpdate = selected.uid in pending)
    }
    fun details(label: String?, sources: List<Dialog> = listOf(this)) {
        // Keep the action's slots separate. Returning before the dialog disposes its effects.
        slot = -100
        mounted = false
        notes = emptyList()
        warning = null
        retry = null
        action(label?.let { listOf(AppliedChangelogSource(sources.single())) }, sources, label ?: "Cached")
        if (!mounted) slots.keys.removeAll { it >= 0 }
    }
    fun render(label: String?, forAvailableUpdate: Boolean = false, detailsLoading: Boolean = false,
        availableUpdateIdentity: String? = null,
        appliedVersion: String? = if (label == null) null else "1", src: Dialog = this): Unit = runBlocking {
        val subject = label?.let(::AppChangelogSubject)
        val installedBundleVersion = if (detailsLoading) null else manifestVersion
        val bundleRepo = this@Dialog
        val paddingValues = Unit
        repeat(8) {
            slot = 0
            notes = emptyList()
            warning = null
            retry = null
            // EFFECTS
            // CONTENT
            if (pending.isEmpty()) return@runBlocking
            pending.toList().also { pending.clear() }.forEach { it() }
        }
        error("effects did not settle")
    }
}

fun main(args: Array<String>) {
    var failures = 0
    fun case(name: String, test: Dialog.() -> Unit) {
        try {
            Dialog().test()
            println("PASS: $name")
        } catch (error: AssertionError) {
            failures++
            println("FAIL: $name ${error.message}")
        }
    }
    val saved = ReVancedAsset("3", "Saved", gitLabAssetKey = "release", gitLabNotesGeneration = "")
    for (mode in listOf("Saved", "Cached", "Update", "Generic", "Private", "Live")) case("pin$mode") {
        val pin = when (mode) {
            "Private" -> saved.copy(gitLabNotesGeneration = "private")
            "Live" -> saved.copy(downloadUrl = "https://example.invalid/file")
            else -> saved
        }
        JsonPatchBundle(pin).apply {
            online = true
            syncFails = false
            render(if (mode == "Generic") null else mode, forAvailableUpdate = mode == "Update")
            val renew = mode == "Private" || mode == "Live"
            val expected = when (mode) {
                "Cached" -> "Cached"
                "Saved", "Generic" -> "Saved"
                else -> "Latest"
            }
            assert(notes == listOf(expected) && warning == null && fetches == 1) { "notes=$notes" }
            assert(providerCalls == (if (renew) 1 else 0) && publishedReleases.isNotEmpty() == renew) {
                "provider=$providerCalls publications=${publishedReleases.size} history=$syncs"
            }
            // An install after viewing notes must reach the provider, not a redacted cache entry.
            assert(runBlocking { fetchLatestReleaseInfo() } == asset && providerCalls == 1)
        }
    }
    case("pinGenericHistoryStillSyncs") {
        JsonPatchBundle(saved).apply {
            online = true
            syncFails = false
            fetched = listOf(PatchBundleChangelogEntry("2", "Fetched"))
            val rows = runBlocking { synchronizeChangelogHistory(this@apply) }
            assert(rows.any { it.description == "Fetched" } && providerCalls == 1 && syncs == 1)
        }
    }
    case("pinChangedCredential") {
        JsonPatchBundle(saved).apply {
            changeIdentity = true
            render("Cached")
            assert(notes.isEmpty() && warning is GitLabCredentialReadException)
            assert(writes == 0 && providerCalls == 0 && publishedReleases.isEmpty())
        }
    }
    for (mode in listOf("Resolve", "Failure", "Stable")) case("pendingDiscovery$mode") {
        ExternalGraphqlPatchBundle().apply {
            online = true
            cachedLatest = true
            syncFails = mode == "Failure"
            if (mode == "Stable") metadata = Metadata("owner", "repo")
            diskKey = runBlocking { changelogHistoryIdentity() }
            val pending = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            duringHistory = { pending.complete(Unit); resume.await() }
            val preview = runBlocking {
                val job = launch { render("Cached") }
                withTimeout(5000) { pending.await() }
                render("Cached")
                val shown = notes
                resume.complete(Unit)
                job.join()
                shown
            }
            val expected = if (mode == "Stable") "Cached" else "Latest"
            assert(notes == listOf(expected) && syncs == 1 && fetches == 1)
            assert(warning === if (syncFails) failure else null)
            assert(preview == listOf(expected)) { "pending=$preview final=$notes" }
        }
    }
    for ((form, page) in mapOf(
        "Root" to "https://github.com/mirror/files",
        "Raw" to "https://raw.githubusercontent.com/mirror/files/main/info.json",
        "Api" to "https://api.github.com/repos/mirror/files/releases/latest",
        "Genuine" to "https://github.com/Owner/Repo"
    )) case("registrySameTag$form") {
        val directory = File(args.single(), "sameTag$form").apply { mkdirs() }
        JsonPatchBundle(null).apply {
            val publisher = "https://github.com/owner/repo"
            val registry = app.universal.patch.manager.network.api.ExternalBundlesEndpoints
            endpoint = requireNotNull(registry.latestBundleUrl(registry.REGISTRY_HOST, publisher, false))
            identity = "$endpoint|history|channel=RELEASE"
            store = BundleChangelogStore(directory)
            val previous = PatchBundleChangelogEntry("3", "Release body", pageUrl = page, hasReleaseBody = true)
            val older = PatchBundleChangelogEntry("2", "Older")
            write(identity, listOf(previous, older))
            val latest = ReVancedAsset("3", "Registry", pageUrl = publisher)
            runBlocking { recordChangelog(this@apply, latest, identity) }
            val expected = if (form == "Genuine") previous else PatchBundleChangelogEntry.fromAsset(latest, false)
            val reopened = BundleChangelogStore(directory).read(identity)
            if (reopened != listOf(expected, older)) throw AssertionError("same-tag refresh: $reopened")
        }
    }
    case("discoveryHydratesOnlyOutsideChannelChange") {
        assert(hydrateBeforeUpdate(null) == 2) { "Regular refresh did not hydrate missing icons" }
        assert(hydrateBeforeUpdate(ExternalGraphqlPatchBundle()) == 1) { "Active refresh invalidated the candidate" }
    }
    for (pre in listOf(true, false)) for (replace in listOf(true, false)) {
        case("channelCommitFromPre${pre}Replaced$replace") {
            val directory = File(args.single(), "channel$pre$replace").apply { mkdirs() }
            store = BundleChangelogStore(directory)
            fun key(beta: Boolean) = "https://example.org/bundle.json|history|channel=" +
                if (beta) "PRERELEASE" else "RELEASE"
            identity = key(pre)
            val old = listOf(PatchBundleChangelogEntry("2", "Previous"))
            store!!.write(identity, old)
            val candidate = JsonPatchBundle(null).also {
                it.identity = key(!pre)
                it.asset = ReVancedAsset("3", "Downloaded")
            }
            fun reopen(key: String) = BundleChangelogStore(directory).read(key)
            runBlocking {
                changeChannel(candidate, fail = true)
                assert(reopen(identity) == old && reopen(candidate.identity).isEmpty())
                changeChannel(candidate, fail = false, replace = replace)
                if (replace) assert(reopen(identity) == old && writes == 0)
                else {
                    recordChangelog(this@case, ReVancedAsset("4", "Late"), identity)
                    assert(reopen(candidate.identity).map { it.description } == listOf("Downloaded"))
                    assert(writes == 1)
                }
            }
        }
    }
    for (mode in listOf("Endpoint", "Channel", "Account", "Equivalent")) {
        for (late in listOf(false, true)) case("jsonReplacement${mode}Late$late") {
            val directory = File(args.single(), "jsonReplacement$mode$late").apply { mkdirs() }
            JsonPatchBundle(null).apply {
                endpoint = "https://example.org/old"
                identity = "$endpoint|history|channel=RELEASE"
                online = true
                syncFails = false
                store = BundleChangelogStore(directory)
                fetched = listOf(PatchBundleChangelogEntry("5", "JSON"))
                val pending = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                duringHistory = { pending.complete(Unit); resume.await() }
                runBlocking {
                    val sync = async { synchronizeChangelogHistory(this@apply, includeFetched = true) }
                    try {
                        withTimeout(5000) { pending.await() }
                        if (!late) {
                            resume.complete(Unit)
                            assert(sync.await().containsAll(fetched))
                            assert(BundleChangelogStore(directory).read(identity).containsAll(fetched))
                        }
                        val next = JsonPatchBundle(null).also {
                            it.endpoint = if (mode == "Endpoint") "https://example.org/new" else endpoint
                            it.identity = "${it.endpoint}|history|channel=" + when (mode) {
                                "Channel" -> "PRERELEASE"
                                "Account" -> "RELEASE|credential=new"
                                else -> "RELEASE"
                            }
                        }
                        liveSource = next
                        val rows = listOf(PatchBundleChangelogEntry("9", "Replacement"))
                        assert(restoreChangelogHistory(next, rows))
                        resume.complete(Unit)
                        val displayed = sync.await()
                        fun reopen() = BundleChangelogStore(directory).read(next.identity)
                        val equivalent = mode == "Equivalent"
                        if (late) assert(displayed.containsAll(fetched) == equivalent) { "Stale result $displayed" }
                        assert(reopen() == if (late && equivalent) rows + fetched else rows) { "Lost rows ${reopen()}" }
                        assert(restoreChangelogHistory(this@apply, fetched) == equivalent) { "Late restore" }
                        assert(reopen() == if (equivalent) fetched else rows)
                    } finally {
                        resume.complete(Unit)
                    }
                }
            }
        }
    }
    for (late in listOf(false, true)) case("jsonHydrationLate$late") {
        val directory = File(args.single(), "jsonHydrationLate$late").apply { mkdirs() }
        JsonPatchBundle(null).apply {
            endpoint = "https://example.org/api/v3/bundle?source_url=https%3A%2F%2Fgitlab.com%2Fowner%2Frepo"
            identity = "$endpoint|history|channel=RELEASE"
            online = true
            syncFails = false
            store = BundleChangelogStore(directory)
            fetched = listOf(PatchBundleChangelogEntry("5", "JSON"))
            val pending = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            duringHistory = { pending.complete(Unit); resume.await() }
            runBlocking {
                val sync = async { synchronizeChangelogHistory(this@apply, includeFetched = true) }
                try {
                    withTimeout(5000) { pending.await() }
                    if (!late) {
                        resume.complete(Unit)
                        assert(sync.await().containsAll(fetched))
                        assert(BundleChangelogStore(directory).read(identity).containsAll(fetched))
                    }
                    val hydrated = ExternalGraphqlPatchBundle().also {
                        it.endpoint = endpoint
                        it.metadata = Metadata("owner", "repo", sourceUrl = "https://gitlab.com/owner/repo")
                    }
                    liveSource = hydrated
                    val rows = listOf(PatchBundleChangelogEntry("9", "Discovery"))
                    assert(restoreChangelogHistory(hydrated, rows))
                    resume.complete(Unit)
                    val displayed = sync.await()
                    val reopened = BundleChangelogStore(directory).read(hydrated.changelogHistoryIdentity())
                    assert(reopened == rows) { "Lost Discovery notes: $reopened" }
                    if (late) assert(displayed.isEmpty())
                } finally {
                    resume.complete(Unit)
                }
            }
        }
    }
    for (mode in listOf("Late", "Early", "Equivalent", "Restore")) {
        case("publisher$mode") {
            val directory = File(args.single(), "publisher$mode").apply { mkdirs() }
            ExternalGraphqlPatchBundle().apply {
                endpoint = "https://example.org/api/v1/bundle/42"
                metadata = Metadata("owner", "repo")
                online = true
                cachedLatest = true
                syncFails = false
                store = BundleChangelogStore(directory)
                fetched = listOf(PatchBundleChangelogEntry("5", "Fetched"))
                val pending = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                duringHistory = { pending.complete(Unit); resume.await() }
                runBlocking {
                    val sync = async { synchronizeChangelogHistory(this@apply) }
                    withTimeout(5000) { pending.await() }
                    try {
                        if (mode == "Early") {
                            resume.complete(Unit)
                            assert(sync.await().any { it.description == "Fetched" })
                        }
                        val rebuilt = ExternalGraphqlPatchBundle().also {
                            it.endpoint = endpoint
                            it.metadata = if (mode == "Equivalent") metadata
                                else metadata.copy(sourceUrl = "https://gitlab.com/owner/repo")
                        }
                        liveSource = rebuilt
                        val rows = listOf(PatchBundleChangelogEntry("9", "New"))
                        assert(restoreChangelogHistory(rebuilt, rows))
                        if (mode == "Restore") assert(!restoreChangelogHistory(this@apply, fetched))
                        resume.complete(Unit)
                        val displayed = sync.await()
                        val reopened = BundleChangelogStore(directory).read(rebuilt.changelogHistoryIdentity())
                        assert(reopened.containsAll(rows)) { "Lost current history: $reopened" }
                        if (mode == "Equivalent") assert(reopened.containsAll(fetched))
                        else if (mode != "Early") assert(displayed.isEmpty())
                    } finally {
                        resume.complete(Unit)
                    }
                }
            }
        }
    }
    for (late in listOf(false, true)) for (newWrite in listOf(false, true)) {
        case("migrationLate${late}NewWrite$newWrite") {
            ExternalGraphqlPatchBundle().apply {
                metadata = Metadata("owner", "repo")
                online = true
                syncFails = false
                fetched = listOf(PatchBundleChangelogEntry("5", "Fetched"))
                val pending = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                duringHistory = { pending.complete(Unit); resume.await() }
                runBlocking {
                    diskKey = changelogHistoryIdentity()
                    val sync = async { synchronizeChangelogHistory(this@apply) }
                    withTimeout(5000) { pending.await() }
                    if (!late) {
                        resume.complete(Unit)
                        assert(sync.await().any { it.description == "Fetched" })
                    }
                    liveSource = ExternalGraphqlPatchBundle().also {
                        it.endpoint = "registry"
                        it.metadata = metadata
                    }
                    diskKey = liveSource.changelogHistoryIdentity()
                    if (newWrite) disk = disk + PatchBundleChangelogEntry("9", "New")
                    val expected = diskKey to disk
                    resume.complete(Unit)
                    if (late) assert(sync.await().isEmpty())
                    assert(expected == (diskKey to disk))
                }
            }
        }
    }
    case("provisionalEncodedByTag") {
        ExternalGraphqlPatchBundle().apply {
            online = true
            cachedLatest = true
            val github = "https://github.com/owner/repo"
            metadata = Metadata("owner", "repo", isPrerelease = false, resolvedFromLookup = false)
            asset = ReVancedAsset("dev/a+b%#", "Summary", pageUrl = github)
            byTag = UpmAPI { repo, tag ->
                check(repo == github && tag == asset.version)
                GitHubRelease(tag, "Body")
            }
            runBlocking {
                check(fetchLatestChangelogAsset().provisional)
                val release = fetchLatestChangelog(false)
                check(release.hasReleaseBody && release.asset.description == "Body")
                if (release.asset.pageUrl != "$github/releases/tag/dev%2Fa%2Bb%25%23") {
                    throw AssertionError("Wrong provisional release page: ${release.asset.pageUrl}")
                }
            }
        }
    }
    for ((label, route) in listOf(
        "V1" to "api/v1/bundle", "V2" to "API/V2/BUNDLE", "Ordinary" to "api/v1/bundles"
    )) case("namedJsonRequest$label") {
        JsonPatchBundle(null).apply {
            endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/$route/Example/Patches"
            val mirror = "https://github.com/mirror/files"
            val publisher = if (label == "Ordinary") mirror else "https://github.com/example/patches"
            asset = ReVancedAsset("3", "Summary", "$mirror/releases/download/3/test.rvp", "$mirror/releases/tag/3")
            online = true
            val requests = mutableListOf<Pair<String, String>>()
            byTag = UpmAPI { repo, tag ->
                requests += repo to tag
                GitHubRelease(tag, "Body")
            }
            val result = runBlocking { fetchLatestChangelog(false) }
            if (requests != listOf(publisher to "3") || result.asset.description != "Body") {
                throw AssertionError("Wrong tag lookup: $requests")
            }
        }
    }
    for (reply in listOf("verified", "draft", "mismatch")) case("catalogReleaseBody_$reply") {
        val directory = File(args.single(), "catalogReleaseBody_$reply").apply { mkdirs() }
        JsonPatchBundle(null).apply {
            val github = "https://github.com/owner/repo"
            val version = "dev/a+b%#?"
            endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v2/bundle/owner/repo/latest?channel=stable"
            identity = "$endpoint|history|channel=RELEASE"
            online = true
            syncFails = false
            store = BundleChangelogStore(directory)
            asset = ReVancedAsset(version, "Summary", pageUrl = github)
            byTag = UpmAPI { repo, tag ->
                check(repo == github && tag == version)
                GitHubRelease(if (reply == "mismatch") "other" else tag, "Body", draft = reply == "draft")
            }
            render(null)
            val key = runBlocking { changelogHistoryIdentity() }
            val saved = BundleChangelogStore(directory).read(key).singleOrNull()
                ?: throw AssertionError("Missing body: $notes, $warning, $disk")
            if (reply != "verified") {
                if (saved.hasReleaseBody || saved.description != "Summary") throw AssertionError("Unverified body: $saved")
                return@apply
            }
            check(saved.hasReleaseBody && saved.description == "Body")
            syncFails = true
            for (page in listOf(github, "https://mirror.example/notes", "https://github.com/mirror/files")) {
                asset = asset.copy(pageUrl = page)
                val before = syncs
                val failed = runBlocking { runCatching { synchronizeChangelogHistory(this@apply) } }
                check(failed.exceptionOrNull() === failure && syncs == before + 1)
                val reopened = BundleChangelogStore(directory).read(key)
                if (reopened != listOf(saved)) throw AssertionError("Summary replaced the verified tag page: $reopened")
                check(reopened.verifiedGitHubHistory(github) == listOf(saved))
            }
            val old = saved.copy(pageUrl = github)
            if (listOf(saved, old).verifiedGitHubHistory(github) != listOf(saved)) {
                throw AssertionError("Lost verified release: $saved")
            }
            asset = asset.copy(pageUrl = github)
            syncFails = false
            fetched = listOf(GitHubRelease(version, "History").toChangelogEntry(github))
            runBlocking { synchronizeChangelogHistory(this@apply, includeFetched = true) }
            val history = BundleChangelogStore(directory).read(key)
            check(history.single().description == "History")
            if (history.verifiedGitHubHistory(github) != listOf(saved.copy(description = "History"))) {
                throw AssertionError("History lost the verified release page: $history")
            }
        }
    }
    val registryV3 = "api/v3/bundle?source_url=https%3A%2F%2Fgithub.com%2Fowner%2Frepo"
    val namedRoutes = mapOf(
        "registryPreview" to "$registryV3&channel=prerelease",
        "registryStable" to "$registryV3&channel=stable",
        "registryAny" to "$registryV3&channel=any",
        "unversionedV3" to "api/v3/bundle?source_url=https://github.com/owner/repo&channel=prerelease",
        "pinnedExtrasV3" to "api/v3/bundle?source_url=https://github.com/owner/repo&version=3&channel=release&x=a&x=b",
        "v1DefaultExtras" to "api/v1/bundle/owner/repo/latest?x=a&x=b",
        "shortPreview" to "api/v2/bundle/owner/repo?channel=prerelease",
        "mixedStable" to "API/V1/BUNDLE/owner/repo/latest?prerelease=FALSE",
        "shortAny" to "Api/V2/Bundle/owner/repo?channel=any",
        "duplicate" to "api/v2/bundle/owner/repo?channel=stable&channel=dev"
    )
    val channels = listOf("stable", "prerelease", "latest", "unknown", "ordinary") + namedRoutes.keys
    for (channel in channels) for (returned in listOf(false, true)) {
        val name = "jsonByTag_${channel}_$returned"
        case(name) {
            val directory = File(args.single(), name).apply { mkdirs() }
            JsonPatchBundle(null).apply {
                val github = "https://github.com/owner/repo"
                endpoint = when (channel) {
                    "ordinary" -> "https://example.org/manifest.json"
                    "registryPreview", "registryStable", "registryAny" ->
                        "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/${namedRoutes.getValue(channel)}"
                    in namedRoutes -> "https://${ExternalBundlesEndpoints.DEV_HOST}/${namedRoutes.getValue(channel)}"
                    else -> "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v2/bundle/owner/repo/latest?channel=$channel"
                }
                online = true
                syncFails = false
                store = BundleChangelogStore(directory)
                asset = ReVancedAsset("3", "Summary", pageUrl = github)
                var calls = 0
                byTag = UpmAPI { repo, tag ->
                    check(repo == github && tag == "3")
                    calls++
                    GitHubRelease(tag, "Body", prerelease = returned)
                }
                render(null)
                val key = runBlocking { changelogHistoryIdentity() }
                val saved = BundleChangelogStore(directory).read(key).single()
                val accept = when (channel) {
                    "stable", "registryStable", "mixedStable", "pinnedExtrasV3", "v1DefaultExtras" -> !returned
                    "prerelease", "registryPreview", "shortPreview", "unversionedV3" -> returned
                    else -> true
                }
                val expected = if (accept) "Body" else "Summary"
                if ((channel == "ordinary" || !accept) && saved.pageUrl != github) {
                    throw AssertionError("Unexpected tag page: $saved")
                }
                if (calls != 1 || notes != listOf(expected) || saved.description != expected || saved.hasReleaseBody != accept) {
                    throw AssertionError("calls=$calls notes=$notes saved=$saved")
                }
            }
        }
    }
    for (kind in listOf("graphql", "legacyV3")) for (reply in listOf("verified", "draft", "mismatch")) {
        val name = "${kind}ReleaseBody_$reply"
        case(name) {
            val directory = File(args.single(), name).apply { mkdirs() }
            val source = if (kind == "graphql") ExternalGraphqlPatchBundle() else JsonPatchBundle(null)
            source.apply {
                online = true
                cachedLatest = true
                syncFails = false
                store = BundleChangelogStore(directory)
                val github = "https://github.com/owner/repo"
                if (kind == "graphql") metadata = Metadata("owner", "repo", isPrerelease = false, sourceUrl = github)
                else {
                    endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v3/bundle" +
                        "?source_url=$github&version=latest&channel=stable&channel=dev"
                    identity = "$endpoint|history|channel=RELEASE"
                }
                asset = ReVancedAsset("3", "Summary", pageUrl = github)
                var calls = 0
                byTag = UpmAPI { repo, tag ->
                    check(repo == github && tag == "3")
                    calls++
                    GitHubRelease(if (reply == "mismatch") "other" else tag, "Body", draft = reply == "draft")
                }
                render(null)
                val key = runBlocking { changelogHistoryIdentity() }
                val saved = BundleChangelogStore(directory).read(key).single()
                val verified = reply == "verified"
                if (kind == "legacyV3" && saved.pageUrl != (if (verified) "$github/releases/tag/3" else github)) {
                    throw AssertionError("Unexpected tag page: $saved")
                }
                val expected = if (verified) "Body" else "Summary"
                if (calls != 1 || notes != listOf(expected) || saved.description != expected || saved.hasReleaseBody != verified) {
                    throw AssertionError("calls=$calls notes=$notes saved=$saved")
                }
            }
        }
    }
    for (selected in listOf(false, true, null)) for (returned in listOf(false, true)) {
        val name = "byTagChannel_${selected}_$returned"
        case(name) {
            val directory = File(args.single(), name).apply { mkdirs() }
            ExternalGraphqlPatchBundle().apply {
                online = true
                cachedLatest = true
                syncFails = false
                store = BundleChangelogStore(directory)
                val github = "https://github.com/owner/repo"
                metadata = Metadata("owner", "repo", isPrerelease = selected, sourceUrl = github)
                asset = ReVancedAsset("3", "Summary", pageUrl = github)
                var calls = 0
                byTag = UpmAPI { repo, tag ->
                    check(repo == github && tag == "3")
                    calls++
                    GitHubRelease(tag, "Body", prerelease = returned)
                }
                render(null)
                val key = runBlocking { changelogHistoryIdentity() }
                val saved = BundleChangelogStore(directory).read(key).single()
                val accept = selected == null || selected == returned
                val expected = if (accept) "Body" else "Summary"
                if (calls != 1 || notes != listOf(expected) || saved.description != expected || saved.hasReleaseBody != accept) {
                    throw AssertionError("calls=$calls notes=$notes saved=$saved")
                }
            }
        }
    }
    for (mode in listOf("Generic", "App")) {
        for (phase in listOf("Publisher", "Provider", "Returned", "Stable", "Resolved", "History", "Merged")) {
            if (mode == "Generic" && phase in listOf("History", "Merged")) continue
            case("byTag$mode$phase") {
                val directory = File(args.single(), "byTag$mode$phase").apply { mkdirs() }
                ExternalGraphqlPatchBundle().apply {
                    online = true
                    cachedLatest = true
                    syncFails = false
                    store = BundleChangelogStore(directory)
                    val github = "https://github.com/owner/repo"
                    val gitlab = "https://gitlab.com/owner/repo"
                    val resolved = Metadata("owner", "repo", sourceUrl = github)
                    metadata = if (phase == "Resolved") resolved.copy(repoName = null, pendingDiscoveryEndpoint = endpoint) else resolved
                    forgeLookup = { metadata = resolved }
                    asset = ReVancedAsset("3", "Summary", pageUrl = github)
                    suspend fun refresh() {
                        metadata = resolved.copy(sourceUrl = gitlab)
                        asset = ReVancedAsset("3", "Current", pageUrl = gitlab)
                        fetchLatestReleaseInfo(refresh = true)
                    }
                    if (phase == "Publisher") afterProduction = { refresh() }
                    var calls = 0
                    byTag = UpmAPI { repo, tag ->
                        assert(repo == github && tag == "3")
                        calls++
                        if (phase == "Provider") refresh()
                        GitHubRelease(tag, "Body")
                    }
                    afterLatest = { if (phase == "Returned" && fetches == 1) refresh() }
                    if (phase == "History") duringHistory = { refresh() }
                    if (phase == "Merged") {
                        fetched = listOf(PatchBundleChangelogEntry("3", "Body", pageUrl = github, hasReleaseBody = true))
                        afterSync = { refresh() }
                    }
                    render(if (mode == "Generic") null else "Body")
                    val key = runBlocking { changelogHistoryIdentity() }
                    val saved = BundleChangelogStore(directory).read(key)
                    val stable = phase == "Stable" || phase == "Resolved"
                    val expected = if (stable) "Body" else "Current"
                    assert(calls == (if (phase == "Publisher") 0 else 1) && notes == listOf(expected) && pages == listOf(if (stable) github else gitlab)) {
                        "calls=$calls notes=$notes pages=$pages saved=$saved"
                    }
                    assert(saved.none { it.description != expected || it.hasReleaseBody != stable }) { "saved=$saved" }
                    assert(saved.size == 1) { "saved=$saved" }
                    if (mode == "App") {
                        render("Unrelated")
                        assert(notes == listOf(expected))
                    }
                }
            }
        }
    }
    for (mode in listOf("Fetched", "Disk", "Stable", "Body")) case("numericHandoff$mode") {
        val directory = File(args.single(), "handoff$mode").apply { mkdirs() }
        val github = "https://github.com/owner/repo"
        val gitlab = "https://gitlab.com/owner/repo"
        val replace = mode == "Body"
        val switch = mode == "Fetched" || mode == "Disk"
        val warm = ExternalGraphqlPatchBundle().apply {
            metadata = if (replace) Metadata("other", "repo", sourceUrl = "https://github.com/other/repo")
                else Metadata("owner", "repo", sourceUrl = github)
            asset = ReVancedAsset("3", "Warm", pageUrl = metadata.sourceUrl)
            runBlocking { fetchLatestReleaseInfo() }
            assert(providerCalls == 1)
        }
        ExternalGraphqlPatchBundle(warm.cache).apply {
            online = true
            cachedLatest = true
            syncFails = false
            val resolved = Metadata("owner", "repo", sourceUrl = github)
            metadata = resolved
            val key = runBlocking { changelogHistoryIdentity() }
            val row = PatchBundleChangelogEntry("3", "Registry", pageUrl = github)
            discardHistory = mode == "Disk"
            store = BundleChangelogStore(directory).also { if (discardHistory) it.write(key, listOf(row)) }
            fetched = if (discardHistory) emptyList() else listOf(row)
            // The nameless reader starts with the cached publisher. History can then confirm a rename.
            metadata = Metadata(sourceUrl = warm.metadata.sourceUrl)
            if (replace) duringHistory = { metadata = resolved }
            asset = ReVancedAsset("3", "Summary", pageUrl = github)
            var tags = 0
            byTag = UpmAPI { repo, tag ->
                assert(repo == github && tag == "3")
                tags++
                GitHubRelease(tag, "Body")
            }
            var returned = 0
            afterSync = {
                returned++
                assert(metadata == resolved && BundleChangelogStore(directory).read(key) == listOf(row))
                if (switch) {
                    metadata = resolved.copy(sourceUrl = gitlab)
                    asset = ReVancedAsset("3", "Current", pageUrl = gitlab)
                    fetchLatestReleaseInfo(refresh = true)
                }
            }
            val expected = if (switch) "Current" else if (replace) "Body" else "Registry"
            render(if (switch) "Registry" else expected)
            val saved = BundleChangelogStore(directory).read(runBlocking { changelogHistoryIdentity() })
            assert(returned == 1 && syncs == 1 && tags == (if (replace) 1 else 0) &&
                fetches == (if (switch || replace) 2 else 1) && providerCalls == (if (switch || replace) 1 else 0)) {
                "returned=$returned syncs=$syncs tags=$tags fetches=$fetches provider=$providerCalls"
            }
            assert(notes == listOf(expected) && pages == listOf(if (switch) gitlab else github) &&
                saved.singleOrNull() == row.copy(description = expected, pageUrl = pages.single(), hasReleaseBody = replace)) {
                "notes=$notes pages=$pages saved=$saved"
            }
            render("Unrelated")
            assert(notes == listOf(expected) && syncs == 1)
        }
    }
    for (alias in listOf(false, true)) case(if (alias) "namelessWarmAlias" else "namelessWarmMove") {
        val warm = ExternalGraphqlPatchBundle().apply {
            metadata = Metadata(sourceUrl = "https://github.com/Owner/Repo.git")
            asset = ReVancedAsset("3", "Warm", pageUrl = metadata.sourceUrl)
            runBlocking { fetchLatestReleaseInfo() }
        }
        ExternalGraphqlPatchBundle(warm.cache).apply {
            metadata = Metadata(sourceUrl = if (alias) "https://github.com/owner/repo" else "https://github.com/owner/new")
            asset = ReVancedAsset("3", "Current", pageUrl = metadata.sourceUrl)
            val latest = runBlocking { fetchLatestChangelogAsset() }
            if (!latest.provisional || latest.asset !== (if (alias) warm.asset else asset)) throw AssertionError("Nameless publisher mismatch")
            check(providerCalls == (if (alias) 0 else 1))
        }
    }
    case("resolvedDiscoverySameTag") {
        val directory = File(args.single(), "sameTag").apply { mkdirs() }
        ExternalGraphqlPatchBundle().apply {
            store = BundleChangelogStore(directory)
            online = true
            cachedLatest = true
            syncFails = false
            asset = ReVancedAsset("3", "Mirror")
            fetched = listOf(PatchBundleChangelogEntry("3", "Real", hasReleaseBody = true))
            render("Real")
            val key = runBlocking { changelogHistoryIdentity() }
            val saved = BundleChangelogStore(directory).read(key)
            assert(notes == listOf("Real") && saved == fetched) { "notes=$notes saved=$saved" }
            render("Unrelated")
            assert(notes == listOf("Real") && syncs == 1) { "unfiltered=$notes" }
        }
    }
    for (mode in listOf("Generic", "App", "Sync", "Download")) case("authoritativeAfterPartial$mode") {
        val directory = File(args.single(), "partial$mode").apply { mkdirs() }
        val warm = ExternalGraphqlPatchBundle().apply {
            metadata = Metadata("owner", "repo")
            asset = ReVancedAsset("3", "Updated", pageUrl = metadata.sourceUrl)
            runBlocking { fetchLatestReleaseInfo(refresh = true) }
        }
        val key = runBlocking { warm.changelogHistoryIdentity() }
        val fresh = PatchBundleChangelogEntry.fromAsset(warm.asset, false)
        BundleChangelogStore(directory).write(key, listOf(fresh.copy(description = "Stale")))
        ExternalGraphqlPatchBundle(warm.cache).apply {
            val fallback = runBlocking { fetchLatestChangelogAsset() }
            assert(fallback.asset === warm.asset && fallback.provisional && providerCalls == 0)
        }
        ExternalGraphqlPatchBundle(warm.cache).apply {
            metadata = warm.metadata
            online = true
            cachedLatest = true
            hasReleaseBody = false
            syncFails = false
            store = BundleChangelogStore(directory)
            when (mode) {
                "Generic" -> render(null)
                "App" -> render("Updated")
                "Sync" -> runBlocking { synchronizeChangelogHistory(this@apply) }
                else -> runBlocking { recordChangelog(this@apply, fetchLatestReleaseInfo(), key) }
            }
            val saved = BundleChangelogStore(directory).read(key)
            assert(saved == listOf(fresh) && providerCalls == 0) { "saved=$saved notes=$notes" }
            if (mode in listOf("Generic", "App")) assert(notes == listOf("Updated") && pages == listOf(fresh.pageUrl))
        }
    }
    for (mode in listOf("Registry", "SavedFull", "SavedSummary", "Failure", "Sync", "NewTag")) {
        case("warmDiscovery$mode") {
            val directory = File(args.single(), "warm$mode").apply { mkdirs() }
            val warm = ExternalGraphqlPatchBundle().apply {
                metadata = Metadata("owner", "repo")
                asset = ReVancedAsset("3", "Mirror", pageUrl = "https://github.com/mirror/files")
            }
            val key = runBlocking { warm.fetchLatestReleaseInfo(); warm.changelogHistoryIdentity() }
            val row = PatchBundleChangelogEntry("3", "Registry", pageUrl = "https://github.com/owner/repo/releases/tag/3",
                hasReleaseBody = mode in listOf("SavedFull", "Sync"))
            ExternalGraphqlPatchBundle(warm.cache).apply {
                online = true
                cachedLatest = true
                hasReleaseBody = false
                syncFails = mode == "Failure"
                store = BundleChangelogStore(directory)
                when (mode) {
                    "Registry" -> fetched = listOf(row)
                    "NewTag" -> fetched = listOf(PatchBundleChangelogEntry("2", "Earlier"))
                    else -> store!!.write(key, listOf(row))
                }
                val expected = if (mode == "NewTag") PatchBundleChangelogEntry.fromAsset(warm.asset, false) else row
                if (mode == "Sync") runBlocking { synchronizeChangelogHistory(this@apply) } else render(expected.description)
                val reopened = BundleChangelogStore(directory).read(key)
                assert(syncs == 1 && providerCalls == 0 && key == runBlocking { changelogHistoryIdentity() })
                assert(reopened.firstOrNull() == expected) { "disk=$reopened notes=$notes pages=$pages" }
                if (mode != "Sync") {
                    assert(notes == listOf(expected.description) && pages == listOf(expected.pageUrl)) { "notes=$notes pages=$pages" }
                    render("Unrelated")
                    assert(notes == listOf(expected.description) && pages == listOf(expected.pageUrl)) { "fallback=$notes pages=$pages" }
                }
                ExternalGraphqlPatchBundle(warm.cache).also { reopenedSource ->
                    reopenedSource.metadata = metadata
                    reopenedSource.store = BundleChangelogStore(directory)
                    reopenedSource.online = true
                    reopenedSource.cachedLatest = true
                    reopenedSource.hasReleaseBody = false
                    reopenedSource.syncFails = mode == "Failure"
                    reopenedSource.render(expected.description)
                    assert(reopenedSource.syncs == 1 && reopenedSource.providerCalls == 0)
                    assert(reopenedSource.notes == listOf(expected.description) && reopenedSource.pages == listOf(expected.pageUrl)) {
                        "reopened=${reopenedSource.notes} pages=${reopenedSource.pages}"
                    }
                    reopenedSource.render("Unrelated")
                    assert(reopenedSource.notes == listOf(expected.description) && reopenedSource.pages == listOf(expected.pageUrl))
                    assert(BundleChangelogStore(directory).read(key) == reopened)
                }
            }
        }
    }
    for (mode in listOf("Generic", "App", "Sync", "Download", "Fresh")) case("coldDiscovery$mode") {
        val directory = File(args.single(), "cold$mode").apply { mkdirs() }
        val row = PatchBundleChangelogEntry("3", "Registry", pageUrl = "https://github.com/owner/repo/releases/tag/3")
        ExternalGraphqlPatchBundle().apply {
            metadata = Metadata("owner", "repo", resolvedFromLookup = false)
            val key = runBlocking { changelogHistoryIdentity() }
            BundleChangelogStore(directory).write(key, listOf(row))
            store = BundleChangelogStore(directory)
            online = true
            cachedLatest = true
            hasReleaseBody = false
            syncFails = mode == "App"
            asset = ReVancedAsset("3", "Mirror", pageUrl = "https://github.com/mirror/files")
            val expected = if (mode == "Fresh") row.copy(description = "Updated") else row
            when (mode) {
                "Sync" -> runBlocking { synchronizeChangelogHistory(this@apply) }
                "Download" -> runBlocking { recordChangelog(this@apply, fetchLatestReleaseInfo(), key) }
                "App" -> render("Registry")
                else -> {
                    if (mode == "Fresh") {
                        asset = ReVancedAsset("3", "Updated", pageUrl = row.pageUrl)
                        runBlocking { fetchLatestReleaseInfo(refresh = true) }
                    }
                    render(null)
                }
            }
            val saved = BundleChangelogStore(directory).read(key)
            assert(saved == listOf(expected)) { "saved=$saved notes=$notes pages=$pages" }
            if (mode !in listOf("Sync", "Download")) assert(notes == listOf(expected.description) && pages == listOf(expected.pageUrl))
            assert(providerCalls == 1)
        }
    }
    for (mode in listOf("Retry", "Reopen", "Failed", "Full", "Sync", "Generic", "Fresh", "Body")) {
        case("mirrorDiscovery$mode") {
            val directory = File(args.single(), "mirror$mode").apply { mkdirs() }
            val row = PatchBundleChangelogEntry("3", "Registry", pageUrl = "https://github.com/owner/repo/releases/tag/3",
                hasReleaseBody = mode == "Full")
            val warm = ExternalGraphqlPatchBundle().apply {
                asset = ReVancedAsset("3", "Mirror", pageUrl = "https://github.com/mirror/files")
                runBlocking { fetchLatestReleaseInfo() }
            }
            val first = ExternalGraphqlPatchBundle(warm.cache).apply {
                online = true
                cachedLatest = true
                hasReleaseBody = false
                store = BundleChangelogStore(directory)
                syncFails = mode == "Retry"
                if (syncFails) {
                    metadata = Metadata("owner", "repo")
                    store!!.write(runBlocking { changelogHistoryIdentity() }, listOf(row))
                    metadata = Metadata()
                } else fetched = listOf(row)
                render("Registry")
                assert(notes == listOf("Registry") && pages == listOf(row.pageUrl) && syncs == 1 && providerCalls == 0)
            }
            val key = runBlocking { first.changelogHistoryIdentity() }
            assert(BundleChangelogStore(directory).read(key) == listOf(row))
            val next = if (mode == "Retry") first.apply { retry!!() } else ExternalGraphqlPatchBundle(warm.cache)
            next.apply {
                metadata = first.metadata
                online = true
                cachedLatest = true
                hasReleaseBody = mode == "Body"
                store = BundleChangelogStore(directory)
                syncFails = mode == "Failed"
                if (mode in listOf("Fresh", "Body")) {
                    asset = ReVancedAsset("3", "New", pageUrl = row.pageUrl)
                    runBlocking { fetchLatestReleaseInfo(refresh = true) }
                }
                val expected = if (mode in listOf("Fresh", "Body")) row.copy(description = "New", hasReleaseBody = hasReleaseBody) else row
                when (mode) {
                    "Sync" -> runBlocking { synchronizeChangelogHistory(this@apply) }
                    "Generic" -> render(null)
                    else -> render(expected.description)
                }
                val saved = BundleChangelogStore(directory).read(key)
                assert(saved == listOf(expected)) { "saved=$saved notes=$notes pages=$pages" }
                assert(syncs == when (mode) { "Retry" -> 2; "Generic" -> 0; else -> 1 })
                assert(providerCalls == if (mode in listOf("Fresh", "Body")) 1 else 0)
                if (mode == "Generic") assert(notes == listOf(row.description) && pages == listOf(row.pageUrl))
                if (mode != "Sync" && mode != "Generic") {
                    assert(warning === if (syncFails) failure else null)
                    assert(showingHistory && notes == listOf(expected.description) && pages == listOf(expected.pageUrl)) {
                        "filtered=$notes pages=$pages"
                    }
                    render("Unrelated")
                    assert(!showingHistory && notes == listOf(expected.description) && pages == listOf(expected.pageUrl)) {
                        "full=$notes pages=$pages"
                    }
                }
            }
        }
    }
    for (mode in listOf("Sync", "Download", "Generic", "App", "Intermediate", "During", "Failure", "Repository", "LateDownload", "Preview",
                        "NestedGeneric", "NestedFailure", "NestedApp", "NestedSync", "NestedDownload", "NestedLateDownload")) {
        case("foreignDiscovery$mode") {
            val directory = File(args.single(), "foreign$mode").apply { mkdirs() }
            val nested = mode.startsWith("Nested")
            val action = mode.removePrefix("Nested")
            val warm = ExternalGraphqlPatchBundle().apply {
                metadata = if (nested) Metadata("mirror/files", "patches", sourceUrl = "https://github.com/example/patches")
                else Metadata(if (mode == "Repository") "other" else "owner", "repo",
                    sourceUrl = "https://github.com/owner/repo")
                asset = ReVancedAsset("9", "Foreign", pageUrl = metadata.sourceUrl)
                runBlocking { fetchLatestReleaseInfo() }
            }
            val target = if (nested) "https://github.com/stale/page"
                else if (mode == "Repository") "https://github.com/owner/repo" else "https://gitlab.com/owner/repo"
            val pending = mode in listOf("During", "Failure", "Preview")
            if (mode == "Intermediate") runBlocking { ExternalGraphqlPatchBundle(warm.cache).fetchLatestChangelogAsset() }
            ExternalGraphqlPatchBundle(warm.cache).apply {
                online = true
                cachedLatest = true
                hasReleaseBody = false
                syncFails = action == "Failure"
                resolveHistory = !nested
                metadata = warm.metadata.copy(ownerName = if (nested) "mirror/files" else "owner", sourceUrl = target)
                val key = runBlocking { changelogHistoryIdentity() }
                if (pending) metadata = metadata.copy(ownerName = null, repoName = null)
                asset = ReVancedAsset("3", "Current", pageUrl = target)
                bundleChangelogStorageLimit.value = 1
                val row = PatchBundleChangelogEntry("4", "Registry", pageUrl = target)
                store = BundleChangelogStore(directory).also { it.write(key, listOf(row)) }
                when (action) {
                    "Sync", "Intermediate" -> runBlocking { synchronizeChangelogHistory(this@apply) }
                    "LateDownload" -> runBlocking { recordChangelog(this@apply, warm.asset, key) }
                    "Preview" -> runBlocking {
                        val started = CompletableDeferred<Unit>()
                        val resume = CompletableDeferred<Unit>()
                        duringHistory = { started.complete(Unit); resume.await() }
                        val job = launch { render("Unrelated") }
                        withTimeout(5000) { started.await() }
                        render("Unrelated")
                        val preview = notes
                        resume.complete(Unit)
                        job.join()
                        assert("Foreign" !in preview) { "preview=$preview" }
                    }
                    "Download" -> runBlocking { recordChangelog(this@apply, fetchLatestReleaseInfo(), key) }
                    "Generic" -> render(null)
                    else -> render("Unrelated")
                }
                val saved = BundleChangelogStore(directory).read(key)
                assert(saved == listOf(row)) { "disk=$saved notes=$notes" }
                if (action !in listOf("Sync", "Intermediate", "Download", "LateDownload")) {
                    assert(notes == listOf("Current") && pages == listOf(target)) { "notes=$notes pages=$pages" }
                }
            }
        }
    }
    for (mode in listOf("Generic", "App", "Sync")) case("pendingOrigin$mode") {
        val directory = File(args.single(), "pendingOrigin$mode").apply { mkdirs() }
        ExternalGraphqlPatchBundle().apply {
            online = true
            cachedLatest = true
            hasReleaseBody = false
            syncFails = false
            val target = "https://gitlab.com/owner/repo"
            metadata = Metadata("owner", "repo", sourceUrl = target, pendingDiscoveryEndpoint = endpoint)
            val key = runBlocking { changelogHistoryIdentity() }
            val row = PatchBundleChangelogEntry("4", "Registry", pageUrl = target)
            bundleChangelogStorageLimit.value = 1
            store = BundleChangelogStore(directory).also { it.write(key, listOf(row)) }
            metadata = metadata.copy(repoName = null, sourceUrl = "https://github.com/owner/repo")
            asset = ReVancedAsset("9", "Foreign", pageUrl = metadata.sourceUrl)
            runBlocking { fetchLatestReleaseInfo() }
            forgeLookup = {
                metadata = metadata.copy(repoName = "repo", sourceUrl = target)
                asset = ReVancedAsset("3", "Current", pageUrl = target)
            }
            when (mode) {
                "Sync" -> runBlocking { synchronizeChangelogHistory(this@apply) }
                "Generic" -> render(null)
                else -> render("Unrelated")
            }
            val saved = BundleChangelogStore(directory).read(key)
            assert(saved == listOf(row)) { "saved=$saved" }
            if (mode != "Sync") assert(notes == listOf("Current") && pages == listOf(target)) { "notes=$notes pages=$pages" }
            assert(key == runBlocking { changelogHistoryIdentity() })
        }
    }
    for (mode in listOf("Generic", "App")) case("unknownForgeRetry$mode") {
        ExternalGraphqlPatchBundle().apply {
            online = true
            cachedLatest = true
            hasReleaseBody = false
            syncFails = false
            metadata = Metadata("owner", "repo", resolvedFromLookup = false, sourceUrl = null)
            diskKey = runBlocking { changelogHistoryIdentity() }
            disk = listOf(PatchBundleChangelogEntry("2", "Foreign"))
            val label = if (mode == "App") "Foreign" else null
            val target = "https://gitlab.com/owner/repo"
            asset = ReVancedAsset("3", "Current", pageUrl = target)
            forgeLookup = { throw failure }
            render(label)
            assert(notes.isEmpty() && warning === failure && retry != null) { "failed lookup notes=$notes" }
            assert(providerCalls == 0 && syncs == 0 && writes == 0)
            forgeLookup = { metadata = metadata.copy(sourceUrl = target) }
            retry!!()
            render(label)
            assert(notes == listOf("Current") && pages == listOf(target) && warning == null)
        }
    }
    for (partial in listOf("Reader", "Writer")) for (mode in listOf("Generic", "App", "Sync", "Download", "Failed")) {
        case("partialDiscovery$partial$mode") {
            val directory = File(args.single(), "partial$partial$mode").apply { mkdirs() }
            val warm = ExternalGraphqlPatchBundle().apply {
                metadata = Metadata("owner", if (partial == "Writer") null else "repo")
                asset = ReVancedAsset("9", "Foreign", pageUrl = metadata.sourceUrl)
                runBlocking { fetchLatestReleaseInfo() }
            }
            ExternalGraphqlPatchBundle(warm.cache).apply {
                online = true
                cachedLatest = true
                hasReleaseBody = false
                val target = "https://gitlab.com/owner/repo"
                metadata = Metadata("owner", "repo", sourceUrl = target, resolvedFromLookup = false)
                val key = runBlocking { changelogHistoryIdentity() }
                if (partial == "Reader") metadata = metadata.copy(ownerName = null)
                asset = ReVancedAsset("3", "Current", pageUrl = target)
                val row = PatchBundleChangelogEntry("4", "Registry", pageUrl = target)
                store = BundleChangelogStore(directory).also { it.write(key, listOf(row)) }
                bundleChangelogStorageLimit.value = 1
                syncFails = mode == "Failed"
                resolveHistory = !syncFails
                when (mode) {
                    "Generic" -> render(null)
                    "Sync" -> runBlocking { synchronizeChangelogHistory(this@apply) }
                    "Download" -> runBlocking {
                        val selected = fetchLatestReleaseInfo()
                        recordChangelog(this@apply, selected, key)
                        assert(selected == asset) { "selected=$selected" }
                    }
                    else -> render("Unrelated")
                }
                if (mode !in listOf("Sync", "Download")) {
                    assert(notes == listOf("Current") && pages == listOf(target)) { "notes=$notes pages=$pages" }
                }
                if (mode == "Failed") {
                    assert(warning === failure)
                    syncFails = false
                    resolveHistory = true
                    retry!!()
                    render("Unrelated")
                    assert(notes == listOf("Current") && pages == listOf(target) && warning == null)
                }
                assert(BundleChangelogStore(directory).read(key) == listOf(row)) { "disk=${store!!.read(key)}" }
            }
        }
    }
    // Share the provider caches and the single on-disk file across two source instances.
    for (mode in listOf("Failure", "Empty", "Limited", "Keep", "Other", "Unresolved", "Offline", "Generic", "Sync", "Record")) {
        case("resolvedDiscovery$mode") {
            val directory = File(args.single(), mode).apply { mkdirs() }
            val historyFile = directory.resolve("changelog_history.json")
            val first = ExternalGraphqlPatchBundle().apply {
                online = true
                metadata = Metadata(if (mode == "Other") "different" else "owner", "repo")
                asset = ReVancedAsset("4", "Latest")
            }
            val resolved = runBlocking { first.fetchLatestReleaseInfo(); first.changelogHistoryIdentity() }
            val skipped = PatchBundleChangelogEntry("2", "Cached", hasReleaseBody = true)
            BundleChangelogStore(directory).write(resolved, listOf(skipped))
            val before = historyFile.readText()
            ExternalGraphqlPatchBundle(first.cache).apply {
                store = BundleChangelogStore(directory)
                val provisional = runBlocking { changelogHistoryIdentity() }
                assert(resolved != provisional && first.providerCalls == 1)
                online = mode != "Offline"
                if (mode == "Other") asset = ReVancedAsset("3", "Current")
                cachedLatest = true
                resolveHistory = mode != "Unresolved"
                syncFails = mode == "Failure"
                bundleChangelogStorageLimit.value = if (mode == "Keep") 5 else 1
                bundleChangelogFetchLimit.value = 1
                if (mode in listOf("Limited", "Unresolved", "Sync")) fetched = listOf(
                    PatchBundleChangelogEntry("4", "Latest"), PatchBundleChangelogEntry("3", "Other"), skipped
                )
                var untouched = true
                duringHistory = { untouched = writes == 0 && historyFile.readText() == before }
                when (mode) {
                    "Record" -> runBlocking { recordChangelog(this@apply, fetchLatestReleaseInfo(), provisional) }
                    "Sync" -> runBlocking { synchronizeChangelogHistory(this@apply); Unit }
                    else -> render(if (mode == "Generic") null else "Cached")
                }
                val unchanged = mode in listOf("Offline", "Generic", "Record", "Unresolved")
                val expected = when (mode) {
                    "Record", "Offline", "Sync" -> emptyList()
                    "Other" -> listOf("Current")
                    "Unresolved", "Generic" -> listOf("Latest")
                    else -> listOf("Cached")
                }
                assert(providerCalls == (if (mode == "Other") 1 else 0) && syncs == if (unchanged && mode != "Unresolved") 0 else 1)
                assert(untouched && notes == expected) { "untouched=$untouched notes=$notes expected=$expected" }
                assert(warning === if (mode in listOf("Failure", "Offline")) failure else null)
                val reopened = BundleChangelogStore(directory)
                assert(reopened.read(provisional).isEmpty())
                if (mode == "Failure") {
                    retry!!()
                    syncFails = false
                    render("Cached")
                    assert(syncs == 2 && notes == listOf("Cached") && warning == null)
                }
                if (unchanged) assert(writes == 0 && historyFile.readText() == before) else {
                    val key = runBlocking { changelogHistoryIdentity() }
                    val versions = reopened.read(key).map { it.version }
                    assert(versions == when (mode) {
                        "Keep" -> listOf("4", "2")
                        "Other" -> listOf("3")
                        else -> listOf("4")
                    }) { "disk=$versions" }
                }
            }
        }
    }
    for (mode in listOf("Offline", "Failed", "Fetched", "Restore")) case("provisionalDiscovery$mode") {
        ExternalGraphqlPatchBundle().apply {
            val directory = File(args.single(), "pending$mode").apply { mkdirs() }
            val real = BundleChangelogStore(directory)
            store = real
            val key = runBlocking { changelogHistoryIdentity() }
            val skipped = PatchBundleChangelogEntry("2", "Cached")
            real.write(key, listOf(skipped))
            online = mode != "Offline"
            cachedLatest = true
            resolveHistory = false
            syncFails = mode == "Failed"
            fetched = listOf(skipped)
            if (mode == "Restore") {
                val restored = runBlocking { restoreChangelogHistory(this@apply, listOf(skipped.copy(description = "New"))) }
                assert(!restored && real.read(key) == listOf(skipped))
            } else {
                render("Cached")
                assert(notes == if (online) listOf("Latest") else emptyList()) { "notes=$notes" }
                assert(writes == 0 && real.read(key) == listOf(skipped))
                if (mode == "Failed") {
                    assert(warning === failure && retry != null && syncs == 1)
                    syncFails = false
                    resolveHistory = true
                    val page = "https://github.com/owner/repo/releases/tag/2"
                    fetched = listOf(skipped.copy(pageUrl = page))
                    retry!!()
                    render("Cached")
                    assert(syncs == 2 && notes == listOf("Cached") && warning == null)
                    assert(pages == listOf(page)) { "Retry displayed provisional rows: $pages" }
                }
            }
        }
    }
    case("unresolvedDiscoveryRetry") {
        val first = ExternalGraphqlPatchBundle().apply {
            online = true
            cachedLatest = true
            resolveHistory = false
            syncFails = false
            fetched = listOf(PatchBundleChangelogEntry("2", "Provisional"))
            render("Provisional")
            assert(syncs == 1 && notes == listOf("Latest") && writes == 0)
        }
        ExternalGraphqlPatchBundle(first.cache).apply {
            online = true
            cachedLatest = true
            syncFails = false
            fetched = listOf(PatchBundleChangelogEntry("2", "Resolved"))
            render("Resolved")
            assert(providerCalls == 0 && syncs == 1 && notes == listOf("Resolved")) { "history calls=$syncs notes=$notes" }
            assert(diskKey == runBlocking { changelogHistoryIdentity() } && disk.none { it.description == "Provisional" })
            runBlocking { fetchHistoricalChangelogEntries(requested); fetchHistoricalChangelogEntries(requested) }
            assert(syncs == 2) // Only the stable lookup can warm the history cache.
        }
    }
    case("partialCachedBeforeLatestEviction") {
        online = true
        bundleChangelogStorageLimit.value = 1
        disk = listOf(PatchBundleChangelogEntry("2", "Cached"))
        render("Cached")
        assert(disk.single().version == "3" && fetches == 1 && syncs == 1)
        assert(warning === failure && retry != null)
        assert(notes == listOf("Cached")) { "notes=$notes" }
    }
    for (mode in listOf("Empty", "Limited", "Retry", "RetryFailure", "Updated", "Account", "Identity")) {
        case("evictedCache$mode") {
            online = true
            asset = ReVancedAsset("4", "Latest")
            bundleChangelogStorageLimit.value = 1
            bundleChangelogFetchLimit.value = 1
            disk = listOf(PatchBundleChangelogEntry("2", "Cached", hasReleaseBody = true))
            val retrying = mode != "Empty" && mode != "Limited"
            if (retrying) {
                render("Cached")
                assert(notes == listOf("Cached") && warning === failure && disk.single().version == "4")
                retry!!()
                if (mode == "Account") account++
                if (mode == "Identity") identity = "replacement"
            }
            syncFails = mode == "RetryFailure"
            fetched = when (mode) {
                "Limited" -> listOf(PatchBundleChangelogEntry("4", "Latest"), PatchBundleChangelogEntry("3", "Other"))
                "Updated" -> listOf(PatchBundleChangelogEntry("2", "Updated", hasReleaseBody = true))
                else -> emptyList()
            }
            render("Cached")
            assert(disk.single().version == "4" && requested == 2)
            assert(fetches == syncs && syncs == if (retrying) 2 else 1)
            assert(warning === if (syncFails) failure else null)
            val expected = if (mode in listOf("Updated", "Account", "Identity")) "Latest" else "Cached"
            assert(notes == listOf(expected)) { "expected=$expected notes=$notes" }
            if (mode == "Updated") {
                render("Updated")
                assert(notes == listOf("Updated") && syncs == 2)
            }
        }
    }
    for (mode in listOf("Match", "Empty", "Failure")) case("cachedDiscovery$mode") {
        ExternalGraphqlPatchBundle().apply {
            online = true
            cachedLatest = true
            syncFails = mode == "Failure"
            diskKey = runBlocking { changelogHistoryIdentity() }
            val before = diskKey
            if (mode == "Match") fetched = listOf(PatchBundleChangelogEntry("2", "Match"))
            render(if (mode == "Match") "Match" else "Cached")
            assert(fetches == 1 && syncs == 1 && before != runBlocking { changelogHistoryIdentity() })
            assert(notes == listOf(if (mode == "Match") "Match" else "Latest")) { "notes=$notes error=$warning" }
            assert(warning === if (syncFails) failure else null)
            assert(diskKey == runBlocking { changelogHistoryIdentity() })
            assert(disk.map { it.description } == listOf("Latest") + fetched.map { it.description })
            render("Cached")
            assert(notes == listOf("Latest") && syncs == 1)
        }
    }
    for (mode in listOf("Keep", "Above", "Account", "Identity", "Trim", "OtherBefore", "OtherAfter")) case("offlineRetry$mode") {
        online = true
        asset = ReVancedAsset("4", "Latest")
        bundleChangelogStorageLimit.value = 1
        disk = listOf(PatchBundleChangelogEntry(if (mode == "Above") "3" else "2", "Cached"))
        render("Cached")
        assert(notes == listOf("Cached") && warning === failure && disk.single().version == "4")
        online = false
        if (mode == "Account") account++
        if (mode == "Identity") identity = "replacement"
        fun updateOther() {
            val before = changelogRevision.value
            runBlocking { mergeChangelogHistory(uid + 1, listOf(PatchBundleChangelogEntry("5", "Other"))) }
            assert(changelogRevision.value == before + 1 && other.disk.single().version == "5")
            assert(disk.single().version == "4")
        }
        if (mode == "OtherBefore") updateOther()
        repeat(2) { attempt ->
            retry!!()
            render("Cached")
            assert(fetches == attempt + 2 && syncs == 1 && warning === failure && retry != null)
            val expected = if (mode in listOf("Keep", "Trim", "OtherBefore", "OtherAfter")) listOf("Cached") else emptyList()
            assert(notes == expected) { "attempt=$attempt notes=$notes expected=$expected" }
            if (mode == "OtherAfter" && attempt == 0) {
                val before = reads
                updateOther()
                render("Cached")
                assert(reads == before)
                assert(notes == expected && warning === failure && retry != null) { "after unrelated write notes=$notes" }
                assert(fetches == 2 && syncs == 1)
            }
        }
        if (mode == "Trim") {
            disk = disk + PatchBundleChangelogEntry("2", "Cached")
            runBlocking { getChangelogHistory(this@case) }
            render("Cached")
            assert(notes.isEmpty() && warning === failure && disk.single().version == "4")
        }
    }
    for (partial in listOf(false, true)) case(if (partial) "recoveryPartial" else "recoveryFailure") {
        online = true
        syncFails = !partial
        bundleChangelogStorageLimit.value = 1
        disk = listOf(PatchBundleChangelogEntry("2", "Cached"))
        fetched = listOf(PatchBundleChangelogEntry("3", "Latest"))
        var stayedMounted = false
        duringHistory = {
            assert(disk.single().version == "3")
            details("Cached")
            assert(notes == listOf("Cached"))
            details(null)
            assert(notes.isEmpty()) { "stale notes during recovery: $notes" }
            stayedMounted = mounted && fetches == 1 && syncs == 1
            duringHistory = null
        }
        details("Cached")
        assert(duringHistory == null && disk.single().version == "3")
        details(null)
        assert(notes.isEmpty()) { "stale notes after sync: $notes" }
        details("Unrelated")
        assert(notes == listOf("Latest"))
        details("Cached")
        assert(stayedMounted && notes == listOf("Cached") && fetches == 1 && syncs == 1) {
            "mounted=$stayedMounted notes=$notes fetches=$fetches syncs=$syncs"
        }
        assert(warning === if (partial) null else failure)
        details(null, listOf(Dialog().apply { endpoint = "replacement" }))
        details("Cached")
        assert(notes == listOf("Latest") && fetches == 2) { "replacement retained old history" }
    }
    for (partial in listOf(false, true)) case(if (partial) "reloadHistoryPartial" else "reloadHistoryFailure") {
        online = true
        syncFails = !partial
        bundleChangelogStorageLimit.value = 1
        disk = listOf(PatchBundleChangelogEntry("2", "Cached"))
        fetched = listOf(PatchBundleChangelogEntry("3", "Latest"))
        var stayedMounted = false
        duringHistory = {
            reload(false)
            assert(notes == listOf("Cached") && disk.single().version == "3") { "preview=$notes" }
            reload(true)
            assert(notes.isEmpty() && warning == null && retry == null) { "loading=$notes" }
            stayedMounted = mounted && fetches == 1 && syncs == 1
            duringHistory = null
        }
        reload(false)
        reload(true)
        assert(notes.isEmpty()) { "exposed=$notes" }
        reload(false)
        assert(stayedMounted && mounted && notes == listOf("Cached") && fetches == 1 && syncs == 1) {
            "mounted=$stayedMounted notes=$notes fetches=$fetches syncs=$syncs"
        }
        assert(warning === if (partial) null else failure)
    }
    for (mode in listOf("Removed", "Replaced", "Account", "Dismiss")) case("reload$mode") {
        online = true
        bundleChangelogStorageLimit.value = 1
        disk = listOf(PatchBundleChangelogEntry("2", "Cached"))
        fetched = listOf(PatchBundleChangelogEntry("3", "Latest"))
        reload(false)
        assert(mounted && notes == listOf("Cached") && fetches == 1)
        when (mode) {
            "Removed" -> reload(true, emptyList())
            "Replaced" -> reload(true, listOf(Dialog().apply { endpoint = "replacement" }))
            "Account" -> { account++; reload(true) }
            else -> { dismiss(); reload(true) }
        }
        assert(notes.isEmpty() && (mode == "Account" || !mounted))
        reload(false)
        if (mode == "Dismiss") assert(!mounted && fetches == 1)
        else assert(notes == listOf("Latest") && fetches == 2) { "$mode notes=$notes fetches=$fetches" }
    }
    for (mode in listOf("Loading", "Ready", "Revision", "Release", "Publisher", "Account", "Retry", "Dismiss",
                         "Badge", "Manifest", "EquivalentBadge")) {
        case("rebuild$mode") {
            val original = ExternalGraphqlPatchBundle().apply {
                metadata = Metadata("owner", "repo")
                online = true
                cachedLatest = true
                syncFails = mode == "Retry"
                fetched = listOf(PatchBundleChangelogEntry("2", "Cached"))
            }
            if (mode.endsWith("Badge")) manualUpdateInfo.value = mapOf(uid to Dialog.Update("3:old"))
            liveSource = original
            diskKey = runBlocking { original.changelogHistoryIdentity() }
            disk = if (mode == "Retry") original.fetched else emptyList()
            bundleChangelogStorageLimit.value = 1
            reload(false, listOf(original))
            assert(mounted && notes == listOf("Cached") && disk.single().version == "3" &&
                original.fetches == 1 && original.syncs == 1) { "initial=$notes disk=$disk" }
            original.online = false
            val rebuilt = ExternalGraphqlPatchBundle().apply {
                metadata = original.metadata
                when (mode) {
                    "Revision" -> updatedAt++
                    "Release" -> installedVersionSignature = "3"
                    "Publisher" -> metadata = metadata.copy(sourceUrl = "https://gitlab.com/owner/repo")
                }
            }
            if (mode == "Account") account++
            if (mode == "Dismiss") dismiss()
            if (mode == "Badge") manualUpdateInfo.value = mapOf(uid to Dialog.Update("3:new"))
            if (mode == "EquivalentBadge") manualUpdateInfo.value = mapOf(uid to Dialog.Update("3:old"))
            if (mode == "Manifest") manifestVersion = "3"
            liveSource = rebuilt
            val live = listOf(rebuilt)
            if (mode != "Ready") reload(true, live)
            val kept = mounted
            if (mode != "Ready") assert(notes.isEmpty() && retry == null)
            reload(false, live)
            assert(original.fetches == 1 && original.syncs == 1 && rebuilt.syncs == 0)
            when (mode) {
                "Loading", "Ready", "Retry", "EquivalentBadge" -> {
                    assert(kept && mounted && notes == listOf("Cached") && rebuilt.fetches == 0) {
                        "kept=$kept mounted=$mounted notes=$notes fetches=${rebuilt.fetches}"
                    }
                    if (mode == "Retry") {
                        assert(warning === original.failure)
                        retry!!()
                        reload(false, live)
                        assert(rebuilt.fetches == 1 && original.fetches == 1 && notes == listOf("Cached") && warning === rebuilt.failure)
                    }
                }
                "Dismiss" -> assert(!mounted && rebuilt.fetches == 0)
                else -> assert(notes.isEmpty() && rebuilt.fetches == 1) { "stale=$notes fetches=${rebuilt.fetches}" }
            }
        }
    }
    case("offlineRestoreThenTrim") {
        disk = emptyList()
        render("Cached")
        assert(notes.isEmpty() && warning === failure)
        disk = listOf(PatchBundleChangelogEntry("3", "Other"), PatchBundleChangelogEntry("2", "Cached"))
        signalDiskChange()
        render("Cached")
        assert(notes == listOf("Cached")) { "restored notes=$notes" }
        bundleChangelogStorageLimit.value = 1
        runBlocking { getChangelogHistory(this@case) }
        render("Cached")
        assert(notes.isEmpty() && warning === failure && retry != null) { "trimmed notes=$notes" }
        assert(fetches == 1 && syncs == 0 && writes == 1 && reads == 5 && changelogRevision.value == 2L)
    }
    case("offlineRevisionCredentialChanged") {
        render("Cached")
        assert(notes == listOf("Cached"))
        identity = "replacement"
        diskKey = identity
        signalDiskChange()
        render("Cached")
        assert(notes.isEmpty() && warning is GitLabCredentialReadException) { "notes=$notes" }
        assert(fetches == 1 && syncs == 0)
    }
    case("offlineSelfTrimSettles") {
        bundleChangelogStorageLimit.value = 1
        render("Cached")
        assert(notes.isEmpty() && warning === failure && retry != null)
        assert(writes == 1 && changelogRevision.value == 1L && fetches == 1 && syncs == 0)
        val settled = reads
        render("Cached")
        assert(reads == settled)
    }
    case("offlineLateLabel") {
        render("Unknown")
        assert(notes.isEmpty() && warning === failure)
        render("Cached")
        assert(notes == listOf("Cached")) { "notes=$notes" }
        assert(fetches == 1 && reads == 1 && retry != null && warning === failure)
    }
    case("offlineLostMatch") {
        render("Cached")
        assert(notes == listOf("Cached"))
        render("Unknown")
        assert(notes.isEmpty()) { "stale=$notes" }
        assert(fetches == 1 && reads == 1 && retry != null && warning === failure)
    }
    for (label in listOf("Cached", "Latest")) case("partial$label") {
        online = true
        render(if (label == "Cached") label else "Unrelated")
        assert(notes == listOf(label) && syncs == 1)
        assert(warning === failure && retry != null) { "missing sync failure or Retry" }
        syncFails = false
        retry!!()
        render(if (label == "Cached") label else "Unrelated")
        assert(notes == listOf(label) && warning == null && syncs == 2 && fetches == 2)
    }
    case("identityChangedDuringSyncFailure") {
        online = true
        changeIdentity = true
        render("Cached")
        assert(notes.isEmpty() && warning is GitLabCredentialReadException) { "notes=$notes" }
    }
    case("identityChangedOffline") {
        changeIdentity = true
        render("Cached")
        assert(notes.isEmpty() && warning != null)
    }
    case("genericLatestOnly") {
        online = true
        val control = Dialog()
        runBlocking { control.recordChangelog(control, PatchBundleChangelogResult(asset, hasReleaseBody), identity) }
        render(null)
        assert(notes == listOf("Latest") && warning == null && reads == control.reads && syncs == 0)
        assert(fetches == 1 && writes == 1)
    }
    case("credentialChangedDuringSuccessfulSync") {
        online = true
        syncFails = false
        changeIdentity = true
        fetched = listOf(PatchBundleChangelogEntry("2", "Match"))
        render("Match")
        assert(notes.isEmpty() && warning is GitLabCredentialReadException)
        assert(diskKey == "original" && disk.none { it.description == "Match" })
    }
    case("credentialChangedDuringLatest") {
        online = true
        switchOnLatest = true
        render("Cached")
        assert(notes.isEmpty() && warning is GitLabCredentialReadException && writes == 0 && syncs == 0)
    }
    for (label in listOf(null, "Cached")) case("legacyDiscovery${label ?: "Generic"}") {
        ExternalGraphqlPatchBundle().apply {
            online = true
            syncFails = false
            diskKey = runBlocking { changelogHistoryIdentity() }
            val before = diskKey
            render(label)
            assert(notes == listOf("Latest") && warning == null) { "notes=$notes error=$warning" }
            assert(before != diskKey && diskKey == runBlocking { changelogHistoryIdentity() })
            assert(disk.single().description == "Latest" && fetches == 1 && syncs == if (label == null) 0 else 1)
        }
    }
    for (app in listOf(false, true)) case(if (app) "appFetchedBeyondStorage" else "genericSyncBounded") {
        online = true
        syncFails = false
        disk = emptyList()
        bundleChangelogStorageLimit.value = 1
        fetched = listOf(PatchBundleChangelogEntry("3", "Latest"), PatchBundleChangelogEntry("2", "Match"))
        if (app) render("Match") else {
            val result = runBlocking { synchronizeChangelogHistory(this@case) }
            assert(result.single().version == "3")
        }
        assert(disk.single().version == "3" && requested == 21 && syncs == 1)
        if (app) assert(notes == listOf("Match") && warning == null) { "notes=$notes" }
    }
    for (merge in listOf(false, true)) case(if (merge) "mergeTrimOnce" else "readTrimOnce") {
        diskKey = if (merge) null else identity
        bundleChangelogStorageLimit.value = 1
        repeat(3) {
            val rows = runBlocking {
                if (merge) mergeChangelogHistory(uid, listOf(disk.first())) else getChangelogHistory(this@case)
            }
            assert(rows.single().version == "4" && rows == disk)
            assert(changelogRevision.value == 1L) { "revision=${changelogRevision.value}" }
        }
    }
    case("failedTrimDoesNotLoop") {
        bundleChangelogStorageLimit.value = 1
        failWrite = true
        repeat(2) { runBlocking { getChangelogHistory(this@case) } }
        assert(writes == 2 && disk.size == 2 && changelogRevision.value == 0L)
    }
    for (pinned in listOf(true, false)) {
        val name = if (pinned) "pinnedJsonSidecarKeepsSyncedAndRestoredHistory"
            else "unpinnedJsonSidecarRetiresWriter"
        case(name) {
            val directory = File(args.single(), name).apply { mkdirs() }
            val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/group/patches/latest"
            val identity = "$endpoint|history|channel=RELEASE"
            ExternalBundleMetadataStore.clear(directory)
            RepositoryBundleSettingsStore.clear(directory)
            ExternalBundleMetadataStore.write(directory, Metadata(ownerName = "group", repoName = "patches",
                isPrerelease = false, sourceUrl = "https://github.com/group/patches"))
            if (pinned) RepositoryBundleSettingsStore.write(directory, RepositoryBundleSettings(useSpecificVersion = true))
            JsonPatchBundle(null).apply {
                this.endpoint = endpoint
                this.identity = identity
                online = true
                syncFails = false
                store = BundleChangelogStore(directory)
                fetched = listOf(PatchBundleChangelogEntry("2", "Synced"))
                if (pinned) {
                    val rows = runBlocking { synchronizeChangelogHistory(this@apply, includeFetched = true) }
                    if (rows.none { it.description == "Synced" }) throw AssertionError("rows=$rows")
                    val synced = BundleChangelogStore(directory).read(identity)
                    if (synced.none { it.description == "Synced" }) throw AssertionError("synced=$synced")
                    val backup = listOf(PatchBundleChangelogEntry("1", "Backup"))
                    if (!runBlocking { restoreChangelogHistory(this@apply, backup) }) throw AssertionError("restore rejected")
                    val restored = BundleChangelogStore(directory).read(identity)
                    if (restored.map { it.description } != listOf("Backup")) throw AssertionError("restored=$restored")
                } else {
                    val direct = BundleChangelogStore(directory)
                    direct.write(identity, listOf(PatchBundleChangelogEntry("2", "Stale")))
                    val stale = direct.read(identity)
                    if (stale.isNotEmpty()) throw AssertionError("stale persisted $stale")
                    if (runBlocking { restoreChangelogHistory(this@apply, listOf(PatchBundleChangelogEntry("1", "Backup"))) }) {
                        throw AssertionError("restore accepted")
                    }
                }
            }
        }
    }
    case("pinnedExplicitVersionSidecarKeepsHistory") {
        val directory = File(args.single(), "pinnedExplicitVersionSidecar").apply { mkdirs() }
        ExternalBundleMetadataStore.clear(directory)
        RepositoryBundleSettingsStore.clear(directory)
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/group/patches/v2"
        val identity = "$endpoint|history|channel=RELEASE"
        ExternalBundleMetadataStore.write(directory, Metadata(ownerName = "group", repoName = "patches",
            isPrerelease = null, sourceUrl = "https://github.com/group/patches"))
        RepositoryBundleSettingsStore.write(directory, RepositoryBundleSettings(useSpecificVersion = true))
        val store = BundleChangelogStore(directory)
        val rows = listOf(PatchBundleChangelogEntry("2", "Synced notes", 20L,
            "https://github.com/group/patches/releases/tag/2", hasReleaseBody = true))
        store.write(identity, rows)
        val reopened = BundleChangelogStore(directory).read(identity)
        if (reopened != rows) throw AssertionError("rows=$reopened")
        val backup = listOf(PatchBundleChangelogEntry("3", "Backup notes", 30L,
            "https://github.com/group/patches/releases/tag/3", hasReleaseBody = true))
        if (!store.restore(identity, backup, 20)) throw AssertionError("restore rejected")
        val restored = BundleChangelogStore(directory).read(identity)
        if (restored != backup) throw AssertionError("restored=$restored")
    }
    case("pinnedAnyChannelSidecarKeepsHistory") {
        val directory = File(args.single(), "pinnedAnyChannelSidecar").apply { mkdirs() }
        ExternalBundleMetadataStore.clear(directory)
        RepositoryBundleSettingsStore.clear(directory)
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v3/bundle" +
            "?source_url=https%3A%2F%2Fgithub.com%2Fgroup%2Fpatches&version=latest&channel=any"
        val identity = "$endpoint|history|channel=LATEST"
        ExternalBundleMetadataStore.write(directory, Metadata(ownerName = "group", repoName = "patches",
            isPrerelease = false, sourceUrl = "https://github.com/group/patches"))
        RepositoryBundleSettingsStore.write(directory, RepositoryBundleSettings(useSpecificVersion = true))
        val store = BundleChangelogStore(directory)
        val rows = listOf(PatchBundleChangelogEntry("2", "Synced notes", 20L,
            "https://github.com/group/patches/releases/tag/2", hasReleaseBody = true))
        store.write(identity, rows)
        val reopened = BundleChangelogStore(directory).read(identity)
        if (reopened != rows) throw AssertionError("rows=$reopened")
        val backup = listOf(PatchBundleChangelogEntry("3", "Backup notes", 30L,
            "https://github.com/group/patches/releases/tag/3", hasReleaseBody = true))
        if (!store.restore(identity, backup, 20)) throw AssertionError("restore rejected")
        val restored = BundleChangelogStore(directory).read(identity)
        if (restored != backup) throw AssertionError("restored=$restored")
    }
    case("pinnedNumericDefaultChannelSidecarKeepsHistory") {
        val directory = File(args.single(), "pinnedNumericDefaultChannelSidecar").apply { mkdirs() }
        ExternalBundleMetadataStore.clear(directory)
        RepositoryBundleSettingsStore.clear(directory)
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        val identity = "$endpoint|history|channel=RELEASE"
        ExternalBundleMetadataStore.write(directory, Metadata(ownerName = "group", repoName = "patches",
            isPrerelease = null, bundleId = 42, sourceUrl = "https://github.com/group/patches"))
        RepositoryBundleSettingsStore.write(directory, RepositoryBundleSettings(useSpecificVersion = true))
        val store = BundleChangelogStore(directory)
        val rows = listOf(PatchBundleChangelogEntry("2", "Synced notes", 20L,
            "https://github.com/group/patches/releases/tag/2", hasReleaseBody = true))
        store.write(identity, rows)
        val reopened = BundleChangelogStore(directory).read(identity)
        if (reopened != rows) throw AssertionError("rows=$reopened")
        val backup = listOf(PatchBundleChangelogEntry("3", "Backup notes", 30L,
            "https://github.com/group/patches/releases/tag/3", hasReleaseBody = true))
        if (!store.restore(identity, backup, 20)) throw AssertionError("restore rejected")
        val restored = BundleChangelogStore(directory).read(identity)
        if (restored != backup) throw AssertionError("restored=$restored")
    }
    case("pinnedMigratedPathSidecarKeepsHistory") {
        val directory = File(args.single(), "pinnedMigratedPathSidecar").apply { mkdirs() }
        ExternalBundleMetadataStore.clear(directory)
        RepositoryBundleSettingsStore.clear(directory)
        val legacyPath = "https://${ExternalBundlesEndpoints.DEV_HOST}" +
            "/api/v2/bundle/group/patches/latest?channel=prerelease"
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(legacyPath)))).endpoint
        val identity = "$legacyPath|history|channel=PRERELEASE"
        ExternalBundleMetadataStore.write(directory, Metadata(ownerName = "group", repoName = "patches",
            isPrerelease = false, sourceUrl = "https://github.com/group/patches",
            numericMigration = NumericDiscoveryMigration(7, legacyPath, target),
            apiHost = ExternalBundlesEndpoints.REGISTRY_HOST))
        RepositoryBundleSettingsStore.write(directory, RepositoryBundleSettings(useSpecificVersion = true))
        val store = BundleChangelogStore(directory)
        val rows = listOf(PatchBundleChangelogEntry("2", "Synced notes", 20L,
            "https://github.com/group/patches/releases/tag/2", hasReleaseBody = true))
        store.write(identity, rows)
        val reopened = BundleChangelogStore(directory).read(identity)
        if (reopened != rows) throw AssertionError("rows=$reopened")
        val backup = listOf(PatchBundleChangelogEntry("3", "Backup notes", 30L,
            "https://github.com/group/patches/releases/tag/3", hasReleaseBody = true))
        if (!store.restore(identity, backup, 20)) throw AssertionError("restore rejected")
        val restored = BundleChangelogStore(directory).read(identity)
        if (restored != backup) throw AssertionError("restored=$restored")
    }
    case("pinnedNumericSidecarKeepsPublisherBodies") {
        val directory = File(args.single(), "pinnedNumericSidecarPublisher").apply { mkdirs() }
        ExternalBundleMetadataStore.clear(directory)
        RepositoryBundleSettingsStore.clear(directory)
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        val identity = "$endpoint|history|channel=RELEASE"
        ExternalBundleMetadataStore.write(directory, Metadata(ownerName = "group", repoName = "patches",
            isPrerelease = false, bundleId = 42, sourceUrl = "https://github.com/group/patches"))
        RepositoryBundleSettingsStore.write(directory, RepositoryBundleSettings(useSpecificVersion = true))
        val publisher = PatchBundleChangelogEntry("2", "Publisher body", 20L,
            "https://github.com/group/patches/releases/tag/2", hasReleaseBody = true)
        val mirror = PatchBundleChangelogEntry("1", "Mirror body", 10L,
            "https://github.com/mirror/files/releases/tag/1", hasReleaseBody = true)
        val summary = PatchBundleChangelogEntry("3", "Summary", 30L,
            "https://github.com/group/patches")
        val store = BundleChangelogStore(directory)
        store.write(identity, listOf(publisher, mirror, summary))
        val reopened = BundleChangelogStore(directory).read(identity)
        if (reopened != listOf(publisher, summary)) throw AssertionError("rows=$reopened")
        val backupPublisher = PatchBundleChangelogEntry("4", "Backup publisher body", 40L,
            "https://github.com/group/patches/releases/tag/4", hasReleaseBody = true)
        val backupMirror = PatchBundleChangelogEntry("5", "Backup mirror body", 50L,
            "https://github.com/mirror/files/releases/tag/5", hasReleaseBody = true)
        if (!store.restore(identity, listOf(backupPublisher, backupMirror), 20)) {
            throw AssertionError("restore rejected")
        }
        val restored = BundleChangelogStore(directory).read(identity)
        if (restored != listOf(backupPublisher, summary, publisher)) throw AssertionError("restored=$restored")
    }
    case("numericPinnedRepositoryBackupKeepsPublisherBody") {
        val directory = File(args.single(), "numericPinnedRepositoryBackup").apply { mkdirs() }
        ExternalBundleMetadataStore.clear(directory)
        RepositoryBundleSettingsStore.clear(directory)
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        val identity = "$endpoint|history|channel=RELEASE"
        ExternalBundleMetadataStore.write(directory, Metadata(ownerName = "group", repoName = "patches",
            isPrerelease = false, bundleId = 42, sourceUrl = "https://github.com/group/patches"))
        RepositoryBundleSettingsStore.write(directory, RepositoryBundleSettings(useSpecificVersion = true))
        val summary = PatchBundleChangelogEntry("1", "Summary", 10L,
            "https://github.com/group/patches")
        BundleChangelogStore(directory).write(identity, listOf(summary))
        JsonPatchBundle(null).apply {
            this.endpoint = endpoint
            this.identity = identity
            online = true
            syncFails = false
            store = BundleChangelogStore(directory)
            fetched = listOf(
                PatchBundleChangelogEntry("3", "Publisher body", 30L,
                    "https://github.com/group/patches/releases/tag/3", hasReleaseBody = true),
                PatchBundleChangelogEntry("4", "Mirror body", 40L,
                    "https://github.com/mirror/files/releases/tag/4", hasReleaseBody = true))
            val rows = runBlocking { synchronizeChangelogHistory(this@apply, includeFetched = true) }
            if (rows.none { it.description == "Publisher body" }) throw AssertionError("rows=$rows")
            if (rows.any { it.description == "Mirror body" }) throw AssertionError("mirror=$rows")
            val saved = BundleChangelogStore(directory).read(identity)
            if (saved.none { it.description == "Publisher body" }) throw AssertionError("saved=$saved")
            if (saved.any { it.description == "Mirror body" }) throw AssertionError("mirror saved=$saved")
        }
    }
    case("publicBackupKeepsImportedRelease") {
        val directory = File(args.single(), "publicBackupImportedRelease").apply { mkdirs() }
        ExternalBundleMetadataStore.clear(directory)
        RepositoryBundleSettingsStore.clear(directory)
        val endpoint = "https://example.org/manifest.json"
        val identity = "$endpoint|history|channel=RELEASE"
        val fresh = PatchBundleChangelogEntry("3", "Fresh public body", 30L,
            "https://example.org/releases/tag/3", hasReleaseBody = true, gitLabNotesPublic = true)
        val local = PatchBundleChangelogEntry("2", "Local private note", 20L,
            "https://example.org/releases/tag/2", gitLabNotesPublic = false)
        val store = BundleChangelogStore(directory)
        store.write(identity, listOf(fresh, local), importedVersion = "3")
        val stale = PatchBundleChangelogEntry("3", "Stale public backup", 10L,
            "https://example.org/releases/tag/3", hasReleaseBody = true, gitLabNotesPublic = true)
        val newer = PatchBundleChangelogEntry("4", "New public backup", 40L,
            "https://example.org/releases/tag/4", hasReleaseBody = true, gitLabNotesPublic = true)
        if (!store.restore(identity, listOf(stale, newer), 20)) throw AssertionError("restore rejected")
        val reopened = BundleChangelogStore(directory).read(identity)
        if (reopened.map { it.description } != listOf("New public backup", "Fresh public body", "Local private note")) {
            throw AssertionError("rows=$reopened")
        }
        val retry = stale.copy(description = "Another stale backup", publishedAtMillis = 50L)
        if (store.restore(identity, listOf(retry), 20)) throw AssertionError("stale retry accepted")
        val afterRetry = BundleChangelogStore(directory).read(identity)
        if (afterRetry != reopened) throw AssertionError("retry=$afterRetry")
    }
    check(failures == 0)
}
'''
base = ROOT / "app/src/main/java/app/universal/patch/manager"
repository = (base / "domain/repository/PatchBundleRepository.kt").read_text(encoding="utf-8")
remote = (base / "domain/bundles/RemotePatchBundle.kt").read_text(encoding="utf-8")
merge = (base / "domain/bundles/PatchBundleChangelogHistory.kt").read_text(encoding="utf-8")
updates = (base / "ui/component/bundle/AppPatchUpdates.kt").read_text(encoding="utf-8")
store = (base / "domain/repository/BundleChangelogStore.kt").read_text(encoding="utf-8")
retired = store[store.index("    private fun retiredJson(identity: String?)"):store.index("    fun write(")]
code = code.replace("// STORE", "fun writeBundleCacheFile(file: File, text: String, limit: Int) = file.writeText(text)\n" +
                    store[store.index("internal class BundleChangelogStore("):store.index("    suspend fun prepareDiscoveryMigration(")] +
                    '    private fun canResumeLegacyWrites(endpoint: String, record: Record): Boolean = error("Unexpected migration alias")\n' +
                    '    private fun hydratedHistory(previous: String?, identity: String?, entries: List<PatchBundleChangelogEntry>) = emptyList<PatchBundleChangelogEntry>()\n' +
                    retired + store[store.index("    fun write("):])
code = code.replace("// MERGE", merge[merge.index("internal fun PatchBundleChangelogEntry.isSameRelease"):])
code = code.replace("// FILTER", updates[updates.index("internal fun relevantPatchReleases"):])
models = remote[remote.index("data class PatchBundleChangelogResult("):remote.index("typealias PatchBundleDownloadProgress")]
models += remote[remote.index("private fun registryHistoryChannel("):remote.index("// The sidecar is the commit point.")]
pages = (base / "domain/bundles/BundleReleasePageRepository.kt").read_text(encoding="utf-8")
models += pages[pages.index("internal fun checkedGitHubReleasePage("):pages.index("/** Numeric projects")]
models += remote[remote.index("private fun List<PatchBundleChangelogEntry>.verifiedGitHubHistory("):remote.index("// Named v1/v2 paths")]
models += remote[remote.index("private fun gitHubRepositoryUrl("):remote.index("private val ExternalBundleSnapshot.hasRepositoryNames:")]
models += remote[remote.index("private data class CachedChangelog("):remote.index("private data class CachedChangelogHistory(")]
models += next(line for line in remote.splitlines() if "data class PublishedRelease(" in line)
models += "\n" + remote[remote.index("private data class CachedChangelogHistory("):].split("\n)", 1)[0] + "\n)"
code = code.replace("// RELEASE MODELS", models.replace("private data class CachedChangelog", "internal data class CachedChangelog"))
history = remote[remote.index("    suspend fun fetchHistoricalChangelogEntries("):remote.index("    protected open suspend fun latestInfoCacheIdentity(")]
code = code.replace("// HISTORY CACHE", history.replace("fetchHistoricalChangelogEntries", "cachedHistory").replace(" = DEFAULT_CHANGELOG_HISTORY_LIMIT", ""))
code = code.replace("// RELEASE CACHE", remote[remote.index("    suspend fun fetchLatestReleaseInfo("):remote.index("    protected fun isGitLabChangelog(")])
lookup = remote.split("    protected fun gitHubReleasesUrl(", 1)[1].split("\n\n", 1)[1]
helper, latest = lookup.split("    suspend fun fetchLatestChangelog(", 1)
code = code.replace("// PIN HELPER", helper.rstrip())
code = code.replace("// PIN LOOKUP", latest.split("PatchBundleChangelogResult {", 1)[1].split("        val asset = fallback.asset", 1)[0] + "        return fallback")
# Exercise the Discovery provider and its return path. Substitute only the transport.
notes = latest[latest.index("        val asset = fallback.asset"):latest.index("    suspend fun fetchHistoricalChangelogEntries(")]
notes = notes[:notes.index("        if (this is GitHubPullRequestBundle)")] + notes[notes.index("        val discoveryOrigin"):]
notes = notes[:notes.index("            if (isGitLabChangelog(asset))")] + "            run {\n" + notes[notes.index("                val repo = if (this is ExternalGraphqlPatchBundle)"):]
# Keep the named publisher and ordinary URL fallback. Only v3's OkHttp fallback is outside this fixture.
infer = remote[remote.index("    protected fun inferGitHubRepoUrl("):remote.index("    data class PublishedRelease(")]
infer = infer[:infer.index("            val url = endpoint.toHttpUrlOrNull()")] + infer[infer.index("        }\n        return candidates."):]
code = code.replace("    var byTag: UpmAPI?", infer + "    var byTag: UpmAPI?")
notes = notes.replace("val releaseApi: UpmAPI by inject()", "val releaseApi = checkNotNull(byTag)")
code = code.replace("// BY TAG", "val fallback = pinNotes(forAvailableUpdate)\n" + notes.rsplit("    }", 1)[0])
provider = remote.split("class JsonPatchBundle(", 1)[1].split("override suspend fun getHistoricalChangelogEntries(", 1)[1]
code = code.replace("// JSON HISTORY LOOKUP", provider.split("withContext(Dispatchers.IO) {", 1)[1].split("        val prerelease =", 1)[0].replace("return@withContext", "return"))
discovery = remote.split("class ExternalGraphqlPatchBundle(", 1)[1]
lookup, identity = discovery.split("override suspend fun historicalInfoCacheIdentity(): String {", 1)
code = code.replace("// FORGE LOOKUP", lookup[lookup.index("internal suspend fun resolveNumericForge"):lookup.index("    internal fun mayResolveHistoryIdentity")].rstrip())
if "internal fun mayResolveHistoryIdentity" in lookup:
    code = code.replace("// HISTORY LOOKUP", lookup[lookup.index("internal fun mayResolveHistoryIdentity"):])
code = code.replace("// DISCOVERY", identity.split("\n    }", 1)[0])
revisions = repository[repository.index("    private val historyRevision ="):repository.index("    private val accountRevision =")]
code = code.replace("    // REVISIONS", revisions.rstrip())
# Keep the order around the settings commit. Stand in for the archive and Room, not the history guard.
update = repository.split("    private suspend fun performRemoteUpdate(", 1)[1]


def section(start, end):
    offset = update.index(start) + len(start)
    return update[offset:update.index(end, offset)].strip()


code = code.replace("// SELECTION HYDRATION", section("bundle.downloadSelectionKey) != false", "val targets ="))
code = code.replace("// SELECTION HISTORY", section("var lastUpdateError: Throwable? = null", "val updated: Map"))
code = code.replace("// SELECTION DOWNLOAD", "results[bundle] = result\n" +
                    section("results[bundle] = result", "onBundleUpdated?.invoke("))
commit = section("doReload(updatedUids)", "updateJobMutex.withLock")
code = code.replace("// SELECTION COMMIT", commit.removeprefix("}").strip().removeprefix("}").strip())
methods = repository[repository.index("    private suspend fun isCurrentHistory("):repository.index("    private fun setLocalImportProgress(")]
methods = methods.replace("store.state.value.sources[uid]", "liveSource")
# A Kotlin typealias does not expose nested types.
methods = methods.replace("RemotePatchBundle.FetchedHistory", "Dialog.FetchedHistory")
code = code.replace("// REPOSITORY", methods.replace("app.universal.patch.manager.network.dto.ReVancedAsset", "ReVancedAsset"))
action = (base / "ui/component/bundle/AppBundleChangelogAction.kt").read_text(encoding="utf-8")
# Replay the screen's actual repository projection, including its details gate.
screen = (base / "ui/screen/InstalledAppInfoScreen.kt").read_text(encoding="utf-8")
start = screen.index("        combine(", screen.index("    val bundleState by"))
code = code.replace("/* COMBINE */", screen[start:screen.index("\n    }.collectAsStateWithLifecycle", start)].strip())
code = code.replace("// BUNDLE STATE", screen[screen.index("    val bundleSources =", start):
                                           screen.index("    val allowUniversalPatches", start)].strip())
guard = screen.split("val details = if (displayedApp == null || storedSelection == null || ", 1)[1].split(") null else", 1)[0]
code = code.replace("/* DETAILS GUARD */", guard)
code = code.replace("/* DISMISS */", action.split("onDismissRequest = ", 1)[1].splitlines()[0])
loading = next((line.strip() for line in action.splitlines() if line.strip().startswith("detailsLoading =")), "")
code = code.replace("/* DETAILS LOADING */", loading)
update = next(line.strip() for line in action.splitlines() if line.strip().startswith("availableUpdateIdentity ="))
code = code.replace("/* UPDATE IDENTITY */", update)
# Keep the actual page lookup and early returns, replacing only the clickable list row.
start = action.index("    if (selection != null && retained == null)")
action = action[action.index("\n", start):action.index("    val labels by", start)]
row = action[action.index("SettingsListItem("):].split("\n    )", 1)[0] + "\n    )"
code = code.replace("// ACTION", action.replace(row, "Unit"))
start = dialog.index("    var refreshKey")
effects = dialog[start:dialog.index("    FullscreenDialog(", start)]
effects = effects.replace("RemotePatchBundle.FetchedHistory", "Dialog.FetchedHistory")
effects = effects.replace("bundleRepo.synchronizeScopedChangelogHistory(src, includeFetched = true)",
                          "bundleRepo.synchronizeScopedChangelogHistory(src, includeFetched = true).also { afterSync() }")
code = code.replace("// EFFECTS", "\n".join(line for line in effects.splitlines() if "val account by" not in line))
start = dialog.index("            when (val current = ")
code = code.replace("// CONTENT", dialog[start:dialog.index("\n        }\n    }\n}", start)])
code = code.replace("// STATES", dialog[dialog.index("internal fun RemotePatchBundle.changelogRevisionKey"):])
artifact = namespace["artifact"]
plugin = artifact("org.jetbrains.kotlin", "kotlin-serialization-compiler-plugin-embeddable", namespace["kotlin"])
versions = namespace["tomllib"].loads((ROOT / "gradle/libs.versions.toml").read_text())["versions"]
serialization = versions["serialization"]
deps += [artifact("io.ktor", name, versions["ktor"]) for name in ("ktor-http-jvm", "ktor-utils-jvm", "ktor-io-jvm")]
deps += [artifact("org.jetbrains.kotlinx", name) for name in ("kotlinx-io-core-jvm", "kotlinx-io-bytestring-jvm")]
deps.append(artifact("org.slf4j", "slf4j-api"))
deps += [artifact("org.jetbrains.kotlinx", f"kotlinx-serialization-{name}-jvm", serialization) for name in ("core", "json")]
registry_sources = [base / name for name in ("network/api/ExternalBundlesEndpoints.kt",
                                            "domain/bundles/LegacyDiscoveryMigration.kt",
                                            "domain/bundles/BundleIconSource.kt")]
work = ROOT / "build/devupdate"
work.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(prefix="dialog-", dir=work) as temp:
    src = Path(temp) / "Main.kt"
    src.write_text(code, encoding="utf-8")
    classes = Path(temp) / "classes"
    subprocess.run([java, "-cp", cp(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
                    "-no-reflect", "-Xplugin=" + str(plugin), "-jvm-target", "17", "-classpath", cp(deps), "-d", classes, src, *registry_sources], check=True, timeout=120)
    subprocess.run([java, "-ea", "-cp", cp([classes] + deps), "MainKt", temp], check=True, timeout=30)
