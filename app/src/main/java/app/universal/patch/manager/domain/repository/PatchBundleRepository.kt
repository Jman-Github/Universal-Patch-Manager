package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.patcher.patch.suggestedMorpheVersions

import android.app.Application
import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import androidx.annotation.StringRes
import androidx.room.withTransaction
import app.universal.patch.manager.patcher.patch.mostCommonCompatibleVersions as revancedMostCommonCompatibleVersions
import app.universal.patch.manager.patcher.patch.MetadataPatch as RevancedPatch
import app.universal.patch.manager.R
import app.universal.patch.manager.BuildConfig
import app.universal.patch.manager.data.platform.NetworkInfo
import app.universal.patch.manager.data.redux.Action
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.redux.ActionContext
import app.universal.patch.manager.data.redux.Store
import app.universal.patch.manager.data.room.AppDatabase
import app.universal.patch.manager.data.room.AppDatabase.Companion.generateUid
import app.universal.patch.manager.data.room.bundles.PatchBundleEntity
import app.universal.patch.manager.data.room.bundles.PatchBundleProperties
import app.universal.patch.manager.data.room.bundles.Source
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.bundles.ExternalBundleMetadata
import app.universal.patch.manager.domain.bundles.ExternalBundleMetadataStore
import app.universal.patch.manager.domain.bundles.ExternalGraphqlPatchBundle
import app.universal.patch.manager.domain.bundles.GitHubPullRequestBundle
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.data.room.bundles.Source as SourceInfo
import app.universal.patch.manager.domain.bundles.LocalPatchBundle
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogResult
import app.universal.patch.manager.domain.bundles.isSameRelease
import app.universal.patch.manager.domain.bundles.mergePatchBundleChangelogs
import app.universal.patch.manager.domain.bundles.PatchBundleDownloadProgress
import app.universal.patch.manager.domain.bundles.PatchBundleDownloadResult
import app.universal.patch.manager.domain.bundles.legacyOfficialBundleRegistryUrl
import app.universal.patch.manager.domain.bundles.isLegacyOfficialBundle
import app.universal.patch.manager.domain.bundles.NoAvailableBundleException
import app.universal.patch.manager.domain.bundles.RemotePatchBundle
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.bundles.PatchBundleSource.Extensions.asRemoteOrNull
import app.universal.patch.manager.domain.bundles.RepositoryBundleReleaseChannel
import app.universal.patch.manager.domain.bundles.RepositoryBundleSettings
import app.universal.patch.manager.domain.bundles.RepositoryBundleSettingsStore
import app.universal.patch.manager.domain.bundles.legacyDiscoveryEndpoint
import app.universal.patch.manager.domain.bundles.numericDiscoverySource
import app.universal.patch.manager.domain.bundles.sameDiscoveryRepository
import app.universal.patch.manager.domain.bundles.LegacyDiscoveryEndpoint
import app.universal.patch.manager.domain.bundles.conflictsWithRepository
import app.universal.patch.manager.domain.bundles.conflictsWithSavedRepository
import app.universal.patch.manager.domain.bundles.discoveryRegistryMigration
import app.universal.patch.manager.domain.bundles.DiscoveryRegistryMigration
import app.universal.patch.manager.domain.bundles.registryReleaseSource
import app.universal.patch.manager.domain.bundles.registryBundleQuery
import app.universal.patch.manager.domain.bundles.toExternalBundleMetadata
import app.universal.patch.manager.network.service.CatalogRequestPolicy
import app.universal.patch.manager.network.api.ExternalBundlesApi
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.dto.ExternalBundleSnapshot
import app.universal.patch.manager.network.dto.ReVancedAsset
import app.universal.patch.manager.network.utils.getOrNull
import app.universal.patch.manager.domain.manager.GitLabBundleCredentials
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.patcher.morphe.MorpheRuntimeBridge
import app.universal.patch.manager.patcher.revanced.Revanced21RuntimeBridge
import app.universal.patch.manager.patcher.revanced.Revanced22RuntimeBridge
import app.universal.patch.manager.network.runtime.LoadedPatcherRuntimePlugin
import app.universal.patch.manager.network.runtime.PatcherRuntimeKind
import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.patcher.runtime.PatcherRuntimePluginRegistry
import app.universal.patch.manager.patcher.patch.PatchBundle
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.missingBuild
import app.universal.patch.manager.patcher.patch.ReseamBundleFormat
import app.universal.patch.manager.patcher.reseam.ReseamRuntimeBridge
import app.universal.patch.manager.patcher.runtime.reseam.ReseamRuntimeAssets
import app.universal.patch.manager.patcher.runtime.morphe.MorpheRuntimeAssets
import app.universal.patch.manager.patcher.runtime.revanced.Revanced21RuntimeAssets
import app.universal.patch.manager.patcher.runtime.revanced.Revanced22RuntimeAssets
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.util.DownloadProgressNotifier
import app.universal.patch.manager.util.removeStaleBundleNotifications
import app.universal.patch.manager.util.removeUpdatedBundleNotifications
import app.universal.patch.manager.util.PatchSelection
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.simpleMessage
import app.universal.patch.manager.util.tag
import app.universal.patch.manager.util.toast
import kotlinx.collections.immutable.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import kotlin.coroutines.coroutineContext
import io.ktor.http.Url
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import app.universal.patch.manager.util.bundleImportLabel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.collections.LinkedHashSet
import kotlin.collections.joinToString
import kotlin.collections.map
import kotlin.text.ifEmpty

// Map equality ignores order, but bundle tabs and recommendation tie-breaks use it.
private fun <T : Map<Int, PatchBundleInfo.Global>?> Flow<T>.distinctBundleInfo(): Flow<T> =
    distinctUntilChanged { previous, current ->
        previous === current || previous?.entries?.toList() == current?.entries?.toList()
    }

internal suspend fun RemotePatchBundle.hydrateDiscoveryMetadata(
    resolved: DiscoveryRegistryMigration,
    hydrated: ExternalBundleMetadata?,
    fallbackSnapshot: ExternalBundleSnapshot?,
    migrationEndpoint: String?,
    expected: ExternalBundleMetadata? = ExternalBundleMetadataStore.read(bundleDirectory)
): Boolean {
    val directory = bundleDirectory
    val latest = ExternalBundleMetadataStore.read(directory)
    if (!ownsDiscoveryMetadata() || !ExternalBundleMetadataStore.sameSelection(expected, latest)) return false
    // A legacy endpoint can prove the target without proving who published the saved artifact.
    // Wait for a selected snapshot rather than relabeling it before Room commits the new URL.
    if (hydrated == null && !latest?.sourceUrl.isNullOrBlank() &&
        legacyDiscoveryEndpoint(endpoint)?.sourceUrl != null &&
        !sameDiscoveryRepository(latest.sourceUrl, resolved.sourceUrl)
    ) return false
    val updatedMetadata = hydrated?.copy(
        iconUrl = hydrated.iconUrl ?: latest?.iconUrl ?: fallbackSnapshot?.iconUrl,
        ownerAvatarUrl = hydrated.ownerAvatarUrl ?: latest?.ownerAvatarUrl ?: fallbackSnapshot?.ownerAvatarUrl
    ) ?: latest?.copy(
        bundleId = 0,
        sourceUrl = resolved.sourceUrl,
        apiHost = ExternalBundlesEndpoints.REGISTRY_HOST,
        // Room may still point at the legacy endpoint after this write. Keep the
        // saved artifact's channel until a selected snapshot replaces the artifact.
        iconUrl = latest.iconUrl ?: fallbackSnapshot?.iconUrl,
        ownerAvatarUrl = latest.ownerAvatarUrl ?: fallbackSnapshot?.ownerAvatarUrl
    )
    if (updatedMetadata == null && (this !is JsonPatchBundle || migrationEndpoint != resolved.endpoint ||
        legacyDiscoveryEndpoint(endpoint)?.let { discoveryRegistryMigration(it) } != resolved)
    ) return false
    if (this is ExternalGraphqlPatchBundle) {
        preserveHistoryScope(latest)
        if (endpoint != resolved.endpoint && latest != null) {
            BundleChangelogStore(directory).prepareDiscoveryMigration(this, migrationEndpoint ?: resolved.endpoint, latest)
        }
    }
    coroutineContext.ensureActive()
    synchronized(ExternalBundleMetadataStore) {
        val current = ExternalBundleMetadataStore.read(directory)
        if (!ownsDiscoveryMetadata() || !ExternalBundleMetadataStore.sameSelection(expected, current)) return false
        val value = updatedMetadata?.let { ExternalBundleMetadataStore.mergeIcons(it, expected, current) }
        if (endpoint != resolved.endpoint) {
            ExternalBundleMetadataStore.writeMigration(directory, value, uid, endpoint, migrationEndpoint ?: resolved.endpoint)
        } else {
            ExternalBundleMetadataStore.write(directory, checkNotNull(value))
        }
    }
    return true
}

// Only the original catalog can supply a missing forge. A download URL can be a mirror,
// and even complete owner/repository names are shared across providers.
internal suspend fun resolveNumericDiscoveryMigration(
    legacy: LegacyDiscoveryEndpoint,
    metadata: ExternalBundleMetadata?,
    lookup: suspend () -> ExternalBundleSnapshot?
): DiscoveryRegistryMigration? {
    requireNotNull(legacy.bundleId)
    val saved = metadata?.let { numericDiscoverySource(it.sourceUrl, it.ownerName, it.repoName) }
    if (saved != null) return discoveryRegistryMigration(legacy, saved, isPrerelease = metadata.isPrerelease)
    val snapshot = lookup() ?: return null
    if (snapshot.bundleId != legacy.bundleId || snapshot.apiHost != legacy.host ||
        snapshot.conflictsWithSavedRepository(metadata)) return null
    val source = numericDiscoverySource(snapshot.sourceUrl, snapshot.ownerName, snapshot.repoName) ?: return null
    return discoveryRegistryMigration(
        legacy, source, isPrerelease = if (metadata != null) metadata.isPrerelease else snapshot.isPrerelease
    )
}

internal data class DiscoveryHydration(
    val selected: ExternalBundleSnapshot?,
    val icons: ExternalBundleSnapshot?
)

internal suspend fun ExternalBundlesApi.lookupDiscoveryHydration(
    resolved: DiscoveryRegistryMigration, requestedVersion: String
): DiscoveryHydration? {
    val url = resolved.sourceUrl
    val path = Url(url).encodedPath.trim('/')
    if ('/' !in path) return null
    val owner = path.substringBeforeLast('/')
    val repo = path.substringAfterLast('/')
    fun accepts(row: ExternalBundleSnapshot) = !row.conflictsWithRepository(owner, repo, url)

    // The cache predicate prevents reuse but still returns a conflicting network reply.
    // Stop before fallback or publication so the next ordinary check can retry.
    val reply = getBundleForSource(url, resolved.prerelease, requestedVersion, cacheRelease = ::accepts).getOrNull()
    if (reply != null && !accepts(reply)) return null
    val selected = reply?.takeIf { !it.isBundleV3 && !it.downloadUrl.isNullOrBlank() }?.let {
        if (it.ownerName.isBlank() || it.repoName.isBlank()) it.copy(ownerName = owner, repoName = repo) else it
    }
    val icons = if (selected == null || (selected.iconUrl.isNullOrBlank() && selected.ownerAvatarUrl.isNullOrBlank())) {
        getBundleForSource(url, null, cacheRelease = ::accepts).getOrNull()?.also { if (!accepts(it)) return null }
    } else null
    return DiscoveryHydration(selected, icons)
}

class PatchBundleRepository internal constructor(
    private val app: Application,
    private val networkInfo: NetworkInfo,
    private val prefs: PreferencesManager,
    private val downloadProgressNotifier: DownloadProgressNotifier,
    private val externalBundlesApi: ExternalBundlesApi,
    filesystem: Filesystem,
    private val db: AppDatabase,
    private val gitLabCredentials: GitLabBundleCredentials,
) {
    private val dao = db.patchBundleDao()
    // Construct Filesystem first so stale bundle DEX caches are gone before a bundle loads.
    private val bundlesDir = filesystem.patchBundlesDir
    private val loadGuard by lazy { PatchBundleLoadGuard(bundlesDir).apply { prepare() } }

    private val scope = CoroutineScope(Dispatchers.Default)
    private val store = Store(scope, State(metadataLoaded = false))
    private val bundleDigestCache = ConcurrentHashMap<Int, CheckedBundleDigest>()

    val sources = store.state.map { it.sources.values.toList() }
    val hasSources = store.state.map { it.sources.isNotEmpty() }.distinctUntilChanged()
    val bundles = store.state.map {
        it.sources.mapNotNull { (uid, src) ->
            uid to (src.patchBundle ?: return@mapNotNull null)
        }.toMap()
    }
    private val cachedAppList = MutableStateFlow<Map<Int, PatchBundleInfo.Global>>(emptyMap())
    private val pendingCacheWrites = ConcurrentHashMap<Int, PendingCacheWrite>()
    private val cacheWrites = Channel<Unit>(Channel.CONFLATED).also { writes ->
        scope.launch(Dispatchers.IO) {
            for (request in writes) {
                for ((uid, write) in pendingCacheWrites) {
                    if (!pendingCacheWrites.remove(uid, write)) continue
                    if (BundleFileStamp.read(write.archive) != write.digest.stamp ||
                        readBundleDigestInfo(uid) != write.digest
                    ) continue
                    val directory = write.archive.parentFile ?: continue
                    val info = write.info
                    if (info == null) {
                        PatchableAppCache.invalidate(directory)
                        BundleMetadataCache.invalidate(directory)
                    } else {
                        PatchableAppCache.write(directory, write.digest.stamp, info)
                        write.metadata?.let { BundleMetadataCache.write(directory, it.first, it.second) }
                    }
                }
            }
        }
    }

    private data class PendingCacheWrite(
        val uid: Int,
        val archive: File,
        val digest: BundleDigestInfo,
        val info: PatchBundleInfo.Global?,
        val metadata: Pair<BundleMetadataCache.Key, BundleMetadata>?,
    )
    // Preview metadata is never exposed to patch execution or option editors.
    val appListBundleInfoFlow = kotlinx.coroutines.flow.combine(
        cachedAppList,
        store.state.map { state -> state.info.takeIf { state.metadataLoaded } }
            .distinctBundleInfo()
    ) { cached, loaded ->
        (loaded ?: cached).filterValues { it.enabled }
    }.distinctBundleInfo()
    val allBundlesInfoFlow = store.state.map { it.info }.distinctBundleInfo()
    val enabledBundlesInfoFlow = allBundlesInfoFlow.map { info ->
        info.filterValues { it.enabled }
    }.distinctBundleInfo()
    val bundleInfoFlow = enabledBundlesInfoFlow

    fun bundlesByType(type: PatchBundleType) = store.state.map { state ->
        state.sources.mapNotNull { (uid, src) ->
            val bundle = src.patchBundle ?: return@mapNotNull null
            val info = state.info[uid] ?: return@mapNotNull null
            if (info.bundleType != type) return@mapNotNull null
            uid to bundle
        }.toMap()
    }

    suspend fun selectionBundleTypes(selection: PatchSelection): Set<PatchBundleType> {
        if (selection.isEmpty()) return emptySet()
        val activeSelection = selection.filterValues { it.isNotEmpty() }
        if (activeSelection.isEmpty()) return emptySet()
        val info = allBundlesInfoFlow.first()
        return activeSelection.keys.mapNotNull { uid -> info[uid]?.bundleType }.toSet()
    }

    suspend fun selectionBundleType(selection: PatchSelection): PatchBundleType? {
        val types = selectionBundleTypes(selection)
        return if (types.size == 1) types.first() else null
    }

    suspend fun selectionHasMixedBundleTypes(selection: PatchSelection): Boolean =
        selectionBundleTypes(selection).size > 1

    suspend fun selectionHasMixedRevancedPatcherVersions(selection: PatchSelection): Boolean {
        val activeSelection = selection.filterValues { it.isNotEmpty() }
        if (activeSelection.isEmpty()) return false

        val info = allBundlesInfoFlow.first()
        var hasV21 = false
        var hasV22 = false

        activeSelection.keys.forEach { uid ->
            if (info[uid]?.bundleType != PatchBundleType.REVANCED) return@forEach
            when (resolvedRevancedPatcherVersion(uid)) {
                RevancedPatcherVersion.V22 -> hasV22 = true
                else -> hasV21 = true
            }
        }

        return hasV21 && hasV22
    }

    suspend fun selectionUsesRevancedPatcher22(selection: PatchSelection): Boolean {
        val activeSelection = selection.filterValues { it.isNotEmpty() }
        if (activeSelection.isEmpty()) return false

        val info = allBundlesInfoFlow.first()
        return activeSelection.keys.any { uid ->
            info[uid]?.bundleType == PatchBundleType.REVANCED && bundleUsesRevancedPatcher22(uid)
        }
    }

    fun scopedBundleInfoFlow(
        packageName: String,
        version: String?,
        versionCode: Long? = null,
        selectedApp: SelectedApp? = null,
        resolvedFormFactor: String? = null,
    ) = enabledBundlesInfoFlow.map { bundles ->
        val factor = if (selectedApp == null || bundles.values.none { it.splitsBuildsOf(packageName) }) {
            null
        } else resolvedFormFactor ?: withContext(Dispatchers.IO) {
            val apk = when (selectedApp) {
                is SelectedApp.Local -> selectedApp.file
                is SelectedApp.Installed -> runCatching {
                    @Suppress("DEPRECATION")
                    File(app.packageManager.getApplicationInfo(packageName, 0).sourceDir)
                }.getOrNull()
                else -> null
            }
            apk?.let(MorpheRuntimeBridge::apkFormFactor)
        }
        bundles.map { (_, bundleInfo) ->
            bundleInfo.forPackage(
                packageName,
                version,
                versionCode,
                factor
            )
        }
    }

    val patchCountsFlow = allBundlesInfoFlow.map { it.mapValues { (_, info) -> info.patches.size } }

    private fun suggestedVersionsFor(bundleInfos: Collection<PatchBundleInfo>): Map<String, String?> {
        val revancedPatches = bundleInfos
            .filter { it.bundleType == PatchBundleType.REVANCED }
            .flatMap { info -> info.patches.map(PatchInfo::toPatcherPatch) }
            .toSet()
        val morphePatches = bundleInfos
            .filter { it.bundleType == PatchBundleType.MORPHE || it.bundleType == PatchBundleType.RESEAM }
            .flatMap { info -> info.patches }
        val morpheSuggested = suggestedMorpheVersions(morphePatches)
        val revancedSuggested = suggestedVersionsForRevanced(revancedPatches)
        return morpheSuggested + revancedSuggested
    }

    internal fun suggestedVersionsForBundle(info: PatchBundleInfo): Map<String, String?> =
        when (info.bundleType) {
            PatchBundleType.REVANCED -> {
                val patches = info.patches.map(PatchInfo::toPatcherPatch).toSet()
                suggestedVersionsForRevanced(patches)
            }
            PatchBundleType.MORPHE, PatchBundleType.RESEAM -> suggestedMorpheVersions(info.patches)
            PatchBundleType.AMPLE -> emptyMap()
        }

    internal fun suggestedVersionsByBundleFor(bundleInfos: Collection<PatchBundleInfo>) =
        bundleInfos.associate { it.uid to suggestedVersionsForBundle(it) }

    val suggestedVersions = enabledBundlesInfoFlow.map { suggestedVersionsFor(it.values) }
    val suggestedVersionsByBundle = enabledBundlesInfoFlow.map { suggestedVersionsByBundleFor(it.values) }
    val appListSuggestedVersionsByBundle = appListBundleInfoFlow.map { suggestedVersionsByBundleFor(it.values) }

    private val manualUpdateInfoFlow = MutableStateFlow<Map<Int, ManualBundleUpdateInfo>>(emptyMap())
    val manualUpdateInfo: StateFlow<Map<Int, ManualBundleUpdateInfo>> = manualUpdateInfoFlow.asStateFlow()

    private val bundleProgressOrder = AtomicLong(0L)
    private val bundleImportProgressLock = Any()
    private val bundleUpdateProgressFlow = MutableStateFlow<BundleUpdateProgress?>(null)
    val bundleUpdateProgress: StateFlow<BundleUpdateProgress?> = bundleUpdateProgressFlow.asStateFlow()
    private val bundleImportProgressFlow = MutableStateFlow<ImportProgress?>(null)
    val bundleImportProgress: StateFlow<ImportProgress?> = bundleImportProgressFlow.asStateFlow()
    private val reloadInProgressFlow = MutableStateFlow(true)
    val reloadInProgress: StateFlow<Boolean> = reloadInProgressFlow.asStateFlow()
    private val reloadInProgressCount = AtomicInteger(0)
    private val discoveryImportProgressFlow =
        MutableStateFlow<Map<String, DiscoveryImportProgress>>(emptyMap())
    val discoveryImportProgress: StateFlow<Map<String, DiscoveryImportProgress>> =
        discoveryImportProgressFlow.asStateFlow()
    private val discoveryImportQueuedFlow = MutableStateFlow<Set<String>>(emptySet())
    val discoveryImportQueued: StateFlow<Set<String>> = discoveryImportQueuedFlow.asStateFlow()

    private val discoveryMigrationMutex = Mutex()
    private val pendingDownloads = PendingBundleDownloads()
    private val updateJobMutex = Mutex()

    private val historyRevision = MutableStateFlow(0L)
    internal val changelogRevision = historyRevision.asStateFlow()
    // Lists observe every write. An open dialog only needs changes to its own store.
    private val sourceHistoryRevisions = ConcurrentHashMap<Int, MutableStateFlow<Long>>()

    internal fun changelogRevisionFor(uid: Int): StateFlow<Long> =
        sourceHistoryRevisions.getOrPut(uid) { MutableStateFlow(0L) }

    private fun notifyChangelogChanged(uid: Int) {
        sourceHistoryRevisions[uid]?.update { it + 1 }
        historyRevision.update { it + 1 }
    }

    private val accountRevision = MutableStateFlow(0L)
    internal val changelogAccountRevision = accountRevision.asStateFlow()

    init {
        scope.launch {
            gitLabCredentials.generation.collect {
                accountRevision.update { it + 1 }
                historyRevision.update { it + 1 }
                // Both badge publishers hold this lock. Re-read after waiting so an older
                // change cannot clear a badge already fetched by the next account.
                updateJobMutex.withLock {
                    val active = gitLabCredentials.generation.first()
                    manualUpdateInfoFlow.update { badges -> badges.filterValues { it.visibleFor(active) } }
                    // Posted notifications survive process death, even when no badges have loaded yet.
                    runCatching { removeStaleBundleNotifications(app, active) }
                        .onFailure { Log.w(tag, "Failed to refresh bundle update notification", it) }
                }
            }
        }
    }
    private var updateJob: Job? = null
    private val updateStateMutex = Mutex()
    private val changelogHistoryMutex = Mutex()
    private val bundleCacheMutex = Mutex()
    @Volatile
    private var bundleCacheInitialized = false
    @Volatile
    private var activeUpdateUids: Set<Int> = emptySet()
    @Volatile
    private var cancelledUpdateUids: Set<Int> = emptySet()
    private val pendingUpdateRequests = mutableListOf<UpdateRequest>()
    private val localImportMutex = Mutex()
    private val localImportStateMutex = Mutex()
    private var localImportQueued = 0
    @Volatile
    private var localImportProcessedSteps = 0
    @Volatile
    private var localImportTotalSteps = 0
    @Volatile
    private var localImportTotalBundles = 0

    private var bundleImportAutoClearJob: Job? = null
    private var bundleUpdateAutoClearJob: Job? = null
    private val discoveryImportMutex = Mutex()
    private val discoveryImportQueue = ArrayDeque<DiscoveryImportRequest>()
    private val discoveryImportQueuedKeys = LinkedHashSet<String>()
    private var discoveryImportJob: Job? = null

    private fun nextBundleProgressOrder(): Long = bundleProgressOrder.incrementAndGet()

    private fun isBundleImportComplete(progress: ImportProgress): Boolean {
        val isDownloadComplete = progress.bytesTotal?.takeIf { it > 0L }?.let { total ->
            progress.bytesRead >= total
        } ?: false
        return progress.processed >= progress.total &&
            (progress.phase != BundleImportPhase.Downloading || isDownloadComplete)
    }

    private fun bundleUpdateProgressOrder(): Long = bundleUpdateProgressFlow.value
        ?.takeIf { it.total > 0 && it.completed < it.total }
        ?.startedOrder
        ?.takeIf { it > 0L }
        ?: nextBundleProgressOrder()

    fun setBundleImportProgress(progress: ImportProgress?) {
        val orderedProgress = synchronized(bundleImportProgressLock) {
            val previous = bundleImportProgressFlow.value
            val next = progress?.let { value ->
                val startsNewOperation = previous == null ||
                    (isBundleImportComplete(previous) && !isBundleImportComplete(value))
                val startedOrder = when {
                    value.startedOrder > 0L -> value.startedOrder
                    startsNewOperation -> nextBundleProgressOrder()
                    else -> previous.startedOrder.takeIf { it > 0L } ?: nextBundleProgressOrder()
                }
                value.copy(startedOrder = startedOrder)
            }
            bundleImportProgressFlow.value = next
            next
        }

        bundleImportAutoClearJob?.cancel()
        if (orderedProgress == null || !isBundleImportComplete(orderedProgress)) return

        val completedOperationOrder = orderedProgress.startedOrder
        bundleImportAutoClearJob = scope.launch {
            delay(8_000)
            val current = bundleImportProgressFlow.value ?: return@launch
            if (
                current.startedOrder == completedOperationOrder &&
                isBundleImportComplete(current)
            ) {
                bundleImportProgressFlow.value = null
            }
        }
    }

    private fun cancelBundleUpdateAutoClear() {
        bundleUpdateAutoClearJob?.cancel()
        bundleUpdateAutoClearJob = null
    }

    private fun scheduleBundleUpdateProgressClear() {
        cancelBundleUpdateAutoClear()
        val current = bundleUpdateProgressFlow.value ?: return
        if (current.total <= 0 || current.completed < current.total) return

        val completedOperationOrder = current.startedOrder
        bundleUpdateAutoClearJob = scope.launch {
            delay(8_000)
            val progress = bundleUpdateProgressFlow.value ?: return@launch
            if (
                progress.startedOrder == completedOperationOrder &&
                progress.total > 0 &&
                progress.completed >= progress.total
            ) {
                bundleUpdateProgressFlow.value = null
            }
        }
    }

    private fun currentUpdateTotal(defaultTotal: Int): Int {
        val active = activeUpdateUids
        return if (active.isNotEmpty()) active.size else defaultTotal
    }

    private suspend fun markActiveUpdateUids(uids: Set<Int>) {
        updateStateMutex.withLock {
            activeUpdateUids = uids
            cancelledUpdateUids = emptySet()
        }
    }

    private suspend fun clearActiveUpdateState() {
        updateStateMutex.withLock {
            activeUpdateUids = emptySet()
            cancelledUpdateUids = emptySet()
        }
    }

    private suspend fun cancelRemoteUpdates(uids: Set<Int>): Pair<Int, Int> {
        return updateStateMutex.withLock {
            if (activeUpdateUids.isEmpty()) return@withLock 0 to 0
            val affected = activeUpdateUids.intersect(uids)
            if (affected.isEmpty()) return@withLock 0 to activeUpdateUids.size
            activeUpdateUids = activeUpdateUids - affected
            cancelledUpdateUids = cancelledUpdateUids + affected
            affected.size to activeUpdateUids.size
        }
    }

    private fun isRemoteUpdateCancelled(uid: Int): Boolean = cancelledUpdateUids.contains(uid)

    private fun RemotePatchBundle.isManualUpdateEligible(): Boolean =
        !updatesAutomatically &&
            searchUpdate &&
            enabled &&
            state is PatchBundleSource.State.Available

    private fun RemotePatchBundle.canHaveUpdateBadge() = isManualUpdateEligible() || (updatesAutomatically && enabled)

    private suspend fun cancelUpdateJob() {
        updateJobMutex.withLock {
            updateJob?.cancel()
        }
    }

    private suspend fun updateProgressAfterRemoval(affectedCount: Int, remaining: Int) {
        if (affectedCount <= 0) return
        if (remaining <= 0) {
            cancelBundleUpdateAutoClear()
            bundleUpdateProgressFlow.value = null
            cancelUpdateJob()
            return
        }
        bundleUpdateProgressFlow.update { progress ->
            if (progress == null) return@update null
            val clampedCompleted = progress.completed.coerceAtMost(remaining)
            progress.copy(total = remaining, completed = clampedCompleted)
        }
    }

    private suspend fun enqueueLocalImport() {
        localImportStateMutex.withLock {
            localImportQueued += 1
            localImportTotalSteps += LOCAL_IMPORT_STEPS
            localImportTotalBundles += 1
            val total = localImportTotalSteps
            val bundleCount = localImportTotalBundles
            bundleImportProgressFlow.update { progress ->
                if (progress?.isStepBased != true) return@update progress
                progress.copy(
                    total = total,
                    processed = progress.processed.coerceAtMost(total),
                    bundleCount = bundleCount
                )
            }
        }
    }

    private suspend fun completeLocalImport() {
        localImportStateMutex.withLock {
            localImportQueued = (localImportQueued - 1).coerceAtLeast(0)
            localImportProcessedSteps += LOCAL_IMPORT_STEPS
            if (localImportQueued == 0 && localImportProcessedSteps >= localImportTotalSteps) {
                localImportProcessedSteps = 0
                localImportTotalSteps = 0
                localImportTotalBundles = 0
            }
        }
    }

    private fun localImportBaseSteps(): Int = localImportProcessedSteps

    private fun localImportTotalSteps(): Int = localImportTotalSteps.coerceAtLeast(LOCAL_IMPORT_STEPS)

    private fun localImportBundleCount(): Int = localImportTotalBundles.coerceAtLeast(1)

    private fun changelogStore(uid: Int) = BundleChangelogStore(directoryOf(uid))

    // Check under changelogHistoryMutex, not before a network request that can span migration.
    private suspend fun isCurrentHistory(uid: Int, identity: String?): Boolean {
        if (identity == null) return true
        // A request can outlive a change of endpoint, channel, account or publisher.
        // Accept equivalent reconstructions, but retry if the live source changed during lookup.
        while (true) {
            val current = store.state.value.sources[uid] as? RemotePatchBundle ?: return false
            val matches = current.changelogHistoryIdentity() == identity
            if (store.state.value.sources[uid] === current) return matches
        }
    }

    suspend fun getChangelogHistory(source: PatchBundleSource): List<PatchBundleChangelogEntry> {
        if (source.hasProvisionalHistoryIdentity()) return emptyList()
        return getChangelogHistory(source.uid, resolveChangelogHistoryIdentity(source))
    }

    suspend fun getChangelogHistory(uid: Int): List<PatchBundleChangelogEntry> =
        getChangelogHistory(uid, expectedIdentity = null)

    private suspend fun getChangelogHistory(
        uid: Int,
        expectedIdentity: String?
    ): List<PatchBundleChangelogEntry> =
        withContext(Dispatchers.IO) {
            val storageLimit = normalizedChangelogStorageLimit()
            changelogHistoryMutex.withLock {
                if (!isCurrentHistory(uid, expectedIdentity)) return@withLock emptyList()
                val store = changelogStore(uid)
                val entries = store.read(expectedIdentity)
                val current = trimChangelogHistoryEntries(entries, storageLimit)
                if (current != entries) {
                    store.write(expectedIdentity, current)
                    // A failed cache write leaves the old rows in place. Don't trigger a read loop.
                    if (store.read(expectedIdentity) == current) notifyChangelogChanged(uid)
                }
                current
            }
        }

    suspend fun restoreChangelogHistory(
        source: PatchBundleSource,
        entries: List<PatchBundleChangelogEntry>
    ): Boolean = withContext(Dispatchers.IO) {
        val storageLimit = normalizedChangelogStorageLimit()
        changelogHistoryMutex.withLock {
            if (source.hasProvisionalHistoryIdentity()) return@withLock false
            val identity = resolveChangelogHistoryIdentity(source)
            if (!isCurrentHistory(source.uid, identity)) return@withLock false
            changelogStore(source.uid).restore(identity, entries, storageLimit).also { changed ->
                if (changed) notifyChangelogChanged(source.uid)
            }
        }
    }

    suspend fun setChangelogHistory(uid: Int, entries: List<PatchBundleChangelogEntry>) {
        setChangelogHistory(uid, entries, expectedIdentity = null)
    }

    private suspend fun setChangelogHistory(
        uid: Int,
        entries: List<PatchBundleChangelogEntry>,
        expectedIdentity: String?
    ) {
        withContext(Dispatchers.IO) {
            val storageLimit = normalizedChangelogStorageLimit()
            changelogHistoryMutex.withLock {
                changelogStore(uid).write(expectedIdentity, trimChangelogHistoryEntries(entries, storageLimit))
                notifyChangelogChanged(uid)
            }
        }
    }

    suspend fun mergeChangelogHistory(
        uid: Int,
        entries: List<PatchBundleChangelogEntry>
    ): List<PatchBundleChangelogEntry> = mergeChangelogHistory(uid, entries, expectedIdentity = null)

    private suspend fun mergeChangelogHistory(
        uid: Int,
        entries: List<PatchBundleChangelogEntry>,
        expectedIdentity: String?,
        includeFetched: Boolean = false,
        provisionalLatest: PatchBundleChangelogEntry? = null,
        fetchedSource: RemotePatchBundle? = null,
        keepDownloadedRelease: Boolean = false,
    ): List<PatchBundleChangelogEntry> = withContext(Dispatchers.IO) {
        val storageLimit = normalizedChangelogStorageLimit()
        changelogHistoryMutex.withLock {
            if (fetchedSource != null && fetchedSource.changelogHistoryIdentity() != expectedIdentity) {
                return@withLock emptyList()
            }
            if (!isCurrentHistory(uid, expectedIdentity)) return@withLock emptyList()
            val store = changelogStore(uid)
            val stored = store.read(expectedIdentity)
            val current = trimChangelogHistoryEntries(stored, storageLimit)
            // Check both sources under the lock. Even a summary from the resolved
            // repository owns its release URL and notes over a provisional asset.
            val incoming = if (provisionalLatest != null &&
                current.none { it.isSameRelease(provisionalLatest) } &&
                entries.none { it.isSameRelease(provisionalLatest) }
            ) entries + provisionalLatest else entries
            val accepted = store.filteredEntries(expectedIdentity, incoming)
            val merged = mergeChangelogHistoryEntries(current, accepted, Int.MAX_VALUE)
            val updated = merged.take(storageLimit)
            val importedVersion = if (keepDownloadedRelease || fetchedSource?.importBaseline != null) {
                accepted.singleOrNull()?.version
            } else null
            store.write(expectedIdentity, updated, importedVersion)
            if (updated != stored && store.read(expectedIdentity) == updated) notifyChangelogChanged(uid)
            if (includeFetched) merged else updated
        }
    }

    suspend fun synchronizeChangelogHistory(
        source: RemotePatchBundle,
        includeFetched: Boolean = false
    ): List<PatchBundleChangelogEntry> = synchronizeScopedChangelogHistory(source, includeFetched).entries

    internal suspend fun synchronizeScopedChangelogHistory(
        source: RemotePatchBundle,
        includeFetched: Boolean
    ): RemotePatchBundle.FetchedHistory {
        // Capture the key used by the disk read, even when a refresh supersedes the query.
        suspend fun fromDisk(): RemotePatchBundle.FetchedHistory {
            val identity = source.changelogHistoryIdentity()
            val rows = if (source.hasProvisionalHistoryIdentity()) emptyList()
                else getChangelogHistory(source.uid, identity)
            return RemotePatchBundle.FetchedHistory(identity, rows)
        }
        val historyIdentity = source.changelogHistoryIdentity()
        // Each bundle has a single history file. A warm latest lookup can leave a numeric
        // source unresolved, so merge its latest and history together after resolution.
        val unresolved = source.hasProvisionalHistoryIdentity()
        suspend fun readLatest() = try {
            source.fetchLatestChangelogAsset()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val result = readLatest()
        val pendingLookup = unresolved || result?.provisional == true
        val latest = result?.asset
        if (!pendingLookup && latest != null) recordChangelog(source, latest, historyIdentity)
        val historyFetchLimit = normalizedChangelogFetchLimit().let { limit ->
            if (limit == Int.MAX_VALUE) limit else limit + 1
        }
        val historyEntries: List<PatchBundleChangelogEntry>
        val resolvedIdentity: String
        if (source is ExternalGraphqlPatchBundle) {
            // The ID lookup can resolve a provisional source. Use the key captured
            // with the actual query, not whatever a later refresh has published.
            val fetched = source.fetchScopedHistory(historyFetchLimit) ?: return fromDisk()
            historyEntries = fetched.entries
            resolvedIdentity = fetched.identity
        } else {
            historyEntries = source.fetchHistoricalChangelogEntries(historyFetchLimit)
            resolvedIdentity = historyIdentity
        }
        if (source.changelogHistoryIdentity() != resolvedIdentity) return fromDisk()
        val provisionalLatest = if (pendingLookup && result != null) {
            // The history lookup can disprove the warm asset's origin. Never let
            // that release displace a row in the newly resolved repository.
            val origin = (source as? ExternalGraphqlPatchBundle)?.changelogOrigin()
            val candidate = if (origin != null && result.discoveryOrigin?.matches(origin) == false) {
                readLatest()
            } else result
            if (source.changelogHistoryIdentity() != resolvedIdentity) return fromDisk()
            candidate?.takeIf { origin == null || it.discoveryOrigin?.matches(origin) != false }
                ?.let { PatchBundleChangelogEntry.fromAsset(it.asset, hasReleaseBody = false) }
        } else null
        if (historyEntries.isEmpty() && provisionalLatest == null) return fromDisk()
        val rows = mergeChangelogHistory(
            source.uid, historyEntries, resolvedIdentity, includeFetched, provisionalLatest, fetchedSource = source
        )
        return if (source.changelogHistoryIdentity() == resolvedIdentity) {
            RemotePatchBundle.FetchedHistory(resolvedIdentity, rows)
        } else fromDisk()
    }

    suspend fun recordChangelog(
        source: RemotePatchBundle,
        asset: app.universal.patch.manager.network.dto.ReVancedAsset,
        historyIdentity: String,
        keepDownloadedRelease: Boolean = false
    ) = recordChangelog(
        source, PatchBundleChangelogResult(asset), historyIdentity, keepDownloadedRelease = keepDownloadedRelease
    )

    internal suspend fun recordChangelog(
        source: RemotePatchBundle,
        result: PatchBundleChangelogResult,
        historyIdentity: String,
        keepDownloadedRelease: Boolean = false
    ) {
        val asset = result.asset
        val hasReleaseBody = result.hasReleaseBody
        // A slow download must not relabel a previous account's release notes with the current identity.
        if (source.hasProvisionalHistoryIdentity()) return
        if (historyIdentity != source.changelogHistoryIdentity()) return
        if (!hasReleaseBody && source is ExternalGraphqlPatchBundle) {
            val cached = source.cachedDiscoveryChangelog(asset) ?: return
            if (cached.provisional) {
                mergeChangelogHistory(source.uid, emptyList(), historyIdentity,
                    provisionalLatest = PatchBundleChangelogEntry.fromAsset(asset, hasReleaseBody = false))
                return
            }
        }
        if (hasReleaseBody && !result.matchesSource(source)) return
        mergeChangelogHistory(
            source.uid, listOf(PatchBundleChangelogEntry.fromAsset(asset, hasReleaseBody)),
            historyIdentity, fetchedSource = source, keepDownloadedRelease = keepDownloadedRelease
        )
    }

    suspend fun recordChangelog(uid: Int, asset: app.universal.patch.manager.network.dto.ReVancedAsset) {
        val entry = PatchBundleChangelogEntry.fromAsset(asset, hasReleaseBody = false)
        mergeChangelogHistory(uid, listOf(entry), expectedIdentity = null)
    }

    private fun mergeChangelogHistoryEntries(
        current: List<PatchBundleChangelogEntry>,
        incoming: List<PatchBundleChangelogEntry>,
        maxEntries: Int
    ): List<PatchBundleChangelogEntry> =
        mergePatchBundleChangelogs(current, incoming, maxEntries)

    private fun trimChangelogHistoryEntries(
        entries: List<PatchBundleChangelogEntry>,
        maxEntries: Int
    ): List<PatchBundleChangelogEntry> =
        mergePatchBundleChangelogs(emptyList(), entries, maxEntries)

    private suspend fun normalizedChangelogFetchLimit(): Int =
        prefs.bundleChangelogFetchLimit.get()
            .coerceAtLeast(PreferencesManager.MIN_BUNDLE_CHANGELOG_HISTORY_LIMIT)

    private suspend fun normalizedChangelogStorageLimit(): Int =
        prefs.bundleChangelogStorageLimit.get()
            .coerceAtLeast(PreferencesManager.MIN_BUNDLE_CHANGELOG_HISTORY_LIMIT)

    private fun PatchBundleSource.hasProvisionalHistoryIdentity() =
        this is ExternalGraphqlPatchBundle && mayResolveHistoryIdentity()

    private suspend fun resolveChangelogHistoryIdentity(source: PatchBundleSource): String? =
        source.asRemoteOrNull
            ?.changelogHistoryIdentity()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun setLocalImportProgress(
        baseProcessed: Int,
        offset: Int,
        displayName: String?,
        phase: BundleImportPhase,
        bytesRead: Long = 0L,
        bytesTotal: Long? = null,
    ) {
        val total = localImportTotalSteps()
        val processed = (baseProcessed + offset).coerceAtMost(total)
        setBundleImportProgress(
            ImportProgress(
                processed = processed,
                total = total,
                bundleCount = localImportBundleCount(),
                currentBundleName = displayName?.takeIf { it.isNotBlank() },
                phase = phase,
                bytesRead = bytesRead,
                bytesTotal = bytesTotal,
                isStepBased = true
            )
        )
    }

    private fun progressLabelFor(bundle: RemotePatchBundle): String {
        val explicitDisplayName = bundle.displayName?.trim().takeUnless { it.isNullOrBlank() }
        if (explicitDisplayName != null) return explicitDisplayName

        val unnamed = app.getString(R.string.patches_name_fallback)
        if (bundle.name == unnamed) {
            return bundleImportLabel(bundle.endpoint)
        }
        return bundle.name
    }

    suspend fun snapshotSelection(selection: PatchSelection) = store.state.first().let { state ->
        selection.toPayload(state.sources.values.toList(), state.info)
    }

    suspend fun snapshotSelection(selection: PatchSelection, options: Options) = store.state.first().let { state ->
        selection.toPayload(state.sources.values.toList(), state.info, options)
    }

    internal class AppliedSelectionSnapshot(
        private val payload: PatchProfilePayload,
        private val archives: Map<Int, Pair<File, BundleArchiveIdentity>>
    ) {
        fun confirmedPayload(): PatchProfilePayload = payload.copy(bundles = payload.bundles.map { bundle ->
            val unchanged = archives[bundle.bundleUid]?.let { (archive, identity) ->
                BundleArchiveIdentity.read(archive) == identity
            } == true
            if (unchanged) bundle else bundle.withoutRevision()
        })
    }

    internal suspend fun snapshotAppliedSelection(
        selection: PatchSelection,
        options: Options,
        patchedAt: Long
    ): AppliedSelectionSnapshot? = withContext(Dispatchers.IO) {
        val state = store.state.value
        val payload = selection.toPayload(
            state.sources.values.toList(), state.info, options, includeRevision = true
        )?.withPatchTimeIfMissing(patchedAt) ?: return@withContext null
        val archives = payload.bundles.mapNotNull { bundle ->
            val uid = bundle.bundleUid
            val archive = state.sources[uid]?.patchesJarFile ?: return@mapNotNull null
            val digest = bundleDigestCache[uid]?.takeIf { it.info.hash == bundle.archiveSha256 }
            val identity = digest?.archiveIdentity ?: return@mapNotNull null
            if (BundleArchiveIdentity.read(archive) != identity) return@mapNotNull null
            uid to (archive to identity)
        }.toMap()
        AppliedSelectionSnapshot(payload, archives)
    }

    private suspend inline fun dispatchAction(
        name: String,
        crossinline block: suspend ActionContext.(current: State) -> State
    ) {
        store.dispatch(object : Action<State> {
            override suspend fun ActionContext.execute(current: State) = block(current)
            override fun toString() = name
        })
    }

    // The update slot serializes publications. A reload can also retry an unresolved
    // decision, so consume each backup once. Sidecar snapshots live in this process.
    private val pendingSelections = ConcurrentHashMap<Int, suspend () -> Unit>()
    private val recoveryMutex = Mutex()

    private suspend fun recoverSelections(onlyUid: Int? = null) = recoveryMutex.withLock {
        for ((uid, recover) in pendingSelections) {
            if (onlyUid != null && uid != onlyUid) continue
            recover()
            pendingSelections.remove(uid, recover)
        }
    }

    // Store.dispatch normally logs action failures and resumes the caller. Remote updates
    // need the actual outcome before publishing history or clearing notifications.
    private suspend fun dispatchUpdate(
        afterReload: suspend () -> Unit,
        block: suspend (markChanged: (Int) -> Unit) -> State
    ) {
        var result: Result<State>? = null
        dispatchAction("Apply updated bundles") {
            val changed = mutableSetOf<Int>()
            val applied = runCatching { block { uid -> changed += uid } }
            result = applied
            // A late exception can leave Room ahead of Redux. Return the durable state to
            // the store before propagating the original failure or cancellation to settings.
            applied.getOrElse { failure ->
                if (changed.isEmpty()) throw failure
                try {
                    doReload(changed)
                } catch (reloadFailure: Exception) {
                    failure.addSuppressed(reloadFailure)
                    throw failure
                }
            }
        }
        afterReload()
        checkNotNull(result).getOrThrow()
    }

    private suspend inline fun <T> withTrackedReload(crossinline block: suspend () -> T): T {
        reloadInProgressCount.incrementAndGet()
        reloadInProgressFlow.value = true
        return try {
            block()
        } finally {
            if (reloadInProgressCount.decrementAndGet() <= 0) {
                reloadInProgressFlow.value = false
            }
        }
    }

    /**
     * Performs a reload. Do not call this outside of a store action.
     */
    private suspend fun doReload(replacedBundles: Set<Int> = emptySet()): State {
        recoverSelections()
        val useMetadataCache = !store.state.value.metadataLoaded
        val entities = loadFromDb()
        val sources = withContext(Dispatchers.IO) {
            entities.associate { it.uid to it.load() }.toMutableMap()
        }
        val entityByUid = entities.associateBy { it.uid }
        sources.forEach { (uid, source) ->
            val remote = source as? RemotePatchBundle ?: return@forEach
            val entity = entityByUid[uid] ?: return@forEach
            val isExternal = remote is ExternalGraphqlPatchBundle
            var effectiveEntity = entity

            // Before the first download the sidecar describes a choice, not an installation.
            if (isExternal && entity.versionHash.isNullOrBlank() && remote.patchesJarFile.isFile) {
                val externalMeta = ExternalBundleMetadataStore.read(directoryOf(uid))
                val externalVersion = externalMeta?.version?.takeIf { it.isNotBlank() }
                if (externalVersion != null) {
                    updateDb(uid) { it.copy(versionHash = externalVersion) }
                    effectiveEntity = entity.copy(versionHash = externalVersion)
                    sources[uid] = effectiveEntity.load()
                }
            }

            val bundleVersion = remote.version?.takeUnless { it.isBlank() } ?: return@forEach
            val bundleNormalized = normalizeVersionForCompare(bundleVersion) ?: return@forEach
            val storedNormalized = normalizeVersionForCompare(effectiveEntity.versionHash)
            if (storedNormalized == bundleNormalized) return@forEach
            // Keep the persisted remote signature once we have one.
            // Falling back to the local manifest version is only needed to seed empty rows.
            if (!effectiveEntity.versionHash.isNullOrBlank()) {
                return@forEach
            }
            updateDb(uid) { it.copy(versionHash = bundleVersion) }
            sources[uid] = effectiveEntity.copy(versionHash = bundleVersion).load()
        }

        val hasOutOfDateNames = sources.values.any { it.isNameOutOfDate }
        if (hasOutOfDateNames) dispatchAction(
            "Sync names"
        ) { state ->
            val nameChanges = state.sources.mapNotNull { (_, src) ->
                if (!src.isNameOutOfDate) return@mapNotNull null
                val newName = src.patchBundle?.manifestAttributes?.name?.takeIf { it != src.name }
                    ?: return@mapNotNull null

                src.uid to newName
            }
            val sources = state.sources.toMutableMap()
            val info = state.info.toMutableMap()
            nameChanges.forEach { (uid, name) ->
                recoverSelections(uid)
                updateDb(uid) { it.copy(name = name) }
                sources[uid] = sources[uid]!!.copy(name = name)
                info[uid] = info[uid]?.copy(name = name) ?: return@forEach
            }

            State(sources.toPersistentMap(), info.toPersistentMap())
        }
        val info = loadMetadata(sources, useMetadataCache, replacedBundles)

        manualUpdateInfoFlow.update { current ->
            current.filterKeys { uid ->
                val bundle = sources[uid] as? RemotePatchBundle ?: return@filterKeys false
                bundle.canHaveUpdateBadge()
            }
        }

        return State(sources.toPersistentMap(), info.toPersistentMap())
    }

    /** Read app-list previews while the initial runtime scan is still in progress. */
    suspend fun loadStartupPreview() = withContext(Dispatchers.IO) {
        if (store.state.value.metadataLoaded) return@withContext
        val legacyRemoved = prefs.legacyOfficialBundleRemoved.get()
        cachedAppList.value = dao.all().mapNotNull { entity ->
            if (!entity.enabled || (legacyRemoved && isLegacyOfficialBundle(entity.uid, entity.source.toString()))) {
                return@mapNotNull null
            }
            val directory = bundlesDir.resolve(entity.uid.toString())
            val archive = directory.resolve(PatchBundleSource.ARCHIVE_FILE_NAME)
            val stamp = BundleFileStamp.read(archive) ?: return@mapNotNull null
            try {
                loadGuard.checkReadable(entity.uid, archive)
            } catch (_: PatchBundleHeldBackException) {
                return@mapNotNull null
            }
            val title = entity.displayName?.takeUnless { it.isBlank() }
                ?: entity.name.ifEmpty { app.getString(R.string.patches_name_fallback) }
            PatchableAppCache.read(directory, stamp, entity.uid, title, true)?.let { entity.uid to it }
        }.toMap()
    }

    suspend fun reload() = withTrackedReload {
        dispatchAction("Full reload") {
            doReload()
        }
    }

    suspend fun awaitReady() {
        reloadInProgress.first { inProgress -> !inProgress }
    }

    internal suspend fun sourcesForBackup(): List<PatchBundleSource> {
        awaitReady()
        return sources.first()
    }

    private suspend fun loadFromDb(): List<PatchBundleEntity> =
        dao.all().mapNotNull { entity ->
            if (!isLegacyOfficialBundle(entity.uid, entity.source.toString())) return@mapNotNull entity
            if (prefs.legacyOfficialBundleRemoved.get()) {
                dao.remove(entity.uid)
                directoryOf(entity.uid).deleteRecursively()
                return@mapNotNull null
            }
            // Keep installed data and UID-based selections when upgrading. The old
            // built-in source becomes an ordinary removable repository source.
            val directory = directoryOf(entity.uid)
            val settings = RepositoryBundleSettingsStore.read(directory).forLegacyOfficialMigration(
                apiSource = entity.source is SourceInfo.API,
                legacyPrereleases = prefs.legacyPatchesPrereleases.get()
            )
            RepositoryBundleSettingsStore.write(directory, settings)
            entity.copy(
                source = SourceInfo.Remote(Url(legacyOfficialBundleRegistryUrl(if (settings.useLatest) null else settings.usePrereleases))),
                name = entity.name.ifBlank { app.getString(R.string.patches_name_default) }
            ).also { dao.upsert(it) }
        }

    fun discoveryImportKey(bundle: ExternalBundleSnapshot, preferLatestAcrossChannels: Boolean = false): String {
        val sourceUrl = bundle.sourceUrl.trim().trimEnd('/').lowercase(Locale.US)
        val owner = bundle.ownerName.trim().lowercase(Locale.US)
        val repo = bundle.repoName.trim().lowercase(Locale.US)
        val apiHost = bundle.apiHost.trim().lowercase(Locale.US)
            .takeIf(ExternalBundlesEndpoints::isExternalBundlesHost)
        val base = when {
            sourceUrl.isNotBlank() -> sourceUrl
            owner.isNotBlank() || repo.isNotBlank() ->
                listOf(owner, repo).filter { it.isNotBlank() }.joinToString("/")
            !bundle.downloadUrl.isNullOrBlank() ->
                bundle.downloadUrl.trim().lowercase(Locale.US)
            bundle.bundleId > 0 -> "${apiHost ?: "unknown-host"}|id=${bundle.bundleId}"
            else -> "unknown"
        }
        val channel = if (preferLatestAcrossChannels) {
            "latest"
        } else if (bundle.isPrerelease) {
            "prerelease"
        } else {
            "release"
        }
        return "$base|$channel"
    }

    suspend fun enqueueDiscoveryImport(
        bundle: ExternalBundleSnapshot,
        searchUpdate: Boolean,
        autoUpdate: Boolean,
        preferLatestAcrossChannels: Boolean = false
    ): DiscoveryImportEnqueueResult {
        val bundleKey = discoveryImportKey(bundle, preferLatestAcrossChannels)
        return discoveryImportMutex.withLock {
            val inProgress = discoveryImportProgressFlow.value.containsKey(bundleKey)
            val alreadyQueued = discoveryImportQueuedKeys.contains(bundleKey)
            if (inProgress || alreadyQueued) {
                return@withLock DiscoveryImportEnqueueResult.Duplicate
            }
            val wasActive = discoveryImportJob?.isActive == true ||
                discoveryImportProgressFlow.value.isNotEmpty() ||
                discoveryImportQueuedKeys.isNotEmpty()
            discoveryImportQueuedKeys.add(bundleKey)
            discoveryImportQueue.addLast(
                DiscoveryImportRequest(
                    key = bundleKey,
                    bundle = bundle,
                    searchUpdate = searchUpdate,
                    autoUpdate = autoUpdate,
                    preferLatestAcrossChannels = preferLatestAcrossChannels
                )
            )
            discoveryImportProgressFlow.update { current ->
                if (current.containsKey(bundleKey)) current
                else current + (bundleKey to DiscoveryImportProgress(0L, null, DiscoveryImportStatus.Queued))
            }
            updateDiscoveryQueuedLocked()
            if (discoveryImportJob?.isActive != true) {
                discoveryImportJob = scope.launch { runDiscoveryImportQueue() }
            }
            if (wasActive) {
                DiscoveryImportEnqueueResult.Queued
            } else {
                DiscoveryImportEnqueueResult.Started
            }
        }
    }

    internal data class BundleArchiveIdentity(
        val device: Long,
        val inode: Long,
        val size: Long,
        val modifiedAt: Long,
        val changedAt: Long
    ) {
        companion object {
            fun read(file: File): BundleArchiveIdentity? = runCatching {
                val stat = Os.stat(file.path)
                BundleArchiveIdentity(stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime, stat.st_ctime)
            }.getOrNull()
        }
    }

    private data class BundleDigestInfo(
        val hash: String,
        val size: Long,
        val lastModified: Long,
        val archiveUpdatedAt: Long? = null
    ) {
        val stamp get() = BundleFileStamp(size, lastModified)
        val knownArchiveUpdateTime get() = archiveUpdatedAt ?: lastModified.takeIf { it > 0L }
    }

    private fun bundleDigestFile(uid: Int) = bundlesDir.resolve(uid.toString()).resolve("patches.sha256")

    private fun readBundleDigestInfo(uid: Int): BundleDigestInfo? {
        val content = runCatching { bundleDigestFile(uid).readText().trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val parts = content.split('|')
        if (parts.size < 3) return null
        val hash = parts[0].trim().takeIf { it.isNotEmpty() } ?: return null
        val size = parts[1].toLongOrNull() ?: return null
        val lastModified = parts[2].toLongOrNull() ?: return null
        return BundleDigestInfo(hash, size, lastModified, parts.getOrNull(3)?.toLongOrNull())
    }

    fun installedBundleSha256(uid: Int): String? = bundleDigestCache[uid]?.info?.hash

    private fun writeBundleDigestInfo(uid: Int, info: BundleDigestInfo) {
        val file = bundleDigestFile(uid)
        file.parentFile?.mkdirs()
        runCatching {
            writeBundleCacheFile(
                file,
                "${info.hash}|${info.size}|${info.lastModified}|${info.archiveUpdatedAt ?: ""}",
                maxBytes = 256
            )
        }
    }

    private fun computeBundleHash(file: File): String? {
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                }
            }
            val bytes = digest.digest()
            val hexChars = "0123456789abcdef".toCharArray()
            val result = CharArray(bytes.size * 2)
            var index = 0
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                result[index++] = hexChars[value ushr 4]
                result[index++] = hexChars[value and 0x0f]
            }
            String(result)
        }.getOrNull()
    }

    private fun clearBundleOdex(uid: Int) {
        runCatching {
            val oatDir = directoryOf(uid).resolve("oat")
            if (oatDir.exists()) oatDir.deleteRecursively()
        }
    }

    private fun clearAllBundleOdex() {
        runCatching {
            bundlesDir.listFiles()?.forEach { dir ->
                val oatDir = dir.resolve("oat")
                if (oatDir.exists()) oatDir.deleteRecursively()
            }
        }
    }

    private suspend fun ensureBundleCacheInitialized() {
        if (bundleCacheInitialized) return
        bundleCacheMutex.withLock {
            if (bundleCacheInitialized) return
            val currentVersion = BuildConfig.VERSION_CODE
            val cachedVersion = prefs.patchBundleCacheVersionCode.get()
            if (cachedVersion != currentVersion) {
                withContext(Dispatchers.IO) {
                    clearAllBundleOdex()
                }
                prefs.patchBundleCacheVersionCode.update(currentVersion)
            }
            bundleCacheInitialized = true
        }
    }

    private data class CheckedBundleDigest(
        val info: BundleDigestInfo,
        val verifiedContents: Boolean,
        // A cached hash can be attributed to a patch run only for the file that was verified.
        val archiveIdentity: BundleArchiveIdentity?
    )

    private fun ensureBundleCacheValid(
        uid: Int,
        file: File,
        verifyContents: Boolean,
        sourceUpdatedAt: Long?
    ): CheckedBundleDigest? {
        val archiveIdentity = BundleArchiveIdentity.read(file)
        val stamp = BundleFileStamp.read(file)
        if (stamp == null) {
            bundleDigestCache.remove(uid)
            return null
        }

        val existing = readBundleDigestInfo(uid)
        if (!verifyContents && existing != null && existing.stamp == stamp) {
            val verifiedIdentity = bundleDigestCache[uid]
                ?.takeIf { it.info == existing && it.archiveIdentity == archiveIdentity }
                ?.archiveIdentity
            return CheckedBundleDigest(existing, verifiedContents = false, archiveIdentity = verifiedIdentity)
                .also { bundleDigestCache[uid] = it }
        }

        // Reuse a previously trusted inspection only after verifying the current archive bytes,
        // even if its size and modification time match the existing DEX cache.
        val hash = computeBundleHash(file)
        if (hash == null || BundleFileStamp.read(file) != stamp ||
            (archiveIdentity != null && BundleArchiveIdentity.read(file) != archiveIdentity)
        ) {
            bundleDigestCache.remove(uid)
            return null
        }
        if (existing?.hash != hash) clearBundleOdex(uid)

        val archiveUpdatedAt = when {
            existing == null -> sourceUpdatedAt ?: stamp.lastModified.takeIf { it > 0L }
            existing.hash == hash -> existing.knownArchiveUpdateTime ?: sourceUpdatedAt
            else -> System.currentTimeMillis()
        }
        val digest = BundleDigestInfo(hash, stamp.size, stamp.lastModified, archiveUpdatedAt)
        if (existing != digest) writeBundleDigestInfo(uid, digest)
        return CheckedBundleDigest(digest, verifiedContents = true, archiveIdentity = archiveIdentity)
            .also { bundleDigestCache[uid] = it }
    }

    private fun loadBundleMetadataInternal(
        bundle: PatchBundle,
        source: PatchBundleSource,
        declaredType: PatchBundleType?,
    ): BundleMetadata {
        val bundlePath = bundle.patchesJar
        if (declaredType == PatchBundleType.RESEAM) {
            if (!ReseamRuntimeAssets.isAvailable(app)) {
                throw IllegalStateException("Reseam runtime plugin is not installed or trusted.")
            }
            return ReseamRuntimeBridge.loadCatalogMetadata(bundlePath)
        }
        if (declaredType == PatchBundleType.MORPHE) {
            return BundleMetadata(PatchBundleType.MORPHE, MorpheRuntimeBridge.loadMetadataEntries(bundlePath))
        }

        val preferredRevancedVersion = resolvedRevancedPatcherVersion(source.uid)
        val revancedVersionsToTry = buildList {
            add(preferredRevancedVersion)
            add(
                when (preferredRevancedVersion) {
                    RevancedPatcherVersion.V21 -> RevancedPatcherVersion.V22
                    RevancedPatcherVersion.V22 -> RevancedPatcherVersion.V21
                }
            )
        }.distinct()

        val revancedFailures = linkedMapOf<RevancedPatcherVersion, Throwable>()
        for ((index, version) in revancedVersionsToTry.withIndex()) {
            val revancedResult = runCatching {
                BundleMetadata(PatchBundleType.REVANCED, loadRevancedMetadataEntries(bundlePath, version))
            }
            if (revancedResult.isSuccess) {
                persistRevancedPatcherHint(source.uid, version)
                return revancedResult.getOrThrow()
            }

            val throwable = revancedResult.exceptionOrNull()
            if (throwable != null) {
                revancedFailures[version] = throwable
                if (index < revancedVersionsToTry.lastIndex) {
                    Log.w(
                        tag,
                        "Failed to load ReVanced metadata with patcher ${version.versionName}; retrying.",
                        throwable
                    )
                }
            }
        }

        val revancedResult = Result.failure<List<PatchInfo>>(
            revancedFailures.values.firstOrNull()
                ?: IllegalStateException("Failed to load patch bundle metadata")
        )

        if (declaredType == PatchBundleType.REVANCED) {
            val error = IllegalStateException("Failed to load patch bundle metadata")
            revancedFailures.values.forEach(error::addSuppressed)
            if (revancedFailures.isEmpty()) {
                revancedResult.exceptionOrNull()?.let(error::addSuppressed)
            }
            throw error
        }

        val morpheResult = if (MorpheRuntimeAssets.isAvailable(app)) {
            runCatching { BundleMetadata(PatchBundleType.MORPHE, MorpheRuntimeBridge.loadMetadataEntries(bundlePath)) }
        } else {
            Result.failure(missingRuntimeException("Morphe"))
        }
        if (morpheResult.isSuccess) {
            return morpheResult.getOrThrow()
        }

        val error = IllegalStateException("Failed to load patch bundle metadata")
        revancedFailures.values.forEach(error::addSuppressed)
        if (revancedFailures.isEmpty()) {
            revancedResult.exceptionOrNull()?.let(error::addSuppressed)
        }
        morpheResult.exceptionOrNull()?.let(error::addSuppressed)
        throw error
    }

    private fun loadRevancedMetadataEntries(
        bundlePath: String,
        version: RevancedPatcherVersion
    ): List<Map<String, Any?>> = when (version) {
        RevancedPatcherVersion.V21 -> {
            if (!Revanced21RuntimeAssets.isAvailable(app)) {
                throw missingRuntimeException("ReVanced v21")
            }
            Revanced21RuntimeBridge.loadMetadataEntries(bundlePath)
        }
        RevancedPatcherVersion.V22 -> {
            if (!Revanced22RuntimeAssets.isAvailable(app)) throw missingRuntimeException("ReVanced v22")
            Revanced22RuntimeBridge.loadMetadataEntries(bundlePath)
        }
    }

    private fun missingRuntimeException(runtimeName: String): IllegalStateException =
        IllegalStateException("$runtimeName runtime plugin is not installed or trusted.")

    private fun persistRevancedPatcherHint(uid: Int, version: RevancedPatcherVersion) {
        when (version) {
            RevancedPatcherVersion.V21 -> clearRevancedPatcherHint(uid)
            RevancedPatcherVersion.V22 -> writeRevancedPatcherHint(uid, version)
        }
    }

    private fun detectDeclaredBundleType(
        bundle: PatchBundle,
        source: PatchBundleSource?
    ): PatchBundleType? {
        val extension = resolveBundleExtension(bundle, source)
        if (ReseamBundleFormat.isCandidate(java.io.File(bundle.patchesJar))) return PatchBundleType.RESEAM
        if (extension == "reseam") return PatchBundleType.RESEAM
        if (extension == "mpp") return PatchBundleType.MORPHE
        return if (extension == "rvp") PatchBundleType.REVANCED else null
    }

    private fun resolveBundleExtension(
        bundle: PatchBundle,
        source: PatchBundleSource?
    ): String? {
        val sourceHint = source?.uid?.let(::readLocalBundleHint)
        val candidates = sequenceOf(
            source?.asRemoteOrNull?.endpoint,
            sourceHint,
            source?.name,
            source?.displayName,
            bundle.manifestAttributes?.source,
            bundle.manifestAttributes?.website,
            bundle.manifestAttributes?.name
        )
        return candidates
            .mapNotNull(::extractBundleExtension)
            .firstOrNull()
    }

    private fun extractBundleExtension(value: String?): String? {
        val normalized = value
            ?.trim()
            .orEmpty()
        if (normalized.isBlank()) return null
        val candidate = normalized
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('/')
        val extension = candidate
            .substringAfterLast('.', "")
            .lowercase(Locale.US)
        return extension.takeIf { it in supportedBundleExtensions }
    }

    private fun readLocalBundleHint(uid: Int): String? {
        val file = directoryOf(uid).resolve(LOCAL_BUNDLE_HINT_FILE)
        if (!file.exists()) return null
        return runCatching { file.readText().trim() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun writeLocalBundleHint(uid: Int, hint: String?) {
        val normalized = hint?.trim().takeIf { !it.isNullOrBlank() } ?: return
        val file = directoryOf(uid).resolve(LOCAL_BUNDLE_HINT_FILE)
        runCatching { file.writeText(normalized) }
    }

    private fun readRevancedPatcherHint(uid: Int): RevancedPatcherVersion? {
        val file = directoryOf(uid).resolve(REVANCED_PATCHER_HINT_FILE)
        if (!file.exists()) return null
        val raw = runCatching { file.readText().trim() }.getOrNull().orEmpty()
        return RevancedPatcherVersion.fromStorage(raw)
    }

    internal fun bundleUsesRevancedPatcher22(uid: Int): Boolean =
        resolvedRevancedPatcherVersion(uid) == RevancedPatcherVersion.V22

    private fun resolvedRevancedPatcherVersion(uid: Int): RevancedPatcherVersion =
        readRevancedPatcherHint(uid) ?: RevancedPatcherVersion.V21

    private fun writeRevancedPatcherHint(uid: Int, version: RevancedPatcherVersion) {
        val file = directoryOf(uid).resolve(REVANCED_PATCHER_HINT_FILE)
        runCatching { file.writeText(version.storageValue) }
    }

    private fun clearRevancedPatcherHint(uid: Int) {
        val file = directoryOf(uid).resolve(REVANCED_PATCHER_HINT_FILE)
        if (!file.exists()) return
        runCatching { file.delete() }
    }

    private fun loadBundleMetadata(
        bundle: PatchBundle,
        source: PatchBundleSource,
        declaredType: PatchBundleType?,
    ): BundleMetadata {
        fun load() = loadGuard.read(source.uid, File(bundle.patchesJar)) {
            loadBundleMetadataInternal(bundle, source, declaredType)
        }

        val initial = runCatching { load() }
        val failure = initial.exceptionOrNull()
        if (failure is CancellationException || failure is PatchBundleHeldBackException) throw failure
        if (initial.isSuccess) return initial.getOrThrow()

        clearBundleOdex(source.uid)
        val retry = runCatching { load() }
        val retryFailure = retry.exceptionOrNull()
        if (retryFailure is CancellationException || retryFailure is PatchBundleHeldBackException) throw retryFailure
        if (retry.isSuccess) return retry.getOrThrow()

        val error = IllegalStateException("Failed to load patch bundle metadata")
        failure?.let(error::addSuppressed)
        retryFailure?.let(error::addSuppressed)
        throw error
    }

    private fun reseamSignerPin(directory: File): String? = runCatching {
        val file = directory.resolve("reseam-signer")
        if (file.length() !in 64L..128L) return null
        file.readText().trim().lowercase(Locale.ROOT).takeIf { signer ->
            signer.length == 64 && signer.all { it in '0'..'9' || it in 'a'..'f' }
        }
    }.getOrNull()

    private fun metadataRuntimeIdentity(runtime: LoadedPatcherRuntimePlugin): BundleMetadataCache.RuntimeIdentity? {
        val apk = runtime.apkFile
        val stamp = BundleFileStamp(runtime.apkSize, runtime.apkLastModified)
        if (BundleFileStamp.read(apk) != stamp) return null
        val hash = computeBundleHash(apk) ?: return null
        if (BundleFileStamp.read(apk) != stamp) return null
        return BundleMetadataCache.RuntimeIdentity(
            runtime.kind.id, runtime.id, runtime.version, apk.absolutePath, stamp.size, stamp.lastModified, hash
        )
    }

    private suspend fun loadMetadata(
        sources: MutableMap<Int, PatchBundleSource>,
        useMetadataCache: Boolean,
        replacedBundles: Set<Int>,
    ): Map<Int, PatchBundleInfo.Global> = withContext(Dispatchers.IO) {
        if (sources.values.none { it.patchBundle != null }) return@withContext emptyMap()
        ensureBundleCacheInitialized()

        val runtimes = PatcherRuntimePluginRegistry.trustedSnapshot()
        val runtimeIdentities = mutableMapOf<PatcherRuntimeKind, BundleMetadataCache.RuntimeIdentity?>()
        // Patch code can use either Java's default locale or Android's resource locale.
        val language = Locale.getDefault().toLanguageTag() + "/" + app.resources.configuration.locales.toLanguageTags()
        val metadata = mutableMapOf<Int, PatchBundleInfo.Global>()
        val cacheBatch = mutableListOf<PendingCacheWrite>()

        for ((uid, source) in sources) {
            ensureActive()
            val bundle = source.patchBundle ?: continue
            val archive = File(bundle.patchesJar)
            val directory = requireNotNull(archive.parentFile)
            val declaredType = detectDeclaredBundleType(bundle, source)
            val checkedDigest = ensureBundleCacheValid(
                uid, archive,
                verifyContents = useMetadataCache || uid in replacedBundles || !BundleMetadataCache.hasSnapshot(directory),
                sourceUpdatedAt = source.updatedAt
            )
            val digest = checkedDigest?.info
            val relevantRuntimes = runtimes.values.filter { runtime ->
                if (checkedDigest?.verifiedContents != true) return@filter false
                when (declaredType) {
                    PatchBundleType.MORPHE -> runtime.kind == PatcherRuntimeKind.MORPHE
                    PatchBundleType.RESEAM -> runtime.kind == PatcherRuntimeKind.RESEAM
                    PatchBundleType.REVANCED ->
                        runtime.kind == PatcherRuntimeKind.REVANCED_V21 || runtime.kind == PatcherRuntimeKind.REVANCED_V22
                    else -> runtime.kind != PatcherRuntimeKind.RESEAM && runtime.kind != PatcherRuntimeKind.SHARED_SUPPORT
                }
            }.sortedBy { it.kind.id }
            val identities = relevantRuntimes.mapNotNull { runtime ->
                if (runtime.kind !in runtimeIdentities) {
                    runtimeIdentities[runtime.kind] = metadataRuntimeIdentity(runtime)
                }
                runtimeIdentities[runtime.kind]
            }
            val key = digest?.takeIf { identities.isNotEmpty() && identities.size == relevantRuntimes.size }?.let {
                BundleMetadataCache.Key(
                    it.hash, BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT, language, identities,
                    declaredType?.name, resolvedRevancedPatcherVersion(uid).storageValue,
                    if (declaredType == PatchBundleType.RESEAM) reseamSignerPin(directory) else null
                )
            }

            var cacheHit = false
            val loaded = try {
                val cached = if (useMetadataCache && key != null && PatcherRuntimePluginRegistry.trustedSnapshot() == runtimes) {
                    loadGuard.checkReadable(uid, archive)
                    BundleMetadataCache.read(directory, key)?.takeIf {
                        BundleFileStamp.read(archive) == digest.stamp &&
                            PatcherRuntimePluginRegistry.trustedSnapshot() == runtimes &&
                            (it.type != PatchBundleType.RESEAM || reseamSignerPin(directory) == key.reseamSigner)
                    }
                } else null
                cacheHit = cached != null
                cached ?: loadBundleMetadata(bundle, source, declaredType)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                declaredType?.let {
                    metadata[uid] = PatchBundleInfo.Global(source.displayTitle, source.version, uid, it, source.enabled, emptyList())
                }
                // Record the failure in the same reload so it cannot overwrite a later success.
                sources[uid] = source.copy(error = error)
                if (digest != null) cacheBatch += PendingCacheWrite(uid, archive, digest, info = null, metadata = null)
                Log.e(tag, "Failed to load bundle ${source.name}", error)
                continue
            }

            val catalogName = loaded.catalogName
            val currentSource = if (catalogName != null && catalogName != source.name) {
                updateDb(uid) { it.copy(name = catalogName) }
                source.copy(name = catalogName).also { sources[uid] = it }
            } else source
            val info = PatchBundleInfo.Global(
                currentSource.displayTitle, currentSource.version, uid, loaded.type, currentSource.enabled,
                loaded.patches, archiveSha256 = digest?.hash,
                archiveUpdatedAt = digest?.knownArchiveUpdateTime
            )
            metadata[uid] = info
            if (digest != null) {
                val writeKey = key?.takeIf { !cacheHit && PatcherRuntimePluginRegistry.trustedSnapshot() == runtimes }?.copy(
                    revancedPatcher = resolvedRevancedPatcherVersion(uid).storageValue,
                    reseamSigner = if (loaded.type == PatchBundleType.RESEAM) reseamSignerPin(directory) else null
                )
                cacheBatch += PendingCacheWrite(uid, archive, digest, info, writeKey?.let { it to loaded })
            }
        }

        for (write in cacheBatch) {
            pendingCacheWrites.merge(write.uid, write) { previous, latest ->
                // Preserve a pending snapshot only when the newer reload still accepts this archive.
                if (latest.info != null && latest.metadata == null && previous.digest == latest.digest) {
                    latest.copy(metadata = previous.metadata)
                } else latest
            }
        }
        if (cacheBatch.isNotEmpty()) cacheWrites.trySend(Unit)
        metadata
    }

    private fun findBestBundleVersionMatch(
        scopedBundles: List<PatchBundleInfo.Scoped>,
        packageName: String,
        version: String?
    ): BundleVersionMatch? = run {
            val suggestedByBundle = suggestedVersionsByBundleFor(scopedBundles)
            val normalizedVersion = version?.trim().orEmpty()
            var best: BundleVersionCandidate? = null

            scopedBundles.forEach { bundle ->
                val recommendedVersion = suggestedByBundle[bundle.uid]?.get(packageName)
                val hasPackageSpecificCompatibility = bundle.compatible.any { patch ->
                    patch.compatiblePackages?.any { compatible -> compatible.packageName == packageName } == true
                }
                val hasPackageSpecificAllVersionCompatibility = bundle.compatible.any { patch ->
                    patch.compatiblePackages?.any { compatible ->
                        compatible.packageName == packageName && compatible.versions == null
                    } == true
                }
                val hasUniversalCompatibility = bundle.universal.isNotEmpty()
                val targetsAllVersions = hasPackageSpecificAllVersionCompatibility || hasUniversalCompatibility
                val hasCompatibility = hasPackageSpecificCompatibility || hasUniversalCompatibility
                if (!hasCompatibility) return@forEach

                val recommendedMatchesInput =
                    hasPackageSpecificCompatibility &&
                        recommendedVersion?.equals(normalizedVersion, ignoreCase = true) == true
                val score = when {
                    recommendedMatchesInput -> 3
                    hasPackageSpecificCompatibility -> 2
                    hasUniversalCompatibility -> 1
                    else -> 0
                }
                val versionOverride = when {
                    targetsAllVersions -> null
                    recommendedMatchesInput -> null
                    normalizedVersion.isBlank() -> null
                    else -> normalizedVersion
                }
                val candidate = BundleVersionCandidate(
                    bundleUid = bundle.uid,
                    score = score,
                    versionOverride = versionOverride,
                    targetsAllVersions = targetsAllVersions,
                    usesUniversalFallback = !hasPackageSpecificCompatibility && hasUniversalCompatibility
                )
                if (best == null || candidate.score > best!!.score) {
                    best = candidate
                }
            }

            best?.let {
                BundleVersionMatch(
                    bundleUid = it.bundleUid,
                    versionOverride = it.versionOverride,
                    targetsAllVersions = it.targetsAllVersions,
                    usesUniversalFallback = it.usesUniversalFallback
                )
            }
        }

    suspend fun isVersionAllowed(packageName: String, version: String, versionCode: Long? = null) =
        assessVersionSelection(packageName, version, versionCode).isAllowed

    suspend fun assessVersionSelection(
        packageName: String,
        version: String,
        versionCode: Long? = null,
        selectedApp: SelectedApp? = null
    ) =
        withContext(Dispatchers.Default) {
            val bundles = scopedBundleInfoFlow(packageName, version, versionCode, selectedApp).first()
            val match = findBestBundleVersionMatch(bundles, packageName, version)
            val suggestedVersion = suggestedVersionsFor(bundles)[packageName]
            val suggestedVersionCodes = suggestedVersion?.let { targetVersion ->
                bundles.asSequence()
                    .filter { it.bundleType == PatchBundleType.MORPHE }
                    .flatMap { it.patches.asSequence() }
                    .flatMap { it.compatiblePackages.orEmpty().asSequence() }
                    .filter { it.packageName == packageName }
                    .flatMap { it.versionCodes?.get(targetVersion).orEmpty().asSequence() }
                    .toSet()
            }.orEmpty()
            val allowUniversalPatches = prefs.disableUniversalPatchCheck.get()
            val allowIncompatiblePatches = prefs.disablePatchVersionCompatCheck.get()
            val requireSuggestedVersion = prefs.suggestedVersionSafeguard.get()
            val usesUniversalFallback = match?.usesUniversalFallback == true
            val enforceSuggestedVersionSafeguards =
                requireSuggestedVersion && !allowIncompatiblePatches
            val requiresUniversalPatchesEnabled =
                usesUniversalFallback &&
                    !allowUniversalPatches
            val canContinueWithUniversalFallback =
                enforceSuggestedVersionSafeguards &&
                    allowUniversalPatches &&
                    usesUniversalFallback

            val isAllowed = when {
                requiresUniversalPatchesEnabled -> false
                !requireSuggestedVersion -> true
                match == null -> false
                canContinueWithUniversalFallback -> false
                else -> true
            }

            VersionSelectionAssessment(
                isAllowed = isAllowed,
                suggestedVersion = suggestedVersion,
                suggestedVersionCodes = suggestedVersionCodes,
                canContinueWithUniversalFallback = canContinueWithUniversalFallback,
                requiresUniversalPatchesEnabled = requiresUniversalPatchesEnabled,
                missingBuild = bundles.missingBuild()
            )
        }

    /**
     * Get the directory of the [PatchBundleSource] with the specified [uid], creating it if needed.
     */
    private fun directoryOf(uid: Int) = bundlesDir.resolve(uid.toString()).also { it.mkdirs() }

    private fun PatchBundleEntity.load(): PatchBundleSource = load(null)

    private fun PatchBundleEntity.load(stagedMetadata: ExternalBundleMetadata?): PatchBundleSource {
        val dir = directoryOf(uid)
        val actualName =
            name.ifEmpty { app.getString(R.string.patches_name_fallback) }
        val normalizedDisplayName = displayName?.takeUnless { it.isBlank() }

        return when (source) {
            is SourceInfo.Local -> LocalPatchBundle(
                actualName,
                uid,
                normalizedDisplayName,
                createdAt,
                updatedAt,
                null,
                dir,
                enabled
            )
            is SourceInfo.API -> copy(
                source = SourceInfo.Remote(Url(legacyOfficialBundleRegistryUrl(RepositoryBundleSettingsStore.read(dir).usePrereleases)))
            ).load()

            is SourceInfo.Remote -> {
                val repositorySettings = RepositoryBundleSettingsStore.read(dir)
                JsonPatchBundle(
                    actualName,
                    uid,
                    normalizedDisplayName,
                    createdAt,
                    updatedAt,
                    versionHash,
                    null,
                    dir,
                    source.url.toString(),
                    autoUpdate,
                    searchUpdate,
                    lastNotifiedVersion,
                    enabled,
                    repositorySettings.usePrereleases,
                    repositorySettings.useLatest,
                    repositorySettings.useSpecificVersion,
                    repositorySettings.selectedVersion,
                ).let { jsonBundle ->
                    val external = stagedMetadata ?: ExternalBundleMetadataStore.read(dir)
                    val pinnedLegacySidecar = stagedMetadata == null && external != null &&
                        repositorySettings.useSpecificVersion &&
                        ExternalBundleMetadataStore.retainsLegacySelection(dir, uid, source.url.toString(), external)
                    if (external == null || pinnedLegacySidecar) {
                        jsonBundle
                    } else {
                        ExternalGraphqlPatchBundle(
                            actualName,
                            uid,
                            normalizedDisplayName,
                            createdAt,
                            updatedAt,
                            versionHash,
                            null,
                            dir,
                            source.url.toString(),
                            autoUpdate,
                            searchUpdate,
                            lastNotifiedVersion,
                            enabled,
                            external
                        )
                    }
                }
            }
            // PR #35: https://github.com/Jman-Github/Universal-Patch-Manager/pull/35
            is SourceInfo.GitHubPullRequest -> GitHubPullRequestBundle(
                actualName,
                uid,
                normalizedDisplayName,
                createdAt,
                updatedAt,
                versionHash,
                null,
                dir,
                source.url.toString(),
                autoUpdate,
                searchUpdate,
                lastNotifiedVersion,
                enabled
            )
        }
    }

    private suspend fun nextSortOrder(): Int = (dao.maxSortOrder() ?: -1) + 1

    private suspend fun ensureUniqueName(requestedName: String?, excludeUid: Int? = null): String {
        val base = requestedName?.trim().takeUnless { it.isNullOrBlank() }
            ?: app.getString(R.string.patches_name_fallback)

        val existing = dao.all()
            .filterNot { entity -> excludeUid != null && entity.uid == excludeUid }
            .map { it.name.lowercase(Locale.US) }
            .toSet()

        if (base.lowercase(Locale.US) !in existing) return base

        var suffix = 2
        var candidate: String
        do {
            candidate = "$base ($suffix)"
            suffix += 1
        } while (candidate.lowercase(Locale.US) in existing)
        return candidate
    }

    private suspend fun createEntity(
        name: String,
        source: Source,
        autoUpdate: Boolean = false,
        searchUpdate: Boolean = true,
        displayName: String? = null,
        uid: Int? = null,
        sortOrder: Int? = null,
        createdAt: Long? = null,
        updatedAt: Long? = null,
        lastNotifiedVersion: String? = null
    ): PatchBundleEntity {
        val resolvedUid = uid ?: generateUid()
        val existingProps = dao.getProps(resolvedUid)
        val normalizedDisplayName = displayName?.takeUnless { it.isBlank() }
            ?: existingProps?.displayName?.takeUnless { it.isBlank() }

        val normalizedName = ensureUniqueName(name, resolvedUid)
        val assignedSortOrder = when {
            sortOrder != null -> sortOrder
            else -> existingProps?.sortOrder ?: nextSortOrder()
        }
        val now = System.currentTimeMillis()
        val resolvedCreatedAt = createdAt ?: existingProps?.createdAt ?: now
        val resolvedUpdatedAt = updatedAt ?: now
        val resolvedEnabled = existingProps?.enabled ?: true
        val resolvedSearchUpdate = existingProps?.searchUpdate ?: searchUpdate
        val resolvedLastNotifiedVersion = lastNotifiedVersion ?: existingProps?.lastNotifiedVersion
        val entity = PatchBundleEntity(
            uid = resolvedUid,
            name = normalizedName,
            displayName = normalizedDisplayName,
            versionHash = null,
            source = source,
            autoUpdate = autoUpdate,
            searchUpdate = resolvedSearchUpdate,
            lastNotifiedVersion = resolvedLastNotifiedVersion,
            enabled = resolvedEnabled,
            sortOrder = assignedSortOrder,
            createdAt = resolvedCreatedAt,
            updatedAt = resolvedUpdatedAt
        )
        dao.upsert(entity)
        return entity
    }

    /**
     * Updates a patch bundle in the database. Do not use this outside an action.
     */
    private suspend fun updateDb(
        uid: Int,
        block: (PatchBundleProperties) -> PatchBundleProperties
    ) {
        val previous = dao.getProps(uid)!!
        val new = block(previous)
        dao.upsert(
            PatchBundleEntity(
                uid = uid,
                name = new.name,
                displayName = new.displayName?.takeUnless { it.isBlank() },
                versionHash = new.versionHash,
                source = new.source,
                autoUpdate = new.autoUpdate,
                searchUpdate = new.searchUpdate,
                lastNotifiedVersion = new.lastNotifiedVersion,
                enabled = new.enabled,
                sortOrder = new.sortOrder,
                createdAt = new.createdAt,
                updatedAt = new.updatedAt
            )
        )
    }

    suspend fun reset() = withTrackedReload {
        dispatchAction("Reset") { state ->
            dao.reset()
            state.sources.keys.forEach { directoryOf(it).deleteRecursively() }
            doReload()
        }
    }

    private suspend fun toast(@StringRes id: Int, vararg args: Any?) =
        withContext(Dispatchers.Main) { app.toast(app.getString(id, *args)) }

    private data class UpdateRequest(
        val force: Boolean,
        val showToast: Boolean,
        val allowUnsafeNetwork: Boolean,
        val showProgress: Boolean,
        val onPerBundleProgress: ((bundle: RemotePatchBundle, bytesRead: Long, bytesTotal: Long?) -> Unit)?,
        val predicate: (bundle: RemotePatchBundle) -> Boolean,
    )

    private fun mergeUpdateRequests(requests: List<UpdateRequest>): UpdateRequest {
        val callbacks = requests.mapNotNull { it.onPerBundleProgress }
        val mergedCallback: ((RemotePatchBundle, Long, Long?) -> Unit)? = if (callbacks.isEmpty()) {
            null
        } else {
            { bundle, read, total -> callbacks.forEach { it(bundle, read, total) } }
        }
        return UpdateRequest(
            force = requests.any { it.force },
            showToast = requests.any { it.showToast },
            allowUnsafeNetwork = requests.any { it.allowUnsafeNetwork },
            showProgress = requests.any { it.showProgress },
            onPerBundleProgress = mergedCallback,
            predicate = { bundle -> requests.any { it.predicate(bundle) } }
        )
    }

    private suspend fun enqueueUpdateRequest(request: UpdateRequest) {
        updateStateMutex.withLock {
            pendingUpdateRequests += request
        }
    }

    private suspend fun drainPendingUpdateRequests(): UpdateRequest? {
        return updateStateMutex.withLock {
            if (pendingUpdateRequests.isEmpty()) return@withLock null
            val drained = pendingUpdateRequests.toList()
            pendingUpdateRequests.clear()
            mergeUpdateRequests(drained)
        }
    }

    // Enter the cleanup block even if cancellation arrives before the job is dispatched.
    @OptIn(DelicateCoroutinesApi::class)
    private fun launchRemoteUpdateJob(request: UpdateRequest): Job = scope.launch(start = CoroutineStart.ATOMIC) {
        try {
            coroutineContext.ensureActive()
            performRemoteUpdate(
                force = request.force,
                showToast = request.showToast,
                allowUnsafeNetwork = request.allowUnsafeNetwork,
                showProgress = request.showProgress,
                onPerBundleProgress = request.onPerBundleProgress,
                onBundleUpdated = null,
                predicate = request.predicate
            )
        } finally {
            finishRemoteUpdateJob(coroutineContext.job)
        }
    }

    private suspend fun finishRemoteUpdateJob(owner: Job) = withContext(NonCancellable) {
        updateJobMutex.withLock {
            if (updateJob != null && updateJob != owner) return@withLock
            val next = drainPendingUpdateRequests()
            updateJob = next?.let(::launchRemoteUpdateJob)
        }
    }

    suspend fun disable(vararg bundles: PatchBundleSource) {
        val toggledUids = bundles.map(PatchBundleSource::uid).toIntArray()
        dispatchAction("Disable (${bundles.map { it.uid }.joinToString(",")})") { state ->
            bundles.forEach { bundle ->
                updateDb(bundle.uid) { it.copy(enabled = !it.enabled) }
            }

            val toggledUids = bundles.map(PatchBundleSource::uid).toSet()
            val sources = state.sources.mutate { map ->
                toggledUids.forEach { uid ->
                    map[uid] = map[uid]?.let { src -> src.copy(enabled = !src.enabled) } ?: return@forEach
                }
            }
            val info = state.info.mutate { map ->
                toggledUids.forEach { uid ->
                    val enabled = sources[uid]?.enabled ?: return@forEach
                    map[uid] = map[uid]?.copy(enabled = enabled) ?: return@forEach
                }
            }
            val ineligibleUids = toggledUids.filterTo(mutableSetOf()) { uid ->
                (sources[uid] as? RemotePatchBundle)?.isManualUpdateEligible() != true
            }
            if (ineligibleUids.isNotEmpty()) {
                manualUpdateInfoFlow.update { current -> current - ineligibleUids }
            }

            state.copy(sources = sources, info = info)
        }
        if (toggledUids.isNotEmpty()) checkManualUpdates(*toggledUids)
    }

    suspend fun setEnabledStates(states: Map<Int, Boolean>) {
        var changedUids = emptySet<Int>()
        dispatchAction("Set bundle enabled states") { state ->
            val updates = states.filter { (uid, enabled) ->
                state.sources[uid]?.enabled != enabled
            }
            if (updates.isEmpty()) return@dispatchAction state
            changedUids = updates.keys

            updates.forEach { (uid, enabled) ->
                updateDb(uid) { it.copy(enabled = enabled) }
            }

            val sources = state.sources.mutate { map ->
                updates.forEach { (uid, enabled) ->
                    map[uid] = map[uid]?.copy(enabled = enabled) ?: return@forEach
                }
            }
            val info = state.info.mutate { map ->
                updates.forEach { (uid, enabled) ->
                    map[uid] = map[uid]?.copy(enabled = enabled) ?: return@forEach
                }
            }
            val ineligibleUids = updates.keys.filterTo(mutableSetOf()) { uid ->
                (sources[uid] as? RemotePatchBundle)?.isManualUpdateEligible() != true
            }
            if (ineligibleUids.isNotEmpty()) {
                manualUpdateInfoFlow.update { current -> current - ineligibleUids }
            }

            state.copy(sources = sources, info = info)
        }
        if (changedUids.isNotEmpty()) checkManualUpdates(*changedUids.toIntArray())
    }

    suspend fun remove(vararg bundles: PatchBundleSource) =
        dispatchAction("Remove (${bundles.map { it.uid }.joinToString(",")})") { state ->
            val removedUids = bundles.map(PatchBundleSource::uid).toSet()
            removedUids.forEach(loadGuard::forget)
            bundles.forEach {
                dao.remove(it.uid)
                directoryOf(it.uid).deleteRecursively()
            }

            manualUpdateInfoFlow.update { current -> current - removedUids }

            val (affectedCount, remaining) = cancelRemoteUpdates(removedUids)
            updateProgressAfterRemoval(affectedCount, remaining)

            val sources = state.sources.mutate { map ->
                removedUids.forEach(map::remove)
            }
            val info = state.info.mutate { map ->
                removedUids.forEach(map::remove)
            }

            state.copy(sources = sources, info = info)
        }

    enum class DisplayNameUpdateResult {
        SUCCESS,
        NO_CHANGE,
        DUPLICATE,
        NOT_FOUND
    }

    suspend fun setDisplayName(uid: Int, displayName: String?): DisplayNameUpdateResult {
        val normalized = displayName?.trim()?.takeUnless { it.isEmpty() }

        // Serialize the read and write with selection commits. A stale whole-row upsert
        // could otherwise restore the previous endpoint after a successful download.
        var result: kotlin.Result<DisplayNameUpdateResult>? = null
        dispatchAction("Set display name ($uid)") { state ->
            val change = runCatching {
                val props = dao.getProps(uid) ?: return@runCatching DisplayNameUpdateResult.NOT_FOUND
                when {
                    normalized == props.displayName?.trim() -> DisplayNameUpdateResult.NO_CHANGE
                    normalized != null && dao.hasDisplayNameConflict(uid, normalized) -> DisplayNameUpdateResult.DUPLICATE
                    else -> {
                        updateDb(uid) { it.copy(displayName = normalized) }
                        DisplayNameUpdateResult.SUCCESS
                    }
                }
            }
            result = change
            when (change.getOrNull()) {
                DisplayNameUpdateResult.SUCCESS, DisplayNameUpdateResult.NO_CHANGE -> {
                    val src = state.sources[uid] ?: return@dispatchAction state
                    state.copy(sources = state.sources.put(uid, src.copy(displayName = normalized)))
                }
                else -> state
            }
        }
        return checkNotNull(result).getOrThrow()
    }

    suspend fun updateRemoteEndpoint(
        src: RemotePatchBundle,
        newUrl: String,
        onProgress: PatchBundleDownloadProgress? = null,
        discoverySettings: RepositoryBundleSettings? = null,
        allowMeteredOnce: Boolean = false,
    ): Boolean = scope.async {
        // The accepted change and its download must survive the details screen closing.
        // Return failures to the caller without cancelling the repository's store scope.
        runCatching { updateRemoteEndpointInternal(src, newUrl, onProgress, discoverySettings, allowMeteredOnce) }
    }.await().getOrThrow()

    private suspend fun updateRemoteEndpointInternal(
        src: RemotePatchBundle,
        newUrl: String,
        onProgress: PatchBundleDownloadProgress?,
        discoverySettings: RepositoryBundleSettings?,
        allowMeteredOnce: Boolean,
    ): Boolean {
        val normalizedUrl = try {
            normalizeRemoteBundleUrl(newUrl)
        } catch (e: IllegalArgumentException) {
            withContext(Dispatchers.Main) {
                app.toast(e.message ?: "Invalid bundle URL")
            }
            return false
        }

        if (discoverySettings != null) {
            return updateDiscoveryReleaseSelection(src, normalizedUrl, discoverySettings, onProgress, allowMeteredOnce)
        }

        var endpointChanged = false
        withRemoteUpdateReservation(onQueued = ::notifyQueuedBundleSetting) {
            dispatchAction("Update bundle url (${src.uid})") { state ->
                val currentSource = state.sources[src.uid] as? RemotePatchBundle
                    ?: return@dispatchAction state
                recoverSelections(src.uid)
                if (normalizedUrl == currentSource.endpoint) {
                    if (discoverySettings != null) {
                        RepositoryBundleSettingsStore.write(directoryOf(src.uid), discoverySettings)
                        // Retry if the previous download failed after saving the endpoint.
                        endpointChanged = true
                    }
                    return@dispatchAction state
                }
                val props = dao.getProps(src.uid) ?: return@dispatchAction state
                val now = System.currentTimeMillis()
                changelogHistoryMutex.withLock {
                    changelogStore(src.uid).clear()
                }
                if (discoverySettings != null) {
                    RepositoryBundleSettingsStore.write(directoryOf(src.uid), discoverySettings)
                } else {
                    ExternalBundleMetadataStore.clear(directoryOf(src.uid))
                    RepositoryBundleSettingsStore.clear(directoryOf(src.uid))
                }
                updateDb(src.uid) {
                    it.copy(
                        source = SourceInfo.from(normalizedUrl),
                        versionHash = null,
                        lastNotifiedVersion = null,
                        updatedAt = now
                    )
                }
                val updatedProps = props.copy(
                    source = SourceInfo.from(normalizedUrl),
                    versionHash = null,
                    lastNotifiedVersion = null,
                    updatedAt = now
                )
                val entity = PatchBundleEntity(
                    uid = src.uid,
                    name = updatedProps.name,
                    displayName = updatedProps.displayName,
                    versionHash = updatedProps.versionHash,
                    source = updatedProps.source,
                    autoUpdate = updatedProps.autoUpdate,
                    searchUpdate = updatedProps.searchUpdate,
                    lastNotifiedVersion = updatedProps.lastNotifiedVersion,
                    enabled = updatedProps.enabled,
                    sortOrder = updatedProps.sortOrder,
                    createdAt = updatedProps.createdAt,
                    updatedAt = updatedProps.updatedAt
                )
                val updatedSource = entity.load()
                if (updatedSource is JsonPatchBundle) updatedSource.rememberInstalledRepository(currentSource.endpoint)
                // The new link is another source: the signer pinned for the old one says nothing about it
                updatedSource.resetTrustedSigner()
                manualUpdateInfoFlow.update { current -> current - src.uid }
                endpointChanged = true
                State(
                    sources = state.sources.put(src.uid, updatedSource),
                    info = state.info.remove(src.uid)
                )
            }
        }
        if (!endpointChanged) return false

        val updatedSource = store.state.value.sources[src.uid] as? RemotePatchBundle ?: return true
        val progressNotification =
            downloadProgressNotifier.begin(bundleImportLabel(updatedSource.endpoint, progressLabelFor(updatedSource)))
        val updated = try {
            updateNow(
                force = true,
                showToast = true,
                onPerBundleProgress = { bundle, bytesRead, bytesTotal ->
                    if (bundle.uid == updatedSource.uid) {
                        progressNotification.update(bytesRead, bytesTotal)
                        onProgress?.invoke(bytesRead, bytesTotal)
                    }
                }
            ) { it.uid == updatedSource.uid }
        } catch (error: CancellationException) {
            progressNotification.cancel()
            throw error
        } catch (error: Exception) {
            progressNotification.fail()
            throw error
        }
        if (updated) progressNotification.complete() else progressNotification.fail()
        return true
    }

    /** Preserve the active Discovery endpoint until its replacement has downloaded successfully. */
    private suspend fun updateDiscoveryReleaseSelection(
        source: RemotePatchBundle,
        endpoint: String,
        settings: RepositoryBundleSettings,
        onProgress: PatchBundleDownloadProgress?,
        allowMeteredOnce: Boolean,
    ): Boolean = withRemoteUpdateReservation(onQueued = ::notifyQueuedBundleSetting) {
        recoverSelections()
        val uid = source.uid
        val props = dao.getProps(uid) ?: return@withRemoteUpdateReservation false
        if (props.source != SourceInfo.from(source.endpoint)) {
            // Recovery may have resolved a previously unreadable commit. Reject stale
            // consent, but let the picker observe the current row on its next attempt.
            dispatchAction("Reconcile discovery selection ($uid)") { state ->
                val live = state.sources[uid] as? RemotePatchBundle
                if (live?.endpoint == source.endpoint) withTrackedReload { doReload(setOf(uid)) } else state
            }
            return@withRemoteUpdateReservation false
        }
        val candidate = PatchBundleEntity(
            uid = uid, name = props.name, displayName = props.displayName,
            versionHash = props.versionHash, source = SourceInfo.from(endpoint),
            autoUpdate = props.autoUpdate, searchUpdate = props.searchUpdate,
            lastNotifiedVersion = props.lastNotifiedVersion, enabled = props.enabled,
            sortOrder = props.sortOrder, createdAt = props.createdAt, updatedAt = props.updatedAt
        ).load() as? ExternalGraphqlPatchBundle ?: return@withRemoteUpdateReservation false
        candidate.stageReleaseSelection(source.endpoint)
        try {
            performRemoteUpdate(
                force = true, showToast = true, allowUnsafeNetwork = allowMeteredOnce,
                showProgress = true,
                onPerBundleProgress = onProgress?.let { callback ->
                    { _: RemotePatchBundle, bytes: Long, total: Long? -> callback(bytes, total) }
                },
                onBundleUpdated = null, predicate = { it.uid == uid }, refreshMetadata = true,
                selectionOverrides = mapOf(uid to candidate), discoverySelections = mapOf(uid to settings)
            ).updated
        } finally {
            candidate.discardReleaseSelection()
        }
    }

    suspend fun updateTimestamps(src: PatchBundleSource, createdAt: Long?, updatedAt: Long?) {
        if (createdAt == null && updatedAt == null) return

        dispatchAction("Update timestamps (${src.uid})") { state ->
            val currentSource = state.sources[src.uid] ?: return@dispatchAction state
            // Restore can change either timestamp without publishing a new archive.
            // Resolve the pending commit against the untouched row first.
            recoverSelections(src.uid)
            updateDb(src.uid) {
                it.copy(
                    createdAt = createdAt ?: it.createdAt,
                    updatedAt = updatedAt ?: it.updatedAt
                )
            }

            state.copy(
                sources = state.sources.put(
                    src.uid,
                    currentSource.copy(
                        createdAt = createdAt ?: currentSource.createdAt,
                        updatedAt = updatedAt ?: currentSource.updatedAt
                    )
                )
            )
        }
    }

    suspend fun createLocal(
        expectedSize: Long? = null,
        sourceNameHint: String? = null,
        createStream: suspend () -> InputStream
    ) {
        var copyTotal: Long? = expectedSize?.takeIf { it > 0L }
        var copyRead = 0L
        var displayName: String? = null
        enqueueLocalImport()
        localImportMutex.withLock {
            val baseProcessed = localImportBaseSteps()
            try {
                setLocalImportProgress(
                    baseProcessed = baseProcessed,
                    offset = 0,
                    displayName = displayName,
                    phase = BundleImportPhase.Downloading,
                    bytesRead = 0L,
                    bytesTotal = null,
                )

                var replacedUid: Int? = null
                val tempFile = withContext(Dispatchers.IO) {
                    File.createTempFile("local_bundle", ".jar", app.cacheDir)
                }
                try {
                    val sha256 = MessageDigest.getInstance("SHA-256")
                    withContext(Dispatchers.IO) {
                        tempFile.outputStream().use { output ->
                            createStream().use { input ->
                                if (copyTotal == null) {
                                    copyTotal = when (input) {
                                        is FileInputStream -> runCatching { input.channel.size() }.getOrNull()
                                        else -> runCatching { input.available().takeIf { it > 0 }?.toLong() }.getOrNull()
                                    }
                                }
                                setLocalImportProgress(
                                    baseProcessed = baseProcessed,
                                    offset = 0,
                                    displayName = displayName,
                                    phase = BundleImportPhase.Downloading,
                                    bytesRead = 0L,
                                    bytesTotal = copyTotal,
                                )

                                val buffer = ByteArray(256 * 1024)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                    sha256.update(buffer, 0, read)
                                    copyRead += read
                                    setLocalImportProgress(
                                        baseProcessed = baseProcessed,
                                        offset = 0,
                                        displayName = displayName,
                                        phase = BundleImportPhase.Downloading,
                                        bytesRead = copyRead,
                                        bytesTotal = copyTotal,
                                    )
                                }
                            }
                        }
                    }
                    val precomputedDigest = sha256.digest()
                    if (copyTotal == null && copyRead > 0L) {
                        copyTotal = copyRead
                    }

                    val manifestName = runCatching {
                        PatchBundle(tempFile.absolutePath).manifestAttributes?.name
                    }.getOrNull()?.takeUnless { it.isNullOrBlank() }

                    val uid = stableLocalUid(manifestName, tempFile, precomputedDigest)
                    val existingProps = dao.getProps(uid)
                    displayName = (manifestName ?: existingProps?.name).orEmpty()

                    val replaceTotal = tempFile.length().takeIf { it > 0L } ?: copyTotal
                    setLocalImportProgress(
                        baseProcessed = baseProcessed,
                        offset = 1,
                        displayName = displayName,
                        phase = BundleImportPhase.Processing,
                        bytesRead = 0L,
                        bytesTotal = replaceTotal,
                    )

                    val localBundle = LocalPatchBundle(
                        displayName, uid, existingProps?.displayName, null, null, null, directoryOf(uid), true
                    )
                    val reseam = ReseamBundleFormat.isCandidate(tempFile, sourceNameHint)
                    val fileHint = if (reseam) "bundle.reseam" else sourceNameHint
                    try {
                        require(!reseam || ReseamBundleFormat.isBundle(tempFile)) {
                            "Invalid Reseam bundle."
                        }
                        val moved = localBundle.replaceFromTempFile(
                            tempFile,
                            totalBytes = replaceTotal
                        ) { read, total ->
                            setLocalImportProgress(
                                baseProcessed = baseProcessed,
                                offset = 1,
                                displayName = displayName,
                                phase = BundleImportPhase.Processing,
                                bytesRead = read,
                                bytesTotal = total,
                            )
                        }
                        if (!moved) {
                            tempFile.inputStream().use { patches ->
                                localBundle.replace(
                                    patches,
                                    totalBytes = replaceTotal
                                ) { read, total ->
                                    setLocalImportProgress(
                                        baseProcessed = baseProcessed,
                                        offset = 1,
                                        displayName = displayName,
                                        phase = BundleImportPhase.Processing,
                                        bytesRead = read,
                                        bytesTotal = total,
                                    )
                                }
                            }
                        }
                        replacedUid = uid
                        writeLocalBundleHint(uid, fileHint)
                        createEntity(
                            name = manifestName ?: existingProps?.name.orEmpty(),
                            source = SourceInfo.Local,
                            uid = uid,
                            displayName = existingProps?.displayName
                        )
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.e(tag, "Got exception while importing bundle", e)
                        withContext(Dispatchers.Main) {
                            app.toast(app.getString(R.string.patches_replace_fail, e.simpleMessage()))
                        }


                    }
                } finally {
                    tempFile.delete()
                }
                setLocalImportProgress(
                    baseProcessed = baseProcessed,
                    offset = LOCAL_IMPORT_STEPS - 1,
                    displayName = displayName,
                    phase = BundleImportPhase.Finalizing,
                    bytesRead = 0L,
                    bytesTotal = null,
                )
                withTrackedReload {
                    dispatchAction("Add bundle") { doReload(setOfNotNull(replacedUid)) }
                }
                setLocalImportProgress(
                    baseProcessed = baseProcessed,
                    offset = LOCAL_IMPORT_STEPS,
                    displayName = displayName,
                    phase = BundleImportPhase.Finalizing,
                    bytesRead = 0L,
                    bytesTotal = null,
                )
            } finally {
                completeLocalImport()
            }
        }
    }

    private fun stableLocalUid(manifestName: String?, file: File, precomputedDigest: ByteArray? = null): Int {
        val digest = precomputedDigest?.let { MessageDigest.getInstance("SHA-256").also { d -> d.update(it) } }
            ?: MessageDigest.getInstance("SHA-256").also { d ->
                val hashedFile = runCatching {
                    file.inputStream().use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            d.update(buffer, 0, read)
                        }
                    }
                }.isSuccess

                if (!hashedFile) {
                    val normalizedName = manifestName?.trim()?.takeUnless(String::isEmpty)
                    if (normalizedName != null) {
                        d.update("local:name".toByteArray(StandardCharsets.UTF_8))
                        d.update(normalizedName.lowercase(Locale.US).toByteArray(StandardCharsets.UTF_8))
                    } else {
                        d.update(file.absolutePath.toByteArray(StandardCharsets.UTF_8))
                    }
                }
            }

        val raw = ByteBuffer.wrap(digest.digest(), 0, 4).order(ByteOrder.BIG_ENDIAN).int
        return if (raw != 0) raw else 1
    }

    suspend fun createRemote(
        url: String,
        searchUpdate: Boolean,
        autoUpdate: Boolean,
        usePrereleases: Boolean = false,
        useLatest: Boolean = false,
        createdAt: Long? = null,
        updatedAt: Long? = null,
        showInAppProgress: Boolean = false,
        importLabel: String? = null,
        onProgress: PatchBundleDownloadProgress? = null,
        useSpecificVersion: Boolean = false,
        selectedVersion: ReVancedAsset? = null,
        keepDownloadedRelease: Boolean = false,
    ): RemotePatchBundle? {
        val normalizedUrl = try {
            normalizeRemoteBundleUrl(url)
        } catch (e: IllegalArgumentException) {
            withContext(Dispatchers.Main) {
                app.toast(e.message ?: "Invalid bundle URL")
            }
            return null
        }

        val entity = createEntity(
            "",
            SourceInfo.from(normalizedUrl),
            autoUpdate,
            searchUpdate = searchUpdate,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
        if (usePrereleases || useLatest || useSpecificVersion || selectedVersion != null) {
            RepositoryBundleSettingsStore.write(
                directoryOf(entity.uid),
                RepositoryBundleSettings(
                    usePrereleases = usePrereleases,
                    useLatest = useLatest,
                    useSpecificVersion = useSpecificVersion,
                    selectedVersion = selectedVersion,
                )
            )
        }
        val src = entity.load() as RemotePatchBundle
        // Register before publication so even a concurrent refresh can hand off the selection.
        // A new publisher at the same UID is not the source the importer created.
        return pendingDownloads.track(mapOf(src.uid to src.downloadSelectionKey)) { requested ->
            dispatchAction("Add bundle ($url)") { state ->
                state.copy(sources = state.sources.put(src.uid, src))
            }
            withTimeoutOrNull(2_000) {
                sources.first { list -> list.any { it.uid == src.uid } }
            }

            val progressNotification = downloadProgressNotifier.begin(
                importLabel ?: bundleImportLabel(normalizedUrl).let { label ->
                    if (label.equals("patches patch bundle", ignoreCase = true) ||
                        label.equals("patch patch bundle", ignoreCase = true)
                    ) app.getString(R.string.patch_bundle_download_title) else label
                }
            )
            val updated = try {
                updateNow(
                    showProgress = showInAppProgress,
                    onPerBundleProgress = { bundle, bytesRead, bytesTotal ->
                        if (bundle.uid == src.uid) {
                            progressNotification.update(bytesRead, bytesTotal)
                            onProgress?.invoke(bytesRead, bytesTotal)
                        }
                    },
                    keepDownloadedRelease = keepDownloadedRelease,
                    predicate = { requested.matches(it.uid, it.downloadSelectionKey) }
                )
            } catch (error: CancellationException) {
                progressNotification.cancel()
                throw error
            } catch (error: Exception) {
                progressNotification.fail()
                throw error
            }
            if (updated) progressNotification.complete() else progressNotification.fail()
            (store.state.value.sources[src.uid] as? RemotePatchBundle)?.takeIf {
                requested.matches(it.uid, it.downloadSelectionKey)
            }
        }
    }

    suspend fun createRemoteFromDiscovery(
        bundle: ExternalBundleSnapshot,
        searchUpdate: Boolean,
        autoUpdate: Boolean,
        preferLatestAcrossChannels: Boolean = false,
        onProgress: PatchBundleDownloadProgress? = null,
    ) {
        if (bundle.isBundleV3) {
            toast(R.string.catalog_unsupported_format)
            return
        }
        val downloadUrl = bundle.downloadUrl?.trim()?.takeIf { it.isNotBlank() }
        val rawUrl = externalBundleEndpoint(bundle, preferLatestAcrossChannels).trim()
        if (rawUrl.isBlank() || downloadUrl == null) {
            toast(R.string.patch_bundle_discovery_error)
            return
        }

        val validatedUrl = try {
            validateDiscoveryBundleUrl(rawUrl)
        } catch (e: IllegalArgumentException) {
            withContext(Dispatchers.Main) { app.toast(e.message ?: "Invalid bundle URL") }
            return
        }

        val metadata = bundle.toExternalBundleMetadata(
            prerelease = if (preferLatestAcrossChannels) null else bundle.isPrerelease
        )

        // Reserve before publishing the source. An automatic check can otherwise replace
        // a historical selection with the latest release before the first download.
        withRemoteUpdateReservation {
            val uid = generateUid()
            check(dao.getProps(uid) == null && !bundlesDir.resolve(uid.toString()).exists())
            val source = SourceInfo.from(validatedUrl)
            // Room must never expose a moving endpoint without the initial selection.
            ExternalBundleMetadataStore.write(directoryOf(uid), metadata.copy(pendingDiscoveryEndpoint = source.toString()))
            val entity = createEntity(
                "",
                source,
                autoUpdate,
                searchUpdate = searchUpdate,
                uid = uid
            )

            val src = entity.load() as RemotePatchBundle
            dispatchAction("Add bundle (${bundle.bundleId})") { state ->
                state.copy(sources = state.sources.put(src.uid, src))
            }
            withTimeoutOrNull(2_000) {
                sources.first { list -> list.any { it.uid == src.uid } }
            }
            val progressNotification = downloadProgressNotifier.begin(
                discoveryImportLabel(bundle, preferLatestAcrossChannels)
            )
            val updated = try {
                performRemoteUpdate(
                    force = false, showToast = false, allowUnsafeNetwork = false, showProgress = false,
                    onPerBundleProgress = { bundleSrc, bytesRead, bytesTotal ->
                        if (bundleSrc.uid == src.uid) {
                            progressNotification.update(bytesRead, bytesTotal)
                            onProgress?.invoke(bytesRead, bytesTotal)
                        }
                    },
                    onBundleUpdated = null, predicate = { it.uid == src.uid }
                ).updated
            } catch (error: CancellationException) {
                progressNotification.cancel()
                throw error
            } catch (error: Exception) {
                progressNotification.fail()
                throw error
            }
            if (updated) progressNotification.complete() else progressNotification.fail()
        }
    }

    private fun externalBundleEndpoint(
        bundle: ExternalBundleSnapshot,
        preferLatestAcrossChannels: Boolean = false
    ): String {
        val owner = bundle.ownerName.trim()
        val repo = bundle.repoName.trim()
        val sourceUrl = bundle.sourceUrl.trim().takeIf { it.isNotBlank() }
            ?: if (owner.isNotBlank() && repo.isNotBlank()) "https://github.com/$owner/$repo" else ""
        val host = bundle.apiHost.takeIf(ExternalBundlesEndpoints::isExternalBundlesHost)
            ?: ExternalBundlesEndpoints.REGISTRY_HOST
        ExternalBundlesEndpoints.latestBundleUrl(
            host = host,
            sourceUrl = sourceUrl,
            prerelease = if (preferLatestAcrossChannels) null else bundle.isPrerelease
        )?.let { return it }
        return externalBundleEndpoint(bundle.bundleId, host)
    }

    private fun externalBundleEndpoint(bundleId: Int, apiHost: String): String {
        val host = apiHost.takeIf(ExternalBundlesEndpoints::isExternalBundlesHost)
            ?: ExternalBundlesEndpoints.REGISTRY_HOST
        return "https://$host/bundles/id?id=$bundleId"
    }

    private fun validateRemoteBundleUrl(input: String): String {
        val trimmed = input.trim()
        val parsed = try {
            Url(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid bundle URL: ${e.message ?: trimmed}")
        }

        val pathNoQuery = parsed.encodedPath.substringBefore('?').substringBefore('#')
        val isJson = pathNoQuery.endsWith(".json", ignoreCase = true)
        val host = parsed.host.lowercase(Locale.US)
        val isExternalBundlesHost = ExternalBundlesEndpoints.isExternalBundlesHost(host)
        val isExternalBundlesEndpoint = isExternalBundlesHost &&
            ExternalBundlesEndpoints.isBundleApiPath(pathNoQuery)
        if (!isJson && !isExternalBundlesEndpoint) {
            throw IllegalArgumentException(
                app.getString(R.string.patch_bundle_url_invalid_json_or_external)
            )
        }

        val query = parsed.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        val scheme = if (parsed.protocol.name.equals("https", ignoreCase = true)) "https" else "http"
        return "$scheme://${parsed.host}${parsed.encodedPath}$query"
    }

    private fun validateDiscoveryBundleUrl(input: String): String {
        val trimmed = input.trim()
        val parsed = try {
            Url(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid bundle URL: ${e.message ?: trimmed}")
        }

        val host = parsed.host.lowercase(Locale.US)
        val isExternalBundlesHost = ExternalBundlesEndpoints.isExternalBundlesHost(host)
        if (!isExternalBundlesHost) {
            throw IllegalArgumentException(
                app.getString(R.string.patch_bundle_url_invalid_external)
            )
        }

        val query = parsed.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        val scheme = if (parsed.protocol.name.equals("https", ignoreCase = true)) "https" else "http"
        return "$scheme://${parsed.host}${parsed.encodedPath}$query"
    }

    private fun normalizeRemoteBundleUrl(input: String): String {
        val trimmed = input.trim()
        val parsed = try {
            Url(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid bundle URL: ${e.message ?: trimmed}")
        }

        morpheAddSourceRepositoryUrl(parsed)?.let { repositoryUrl ->
            return normalizeRemoteBundleUrl(repositoryUrl)
        }

        // Preserve authority: never normalize an alternate port or URL with userinfo
        // into a source on an origin the user authorized for a GitLab credential.
        val inputOrigin = validatedGitLabImportUri(trimmed, parsed) {
            app.getString(R.string.patch_bundle_url_gitlab_https_required)
        }?.let { uri ->
            if (parsed.encodedPath.startsWith("/api/v4/projects/")) {
                return requireNotNull(gitLabProjectApiManifestUrl(uri)) {
                    app.getString(R.string.patch_bundle_url_invalid_json_or_external)
                }
            }
            "${uri.scheme.lowercase()}://${uri.rawAuthority}"
        }
        val gitLabOrigin = inputOrigin.takeIf { parsed.host.equals("gitlab.com", true) }
        repositoryManifestUrl(parsed, gitLabOrigin)?.let { manifestUrl ->
            return manifestUrl
        }
        customGitRepositoryUrl(trimmed)?.let { return it }

        var host = parsed.host
        var pathSegments = parsed.encodedPath.trim('/').split('/').filter { it.isNotBlank() }

        // Allow GitHub pull request URLs untouched (handled separately by Source.from / GitHubPullRequestBundle).
        if (host.equals("github.com", ignoreCase = true) &&
            pathSegments.size >= 3 &&
            pathSegments[2] == "pull"
        ) {
            val scheme = if (parsed.protocol.name.equals("https", ignoreCase = true)) "https" else "http"
            val basePath = "/" + pathSegments.joinToString("/")
            val query = parsed.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
            return "$scheme://$host$basePath$query"
        }

        if (host.equals("github.com", ignoreCase = true) && pathSegments.size >= 4 && pathSegments[2] == "blob") {
            // https://github.com/{owner}/{repo}/blob/{branch}/path -> raw.githubusercontent.com/{owner}/{repo}/{branch}/path
            val owner = pathSegments[0]
            val repo = pathSegments[1]
            val branchAndPath = pathSegments.drop(3)
            host = "raw.githubusercontent.com"
            pathSegments = listOf(owner, repo) + branchAndPath
        }

        if (gitLabOrigin != null) {
            gitLabBlobUrlToRawUrl(pathSegments, gitLabOrigin)?.let { raw ->
                return parsed.encodedQuery.takeIf { it.isNotEmpty() }?.let { "$raw?$it" } ?: raw
            }
        }

        val normalizedPath = "/" + pathSegments.joinToString("/")
        val pathNoQuery = normalizedPath.substringBefore('?').substringBefore('#')
        if (ExternalBundlesEndpoints.isExternalBundlesHost(host)) {
            if (ExternalBundlesEndpoints.isBundleApiPath(pathNoQuery)) {
                val query = parsed.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
                return "https://$host$normalizedPath$query"
            }
        }
        val isJson = pathNoQuery.endsWith(".json", ignoreCase = true)
        if (!isJson) {
            throw IllegalArgumentException(
                app.getString(R.string.patch_bundle_url_invalid_json_or_external)
            )
        }

        return normalizedJsonManifestUrl(parsed, host, normalizedPath, inputOrigin)
    }

    private fun morpheAddSourceRepositoryUrl(parsed: Url): String? {
        val host = parsed.host.lowercase(Locale.US)
        val path = parsed.encodedPath.substringBefore('?').substringBefore('#')
        if (host != "morphe.software" || path != "/add-source") return null

        parsed.parameters["github"]
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { return repositoryUrlFromMorpheParameter(it, "github.com") }

        parsed.parameters["gitlab"]
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { return repositoryUrlFromMorpheParameter(it, "gitlab.com") }

        return null
    }

    private fun repositoryUrlFromMorpheParameter(value: String, defaultHost: String): String {
        val trimmed = value.trim().removePrefix("@").trim('/')
        if (trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
        ) {
            return trimmed
        }

        val lower = trimmed.lowercase(Locale.US)
        val repositoryPath = when {
            lower.startsWith("$defaultHost/") -> trimmed.substring(defaultHost.length + 1)
            lower.startsWith("www.$defaultHost/") -> trimmed.substring(defaultHost.length + 5)
            else -> trimmed
        }.trim('/')

        return "https://$defaultHost/$repositoryPath"
    }

    private fun repositoryManifestUrl(parsed: Url, gitLabOrigin: String?): String? {
        val host = parsed.host.lowercase(Locale.US)
        val pathSegments = parsed.encodedPath.trim('/').split('/').filter { it.isNotBlank() }
        return when (host) {
            "github.com" -> gitHubRepositoryManifestUrl(pathSegments)
            "gitlab.com" -> gitLabOrigin?.let { gitLabRepositoryManifestUrl(pathSegments, it, parsed.encodedQuery) }
            else -> null
        }
    }

    private fun gitLabBlobUrlToRawUrl(pathSegments: List<String>, origin: String): String? {
        val markerIndex = pathSegments.indexOf("-")
        if (markerIndex < 0) return null
        val repoSegments = pathSegments.take(markerIndex)
        if (repoSegments.size < 2) return null
        val mode = pathSegments.getOrNull(markerIndex + 1)
        if (mode != "blob") return null
        val branchAndPath = pathSegments.drop(markerIndex + 2)
        if (branchAndPath.size < 2) return null
        val ref = branchAndPath.first()
        val filePath = branchAndPath.drop(1).joinToString("/")
        if (!filePath.endsWith(".json", ignoreCase = true)) return null
        return "$origin/${repoSegments.joinToString("/")}/-/raw/$ref/$filePath"
    }


    suspend fun RemotePatchBundle.setAutoUpdate(
        value: Boolean, userInitiated: Boolean = false, checkUpdates: Boolean = true
    ) {
        dispatchAction("Set auto update ($name, $value)") { state ->
            updateDb(uid) { it.copy(autoUpdate = value) }
            val newSrc = (state.sources[uid] as? RemotePatchBundle)?.copy(autoUpdate = value)
                ?: return@dispatchAction state
            if (!newSrc.canHaveUpdateBadge()) {
                manualUpdateInfoFlow.update { map -> map - uid }
            }

            state.copy(sources = state.sources.put(uid, newSrc))
        }

        if (!value && checkUpdates) {
            checkManualUpdates(uid, userInitiated = userInitiated)
        }
    }

    suspend fun RemotePatchBundle.setSearchUpdate(
        value: Boolean, userInitiated: Boolean = false, checkUpdates: Boolean = true
    ) {
        dispatchAction("Set search update ($name, $value)") { state ->
            updateDb(uid) { it.copy(searchUpdate = value) }
            val newSrc = (state.sources[uid] as? RemotePatchBundle)?.copy(searchUpdate = value)
                ?: return@dispatchAction state
            if (!newSrc.canHaveUpdateBadge()) {
                manualUpdateInfoFlow.update { map -> map - uid }
            }

            state.copy(sources = state.sources.put(uid, newSrc))
        }
        if (value && checkUpdates) checkManualUpdates(uid, userInitiated = userInitiated)
    }

    /** Download a candidate first; publish its release preferences only with a successful update. */
    suspend fun JsonPatchBundle.updateRepositorySelection(
        allowMeteredOnce: Boolean = false,
        transform: (JsonPatchBundle) -> RepositoryBundleSettings
    ): Boolean = withRemoteUpdateReservation(onQueued = ::notifyQueuedBundleSetting) {
        val current = store.state.value.sources[uid] as? JsonPatchBundle ?: return@withRemoteUpdateReservation false
        if (allowMeteredOnce && current.releaseSelectionKey != releaseSelectionKey) return@withRemoteUpdateReservation false
        val settings = transform(current)
        if (settings == current.repositorySettings) return@withRemoteUpdateReservation true
        val candidate = current.withRepositorySettings(settings)
        if (settings.useSpecificVersion && settings.selectedVersion == null) {
            // An empty pin needs metadata only. It can use metered data, but never an offline network.
            if (downloadNetworkBlock() == BundleUpdateNetworkBlock.OFFLINE) {
                toast(R.string.bundle_update_offline)
                return@withRemoteUpdateReservation false
            }
            try {
                current.fetchAvailableVersions()
                dispatchAction("Enable bundle version selection") { state ->
                    val active = state.sources[uid] as? JsonPatchBundle ?: return@dispatchAction state
                    val updated = active.withRepositorySettings(settings)
                    RepositoryBundleSettingsStore.write(directoryOf(uid), settings)
                    if (!updated.canHaveUpdateBadge()) manualUpdateInfoFlow.update { it - uid }
                    state.copy(sources = state.sources.put(uid, updated))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                toast(R.string.patches_download_fail, error.simpleMessage())
            }
        } else {
            performRemoteUpdate(
                force = true, showToast = true, allowUnsafeNetwork = allowMeteredOnce, showProgress = true,
                onPerBundleProgress = null, onBundleUpdated = null, predicate = { it.uid == uid },
                refreshMetadata = true, selectionOverrides = mapOf(uid to candidate)
            )
        }
        (store.state.value.sources[uid] as? JsonPatchBundle)?.repositorySettings == settings
    }

    suspend fun JsonPatchBundle.setRepositoryReleaseChannel(
        channel: RepositoryBundleReleaseChannel,
        restorePrereleases: Boolean = false
    ): JsonPatchBundle {
        var updatedSource = this
        withRemoteUpdateReservation(onQueued = ::notifyQueuedBundleSetting) {
            dispatchAction("Set repository bundle release channel ($name, $channel)") { state ->
                val source = state.sources[uid] as? JsonPatchBundle ?: return@dispatchAction state
                if (!source.supportsPrereleases || source.useSpecificVersion) {
                    updatedSource = source
                    return@dispatchAction state
                }
                val effectiveChannel = if (restorePrereleases && source.usePrereleases) {
                    RepositoryBundleReleaseChannel.PRERELEASE
                } else channel
                if (source.releaseChannel == effectiveChannel) {
                    updatedSource = source
                    return@dispatchAction state
                }
                RepositoryBundleSettingsStore.write(
                    directoryOf(uid),
                    RepositoryBundleSettingsStore.read(directoryOf(uid)).copy(
                        usePrereleases = if (effectiveChannel == RepositoryBundleReleaseChannel.LATEST) source.usePrereleases
                        else effectiveChannel == RepositoryBundleReleaseChannel.PRERELEASE,
                        useLatest = effectiveChannel == RepositoryBundleReleaseChannel.LATEST
                    )
                )
                updatedSource = source.withReleaseChannel(effectiveChannel)
                manualUpdateInfoFlow.update { current -> current - uid }
                state.copy(sources = state.sources.put(uid, updatedSource))
            }
        }
        return updatedSource
    }

    suspend fun JsonPatchBundle.restoreRepositorySettings(
        settings: RepositoryBundleSettings
    ): JsonPatchBundle? {
        var restored: JsonPatchBundle? = null
        withRemoteUpdateReservation {
            dispatchAction("Restore repository bundle settings ($uid)") { state ->
                val source = state.sources[uid] as? JsonPatchBundle ?: return@dispatchAction state
                // A queued restore or rollback must not follow a reused UID or a newer selection.
                if (source.endpoint != endpoint || source.repositorySettings != repositorySettings ||
                    dao.getProps(uid)?.source?.toString() != endpoint
                ) return@dispatchAction state
                val next = source.withRepositorySettings(settings)
                RepositoryBundleSettingsStore.write(directoryOf(uid), settings)
                manualUpdateInfoFlow.update { it - uid }
                state.copy(sources = state.sources.put(uid, next)).also { restored = next }
            }
        }
        return restored
    }

    // Search checks can hydrate this source, including when a sibling enabled checks first.
    // Follow only a verified handoff. The normal history guard still checks the final identity.
    internal suspend fun restoreImportedHistory(
        source: RemotePatchBundle,
        entries: List<PatchBundleChangelogEntry>
    ): Boolean {
        val current = store.state.value.sources[source.uid] as? RemotePatchBundle ?: return false
        if (!source.ownsDiscoveryMetadata()) return false
        val target = if (source.downloadSelectionKey == current.downloadSelectionKey) source
        else current.takeIf { it is ExternalGraphqlPatchBundle && (
            (source is JsonPatchBundle && source.endpoint == it.endpoint && registryBundleQuery(it.endpoint) != null) ||
                ExternalBundleMetadataStore.matchesMigration(directoryOf(source.uid), source.uid, source.endpoint, it.endpoint)
            )
        } ?: return false
        return restoreChangelogHistory(target, entries)
    }

    private suspend fun JsonPatchBundle.rollbackImportedSelection(
        previous: JsonPatchBundle,
        requested: SelectedBundleDownloads?,
        previousMetadata: ExternalBundleMetadata? = null
    ) {
        if (requested == null) {
            restoreRepositorySettings(previous.repositorySettings)
            return
        }
        // Only pins are applied before the download. They cannot migrate, and a
        // deferred archive decision must finish before changing any of its files.
        withRemoteUpdateReservation {
            dispatchAction("Roll back imported pin ($uid)") { state ->
                recoverSelections(uid)
                val current = state.sources[uid] as? JsonPatchBundle ?: return@dispatchAction state
                val row = dao.all().firstOrNull { it.uid == uid } ?: return@dispatchAction state
                val directory = directoryOf(uid)
                val saved = ExternalBundleMetadataStore.read(directory)
                if (!ownsDiscoveryMetadata() || !requested.matches(uid, current.downloadSelectionKey) ||
                    current.endpoint != endpoint || current.repositorySettings != repositorySettings ||
                    row.source.toString() != endpoint || row.versionHash != installedVersionSignature ||
                    RepositoryBundleSettingsStore.read(directory) != repositorySettings ||
                    (saved != null && !ExternalBundleMetadataStore.sameSelection(saved, previousMetadata))
                ) return@dispatchAction state
                RepositoryBundleSettingsStore.write(directory, previous.repositorySettings)
                state.copy(sources = state.sources.put(uid, row.load()))
            }
        }
    }

    // A previous attempt can have published the new endpoint before a sibling failed.
    // Resolve the exact local migration, never a backup UID or a repository name alone.
    internal fun bindMigratedBundleTargets(
        targets: MutableMap<String, RemotePatchBundle?>,
        installed: List<RemotePatchBundle>,
        saved: Set<String>
    ) {
        val byEndpoint = installed.groupBy { it.endpoint }
        for ((endpoint, sources) in byEndpoint) {
            if (sources.size > 1) targets[endpoint] = null
        }
        for (endpoint in saved) {
            val matches = installed.filter { source ->
                source.ownsDiscoveryMetadata() && (source is ExternalGraphqlPatchBundle || source is JsonPatchBundle) &&
                    (ExternalBundleMetadataStore.matchesMigration(source.bundleDirectory, source.uid, endpoint, source.endpoint) ||
                        ((source is ExternalGraphqlPatchBundle ||
                            (source is JsonPatchBundle && source.isVersionPinned)) &&
                            ExternalBundleMetadataStore.matchesMigration(source.bundleDirectory, source.uid, source.endpoint, endpoint)))
            }
            if (matches.isEmpty()) continue
            val target = matches.singleOrNull()
            targets[endpoint] = target?.takeIf { endpoint !in targets && targets[it.endpoint] === it }
        }
    }

    internal data class RestoredSelections(
        val sources: Map<Int, RemotePatchBundle>,
        val failure: Exception? = null
    )

    internal data class ImportedSelection(
        val source: RemotePatchBundle,
        val settings: RepositoryBundleSettings,
        val endpoint: String
    ) {
        // A redacted export can differ from a live signed URL without being a migration.
        val reversesMigration = settings.useSpecificVersion && settings.selectedVersion != null &&
            endpoint != source.endpoint && legacyDiscoveryEndpoint(endpoint) != null &&
            registryBundleQuery(source.endpoint) != null
        // A legacy GraphQL source can pin at its legacy endpoint or at the proven registry target.
        val pinsDiscoveryBundle = settings.useSpecificVersion && settings.selectedVersion != null &&
            (source is ExternalGraphqlPatchBundle ||
                (source is JsonPatchBundle && endpoint != source.endpoint))
    }

    internal suspend fun restoreBundleSelections(
        changes: List<ImportedSelection>
    ): RestoredSelections {
        if (changes.isEmpty()) return RestoredSelections(emptyMap())
        val restored = mutableMapOf<Int, RemotePatchBundle>()
        val committed = mutableMapOf<Int, RemotePatchBundle>()
        val previousMetadata = mutableMapOf<Int, ExternalBundleMetadata?>()
        var tracked: SelectedBundleDownloads? = null
        try {
            for (change in changes) {
                val (source, settings) = change
                previousMetadata[source.uid] = ExternalBundleMetadataStore.read(directoryOf(source.uid))
                // Leave the old pin active until the replacement archive commits. This also
                // keeps unrelated searches from migrating this source while restore waits.
                restored[source.uid] = if (source !is JsonPatchBundle || !settings.useSpecificVersion || change.reversesMigration) source else {
                    checkNotNull(source.restoreRepositorySettings(settings)) {
                        "Could not restore patch bundle settings for ${source.uid}"
                    }
                }
            }
            val targets = changes.filter { (_, settings) -> !settings.useSpecificVersion || settings.selectedVersion != null }
                .associateBy { it.source.uid }
            return pendingDownloads.track(restored.mapValues { it.value.downloadSelectionKey }) { requested ->
                tracked = requested
                if (targets.isNotEmpty()) {
                    val result = updateNowResult(
                        force = true,
                        importedSettings = targets,
                        onBundleCommitted = { source ->
                            committed[source.uid] = source
                            requested.migrated(source.uid, restored.getValue(source.uid).downloadSelectionKey, source.downloadSelectionKey)
                        },
                        predicate = { current ->
                            val active = restored[current.uid]
                            current.uid in targets && active != null && active.ownsDiscoveryMetadata() &&
                                current::class == active::class && (current as? JsonPatchBundle)?.repositorySettings ==
                                    (active as? JsonPatchBundle)?.repositorySettings &&
                                current.installedVersionSignature == active.installedVersionSignature &&
                                requested.matches(current.uid, current.downloadSelectionKey)
                        }
                    )
                    check(result.updated && committed.keys.containsAll(targets.keys)) {
                        "Could not download the imported patch bundle release channels"
                    }
                }
                RestoredSelections(restored.mapValues { (uid, _) ->
                    val current = store.state.value.sources[uid] as? RemotePatchBundle
                    checkNotNull(current?.takeIf { requested.matches(uid, it.downloadSelectionKey) })
                })
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                for (change in changes) {
                    if (change.reversesMigration) continue
                    val (previous, settings) = change
                    if (previous !is JsonPatchBundle || !settings.useSpecificVersion || previous.uid in committed) continue
                    val applied = restored[previous.uid] as? JsonPatchBundle ?: continue
                    applied.rollbackImportedSelection(previous, tracked, previousMetadata[previous.uid])
                }
            }
            // Finish preferences only for durable, still-owned successes. The importer
            // reports the original failure after applying those rows, never on cancellation.
            if (failure !is Exception || failure is CancellationException || committed.isEmpty() ||
                committed.size == changes.size
            ) throw failure
            val completed = committed.mapNotNull { (uid, published) ->
                val current = store.state.value.sources[uid] as? RemotePatchBundle ?: return@mapNotNull null
                if (!published.ownsDiscoveryMetadata() ||
                    tracked?.matches(uid, current.downloadSelectionKey) != true
                ) return@mapNotNull null
                uid to current
            }.toMap()
            if (completed.isEmpty()) throw failure
            return RestoredSelections(completed, failure)
        }
    }

    suspend fun JsonPatchBundle.setVersionSelection(
        enabled: Boolean,
        asset: ReVancedAsset? = null,
    ): JsonPatchBundle {
        var updatedSource = this
        withRemoteUpdateReservation(onQueued = ::notifyQueuedBundleSetting) {
            dispatchAction("Set repository bundle version ($uid)") { state ->
                val source = state.sources[uid] as? JsonPatchBundle ?: return@dispatchAction state
                // Preserve channel preferences while the pin is active.
                val settings = source.repositorySettings.withVersionSelection(enabled, asset)
                RepositoryBundleSettingsStore.write(directoryOf(uid), settings)
                updatedSource = source.withRepositorySettings(settings)
                manualUpdateInfoFlow.update { it - uid }
                state.copy(sources = state.sources.put(uid, updatedSource))
            }
        }
        return updatedSource
    }

    private suspend fun notifyQueuedBundleSetting() = withContext(Dispatchers.Main.immediate) {
        app.toast(app.getString(R.string.bundle_setting_change_queued))
    }

    suspend fun JsonPatchBundle.setUsePrereleases(value: Boolean): JsonPatchBundle =
        setRepositoryReleaseChannel(
            if (value) RepositoryBundleReleaseChannel.PRERELEASE
            else RepositoryBundleReleaseChannel.RELEASE
        )

    suspend fun JsonPatchBundle.setUseLatest(value: Boolean): JsonPatchBundle =
        setRepositoryReleaseChannel(
            if (value) RepositoryBundleReleaseChannel.LATEST
            else RepositoryBundleReleaseChannel.RELEASE,
            restorePrereleases = !value
        )

    private suspend fun updateLastNotifiedVersion(
        uid: Int,
        version: String?,
        expectedSource: RemotePatchBundle? = null,
        expectedInstalledSha256: String? = null,
    ) {
        dispatchAction("Set last notified version ($uid)") { state ->
            val src = (state.sources[uid] as? RemotePatchBundle) ?: return@dispatchAction state
            if (expectedSource != null) {
                if (src.endpoint != expectedSource.endpoint) return@dispatchAction state
                if (src.autoUpdate != expectedSource.autoUpdate) return@dispatchAction state
                if (src.searchUpdate != expectedSource.searchUpdate) return@dispatchAction state
                if (src.enabled != expectedSource.enabled) return@dispatchAction state
                if (
                    normalizeVersionForCompare(src.installedVersionSignature) !=
                    normalizeVersionForCompare(expectedSource.installedVersionSignature)
                ) {
                    return@dispatchAction state
                }
                if (
                    src is JsonPatchBundle &&
                    expectedSource is JsonPatchBundle &&
                    src.releaseSelectionKey != expectedSource.releaseSelectionKey
                ) {
                    return@dispatchAction state
                }
            }
            if (
                expectedInstalledSha256 != null &&
                installedBundleSha256(uid) != expectedInstalledSha256
            ) {
                return@dispatchAction state
            }
            updateDb(uid) { it.copy(lastNotifiedVersion = version) }
            val updated = src.copy(lastNotifiedVersion = version)
            state.copy(sources = state.sources.put(uid, updated))
        }
    }

    suspend fun update(
        vararg sources: RemotePatchBundle,
        showToast: Boolean = false,
        allowUnsafeNetwork: Boolean = false,
        onPerBundleProgress: ((bundle: RemotePatchBundle, bytesRead: Long, bytesTotal: Long?) -> Unit)? = null,
    ) {
        val uids = sources.map { it.uid }.toSet()
        store.dispatch(
            Update(
                showToast = showToast,
                allowUnsafeNetwork = allowUnsafeNetwork,
                onPerBundleProgress = onPerBundleProgress,
            ) { it.uid in uids }
        )
    }

    private data class RemoteUpdateResult(val updated: Boolean = false, val error: String? = null)

    suspend fun updateNow(
        force: Boolean = false,
        allowUnsafeNetwork: Boolean = false,
        showProgress: Boolean = true,
        showToast: Boolean = false,
        onPerBundleProgress: ((bundle: RemotePatchBundle, bytesRead: Long, bytesTotal: Long?) -> Unit)? = null,
        onBundleUpdated: ((bundle: RemotePatchBundle, updatedName: String?, updatedVersion: String) -> Unit)? = null,
        refreshMetadata: Boolean = false,
        keepDownloadedRelease: Boolean = false,
        predicate: (bundle: RemotePatchBundle) -> Boolean = { true },
    ): Boolean = updateNowResult(
        force, allowUnsafeNetwork, showProgress, showToast,
        onPerBundleProgress, onBundleUpdated, predicate, refreshMetadata = refreshMetadata,
        keepDownloadedRelease = keepDownloadedRelease
    ).updated

    private suspend fun updateNowResult(
        force: Boolean = false,
        allowUnsafeNetwork: Boolean = false,
        showProgress: Boolean = true,
        showToast: Boolean = false,
        onPerBundleProgress: ((bundle: RemotePatchBundle, bytesRead: Long, bytesTotal: Long?) -> Unit)? = null,
        onBundleUpdated: ((bundle: RemotePatchBundle, updatedName: String?, updatedVersion: String) -> Unit)? = null,
        predicate: (bundle: RemotePatchBundle) -> Boolean = { true },
        refreshMetadata: Boolean = false,
        keepDownloadedRelease: Boolean = false,
        selectedDownloads: SelectedBundleDownloads? = null,
        importedSettings: Map<Int, ImportedSelection> = emptyMap(),
        onBundleCommitted: ((RemotePatchBundle) -> Unit)? = null,
    ): RemoteUpdateResult = coroutineScope {
        while (true) {
            val operation = async(start = CoroutineStart.LAZY) {
                performRemoteUpdate(
                    force = force,
                    showToast = showToast,
                    allowUnsafeNetwork = allowUnsafeNetwork,
                    showProgress = showProgress,
                    onPerBundleProgress = onPerBundleProgress,
                    onBundleUpdated = onBundleUpdated,
                    predicate = predicate,
                    refreshMetadata = refreshMetadata,
                    keepDownloadedRelease = keepDownloadedRelease,
                    selectedDownloads = selectedDownloads,
                    importedSettings = importedSettings,
                    onBundleCommitted = onBundleCommitted,
                )
            }
            val activeJob = updateJobMutex.withLock {
                val current = updateJob?.takeUnless { it.isCompleted }
                if (current != null) {
                    current
                } else {
                    updateJob = operation
                    null
                }
            }
            if (activeJob != null) {
                operation.cancel()
                activeJob.join()
                continue
            }

            try {
                return@coroutineScope operation.await()
            } finally {
                withContext(NonCancellable) {
                    // A cancelled download must finish cleanup before the next update starts.
                    operation.join()
                    finishRemoteUpdateJob(operation)
                }
            }
        }
        error("Unreachable")
    }

    private suspend fun <T> withRemoteUpdateReservation(
        onQueued: suspend () -> Unit = {},
        block: suspend () -> T
    ): T = coroutineScope {
        val operation = async(start = CoroutineStart.LAZY) {
            // Store actions keep running after their caller is cancelled.
            withContext(NonCancellable) { block() }
        }
        withRemoteUpdatesIdleLock(onQueued) {
            updateJob = operation
        }
        try {
            // Store actions can acquire updateJobMutex themselves. Reserve the update
            // slot above, then release the mutex before dispatching or awaiting them.
            withContext(NonCancellable) { operation.await() }
        } finally {
            finishRemoteUpdateJob(operation)
        }
    }

    private suspend fun <T> withRemoteUpdatesIdleLock(
        onQueued: suspend () -> Unit = {},
        block: suspend () -> T
    ): T {
        var notified = false
        while (true) {
            updateJobMutex.lock()
            val activeJob: Job?
            val hasPending: Boolean
            try {
                activeJob = updateJob?.takeUnless { it.isCompleted }
                hasPending = withContext(NonCancellable) {
                    updateStateMutex.withLock { pendingUpdateRequests.isNotEmpty() }
                }
            } catch (error: Throwable) {
                updateJobMutex.unlock()
                throw error
            }
            if (activeJob == null && !hasPending) {
                return try {
                    block()
                } finally {
                    updateJobMutex.unlock()
                }
            }
            updateJobMutex.unlock()
            if (!notified) {
                notified = true
                onQueued()
            }
            if (activeJob != null) activeJob.join() else yield()
        }
    }

    suspend fun <T> withManualUpdateSnapshot(
        block: (Map<Int, ManualBundleUpdateInfo>) -> T,
    ): T = withRemoteUpdatesIdleLock {
        // An automatic bundle can keep its badge without qualifying for a manual notification.
        val current = store.state.value.sources
        val active = gitLabCredentials.generation.first()
        block(manualUpdateInfoFlow.value.filter { (uid, badge) ->
            badge.visibleFor(active) && (current[uid] as? RemotePatchBundle)?.isManualUpdateEligible() == true
        })
    }

    suspend fun redownloadRemoteBundles(): Boolean =
        scope.async { updateNow(force = true, refreshMetadata = true) }.await()

    /**
     * Updates all bundles that should be automatically updated.
     */
    suspend fun updateCheck(showToast: Boolean = false, userInitiated: Boolean = false) {
        // Downloads belong to the repository, not the screen collecting refresh state.
        scope.async {
            awaitReady()
            // A pull-to-refresh may discover versions on mobile data, but must not start
            // even an auto-update bundle download without consent on that network.
            val versionsOnly = userInitiated && downloadNetworkBlock() == BundleUpdateNetworkBlock.METERED
            val automatic = if (versionsOnly) RemoteUpdateResult() else updateNowResult(
                predicate = { it.updatesAutomatically },
                refreshMetadata = true
            )
            val manualError = checkManualUpdates(
                refreshMetadata = true, userInitiated = userInitiated, includeAutomatic = versionsOnly
            )
            if (showToast) {
                val error = automatic.error ?: manualError
                when {
                    error != null -> toast(R.string.patches_download_fail, error)
                    manualUpdateInfoFlow.value.isNotEmpty() -> toast(R.string.bundle_update_manual_available)
                    automatic.updated -> toast(R.string.patches_update_success)
                    else -> toast(R.string.patches_update_unavailable)
                }
            }
        }.await()
    }

    suspend fun fetchUpdatesAndNotify(
        context: Context,
        predicate: (bundle: RemotePatchBundle) -> Boolean = { true },
        onInconclusive: (Int) -> Unit = {},
        onAlreadyNotified: ((
            bundle: RemotePatchBundle,
            bundleVersion: String,
            notificationIdentity: String,
            credentialGeneration: String?,
        ) -> Unit)? = null,
        onNotification: (
            bundle: RemotePatchBundle,
            bundleVersion: String,
            notificationIdentity: String,
            credentialGeneration: String?,
        ) -> Boolean
    ): Boolean = withContext(catalogRequestPolicy(allowMetered = false)) {
        if (downloadNetworkBlock() != null) {
            Log.d(tag, "Skipping background update check because the network is down or metered.")
            sources.first().filterIsInstance<RemotePatchBundle>()
                .filter { predicate(it) && it.isManualUpdateEligible() }.forEach { onInconclusive(it.uid) }
            return@withContext false
        }

        migrateLegacyDiscoveryEndpoints()
        var notifiedAny = false
        sources.first()
            .filterIsInstance<RemotePatchBundle>()
            .forEach { bundle ->
                if (!predicate(bundle)) return@forEach
                if (!bundle.searchUpdate || !bundle.enabled) return@forEach
                if (bundle.state !is PatchBundleSource.State.Available) return@forEach

                val generation: String?
                val publicationKey: String
                val info = try {
                    generation = bundle.releaseCredentialGeneration()
                    publicationKey = bundle.latestPublicationKey()
                    bundle.availableUpdateOrNull(refresh = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(tag, "Failed to check update for ${bundle.name}", error)
                    onInconclusive(bundle.uid)
                    return@forEach
                }

                val result = commitFetchedManualUpdate(
                    fetchedFrom = bundle,
                    generation = generation,
                    publicationKey = publicationKey,
                    fetchedInfo = info,
                    predicate = predicate,
                ) ?: return@forEach
                val decision = when (result) {
                    ManualNotificationResult.Inconclusive -> {
                        onInconclusive(bundle.uid)
                        return@forEach
                    }
                    is ManualNotificationDecision -> result
                }
                if (decision.alreadyNotified) {
                    onAlreadyNotified?.invoke(
                        decision.bundle,
                        decision.bundleVersion,
                        decision.notificationIdentity,
                        decision.credentialGeneration,
                    )
                    return@forEach
                }

                val notified = onNotification(
                    decision.bundle,
                    decision.bundleVersion,
                    decision.notificationIdentity,
                    decision.credentialGeneration,
                )
                if (notified) {
                    updateLastNotifiedVersion(
                        decision.bundle.uid,
                        decision.notificationIdentity,
                        expectedSource = decision.bundle,
                        expectedInstalledSha256 = decision.installedSha256,
                    )
                    notifiedAny = true
                }
            }
        notifiedAny
    }

    // A cold worker has no in-memory badges. Read eligible sources and current ownership
    // under the same lock used to commit updates and to remove installed notifications.
    internal suspend fun <T> withManualNotificationSnapshot(
        block: (List<RemotePatchBundle>, Map<Int, ManualBundleUpdateInfo>, String?) -> T,
    ): T = withRemoteUpdatesIdleLock {
        val active = gitLabCredentials.generation.first()
        val eligible = store.state.value.sources.values.filterIsInstance<RemotePatchBundle>()
            .filter { it.isManualUpdateEligible() }
        val badges = manualUpdateInfoFlow.value.filterValues { it.visibleFor(active) }
        block(eligible, badges, active)
    }

    private fun catalogRequestPolicy(allowMetered: Boolean) = CatalogRequestPolicy {
        when (bundleVersionCheckBlock(downloadNetworkBlock(), allowMetered)) {
            BundleUpdateNetworkBlock.METERED -> app.getString(R.string.bundle_update_metered)
            BundleUpdateNetworkBlock.OFFLINE -> app.getString(R.string.bundle_update_offline)
            null -> null
        }
    }

    private sealed interface ManualNotificationResult {
        data object Inconclusive : ManualNotificationResult
    }

    private data class ManualNotificationDecision(
        val bundle: RemotePatchBundle,
        val bundleVersion: String,
        val notificationIdentity: String,
        val credentialGeneration: String?,
        val alreadyNotified: Boolean,
        val installedSha256: String?,
    ) : ManualNotificationResult

    // The captured generation guards the fetch. Only a confirmed anonymous response can outlive it.
    private fun ReVancedAsset.updateOwner(generation: String?): String? =
        if (gitLabNotesGeneration == "") null else generation

    private suspend fun RemotePatchBundle.availableUpdateOrNull(refresh: Boolean): ReVancedAsset? = try {
        fetchAvailableUpdateInfo(refresh)
    } catch (_: NoAvailableBundleException) {
        null
    }

    private data class ManualUpdateAnswer(
        val allowed: Boolean,
        val asset: ReVancedAsset?,
        val publication: RemotePatchBundle.PublishedRelease?,
    )

    // A newer completed lookup may already have published the authoritative answer to the
    // release stream. Commit that answer instead of an older lookup's stale response.
    private fun latestManualUpdateAnswer(
        fetchedFrom: RemotePatchBundle,
        publicationKey: String,
        generation: String?,
        fetched: ReVancedAsset?,
    ): ManualUpdateAnswer {
        val latest = fetchedFrom.latestPublishedRelease(publicationKey)
            ?: return ManualUpdateAnswer(true, fetched, null)
        if (latest.generation != generation) return ManualUpdateAnswer(false, null, latest)
        return ManualUpdateAnswer(true, latest.asset, latest)
    }

    private data class AppliedManualPublication(
        val publication: RemotePatchBundle.PublishedRelease,
        val badgeVersion: String?,
    )

    private val manualAppliedPublications = ConcurrentHashMap<String, AppliedManualPublication>()

    private fun publicationAlreadyApplied(
        bundle: RemotePatchBundle,
        publicationKey: String,
        generation: String?,
        publication: RemotePatchBundle.PublishedRelease?,
    ): Boolean {
        if (publication == null) return false
        val applied = manualAppliedPublications[publicationKey] ?: return false
        if (applied.publication !== publication) return false
        val badge = manualUpdateInfoFlow.value[bundle.uid]
        val expectedVersion = applied.badgeVersion ?: return badge == null
        if (badge == null || !badge.visibleFor(generation)) return false
        return normalizeVersionForCompare(expectedVersion) == normalizeVersionForCompare(badge.latestVersion)
    }

    private fun recordAppliedPublication(
        publicationKey: String,
        publication: RemotePatchBundle.PublishedRelease?,
        badgeVersion: String?
    ) {
        if (publication == null) return
        manualAppliedPublications[publicationKey] = AppliedManualPublication(publication, badgeVersion)
        while (manualAppliedPublications.size > 128) {
            manualAppliedPublications.remove(manualAppliedPublications.keys.first())
        }
    }

    // Called under the same lock as the worker's final snapshot. Removing only the badge
    // would let a later offline worker recover the old row from the active notification.
    private fun removeWithdrawnAlerts(uids: Set<Int>) {
        if (uids.isEmpty()) return
        try {
            removeUpdatedBundleNotifications(app, uids)
        } catch (error: RuntimeException) {
            Log.w(tag, "Failed to refresh bundle update notification", error)
        }
    }

    private suspend fun commitFetchedManualUpdate(
        fetchedFrom: RemotePatchBundle,
        generation: String?,
        publicationKey: String,
        fetchedInfo: ReVancedAsset?,
        predicate: (bundle: RemotePatchBundle) -> Boolean,
    ): ManualNotificationResult? = withRemoteUpdatesIdleLock {
        val bundle = store.state.value.sources[fetchedFrom.uid] as? RemotePatchBundle
            ?: return@withRemoteUpdatesIdleLock null
        if (bundle.endpoint != fetchedFrom.endpoint) return@withRemoteUpdatesIdleLock null
        val currentGeneration = try {
            bundle.releaseCredentialGeneration()
        } catch (_: java.io.IOException) {
            // The worker may still retain a previously posted row for the active account.
            return@withRemoteUpdatesIdleLock ManualNotificationResult.Inconclusive
        }
        if (generation != currentGeneration) return@withRemoteUpdatesIdleLock null
        if (
            bundle is JsonPatchBundle &&
            fetchedFrom is JsonPatchBundle &&
            bundle.releaseSelectionKey != fetchedFrom.releaseSelectionKey
        ) {
            return@withRemoteUpdatesIdleLock null
        }
        if (!predicate(bundle)) return@withRemoteUpdatesIdleLock null
        if (!bundle.searchUpdate || !bundle.enabled) return@withRemoteUpdatesIdleLock null
        if (bundle.state !is PatchBundleSource.State.Available) return@withRemoteUpdatesIdleLock null
        coroutineContext.ensureActive()
        val answer = latestManualUpdateAnswer(fetchedFrom, publicationKey, generation, fetchedInfo)
        if (!answer.allowed) return@withRemoteUpdatesIdleLock ManualNotificationResult.Inconclusive
        val alreadyApplied = publicationAlreadyApplied(bundle, publicationKey, generation, answer.publication)
        val info = answer.asset

        if (info == null) {
            if (alreadyApplied) return@withRemoteUpdatesIdleLock null
            if (!bundle.updatesAutomatically) {
                manualUpdateInfoFlow.update { current -> current - bundle.uid }
                removeWithdrawnAlerts(setOf(bundle.uid))
            }
            recordAppliedPublication(publicationKey, answer.publication, null)
            return@withRemoteUpdatesIdleLock null
        }
        val latestSignature = normalizeVersionForCompare(info.version)
            ?: return@withRemoteUpdatesIdleLock ManualNotificationResult.Inconclusive
        val artifactChanged = (bundle as? ExternalGraphqlPatchBundle)
            ?.artifactDiffers(info, installedBundleSha256(bundle.uid))
            ?: false
        if (!artifactChanged && !bundle.isUpdateAvailable(info, forNotification = true)) {
            if (alreadyApplied) return@withRemoteUpdatesIdleLock null
            if (!bundle.updatesAutomatically) {
                manualUpdateInfoFlow.update { current -> current - bundle.uid }
                removeWithdrawnAlerts(setOf(bundle.uid))
            }
            recordAppliedPublication(publicationKey, answer.publication, null)
            return@withRemoteUpdatesIdleLock null
        }

        val owner = info.updateOwner(generation)
        val versionLabel = latestSignature
        val artifactIdentity = (bundle as? ExternalGraphqlPatchBundle)
            ?.artifactNotificationIdentity(info)
        val notificationIdentity = artifactIdentity?.let {
            "$versionLabel|$it"
        } ?: versionLabel
        if (!alreadyApplied && !bundle.updatesAutomatically) {
            manualUpdateInfoFlow.update { current ->
                current + (
                    bundle.uid to ManualBundleUpdateInfo(
                        latestVersion = info.version,
                        pageUrl = info.pageUrl,
                        notificationIdentity = notificationIdentity,
                        credentialGeneration = owner,
                    )
                    )
            }
        }
        recordAppliedPublication(
            publicationKey, answer.publication, manualUpdateInfoFlow.value[bundle.uid]?.latestVersion
        )
        val installedSha256 = (bundle as? ExternalGraphqlPatchBundle)
            ?.let { installedBundleSha256(bundle.uid) }
        val persistedNotificationIdentity = bundle.lastNotifiedVersion
            ?.trim()
            .orEmpty()
        val alreadyNotified = when {
            artifactIdentity == null ->
                normalizeVersionForCompare(
                    persistedNotificationIdentity.substringBefore('|')
                ) == versionLabel

            artifactIdentity.startsWith("sha256:", ignoreCase = true) ->
                persistedNotificationIdentity.equals(
                    notificationIdentity,
                    ignoreCase = true
                )

            else -> {
                val persistedVersion = normalizeVersionForCompare(
                    persistedNotificationIdentity.substringBefore('|')
                )
                val persistedArtifactIdentity = persistedNotificationIdentity
                    .substringAfter('|', missingDelimiterValue = "")
                persistedVersion == versionLabel &&
                    persistedArtifactIdentity == artifactIdentity
            }
        }
        if (alreadyNotified) {
            if (alreadyApplied) return@withRemoteUpdatesIdleLock ManualNotificationResult.Inconclusive
            val effectiveNotificationIdentity = persistedNotificationIdentity
                .takeIf { it.isNotBlank() }
                ?: notificationIdentity
            return@withRemoteUpdatesIdleLock ManualNotificationDecision(
                bundle = bundle,
                bundleVersion = info.version,
                notificationIdentity = effectiveNotificationIdentity,
                credentialGeneration = owner,
                alreadyNotified = true,
                installedSha256 = installedSha256,
            )
        }

        ManualNotificationDecision(
            bundle = bundle,
            bundleVersion = info.version,
            notificationIdentity = notificationIdentity,
            credentialGeneration = owner,
            alreadyNotified = false,
            installedSha256 = installedSha256,
        )
    }

    /**
     * Retarget only recognized legacy discovery API entries. Keep the installed
     * bundle, selections, ordering and update preferences; catalog IDs are not portable.
     */
    private suspend fun migrateLegacyDiscoveryEndpoints(
        allowUnsafeNetwork: Boolean = false,
        stagedImports: MutableMap<Int, RemotePatchBundle>? = null,
        predicate: (RemotePatchBundle) -> Boolean = { true },
    ) = discoveryMigrationMutex.withLock {
        val candidates = store.state.value.sources.values.filterIsInstance<RemotePatchBundle>()
        for (bundle in candidates) {
            // One request's metered exception does not authorize lookups for unrelated sources.
            if (allowUnsafeNetwork && !predicate(bundle)) continue
            // Hydration would replace the JSON asset pin with the endpoint's release channel.
            val staged = stagedImports?.get(bundle.uid) as? JsonPatchBundle
            if (stagedImports != null && (staged == null || staged.useSpecificVersion || !predicate(bundle))) continue
            if (bundle.isVersionPinned && staged == null) continue
            val legacy = legacyDiscoveryEndpoint(bundle.endpoint)
            if (legacy == null && registryBundleQuery(bundle.endpoint) == null) continue
            try {
                // A failed transaction can leave either an unresolved sidecar or a committed
                // channel that Redux never saw. Snapshot under the same queue as publication,
                // then release it before looking up the registry. A failed read skips this UID.
                var snapshotBeforeLookup: Pair<PatchBundleProperties, ExternalBundleMetadata?>? = null
                dispatchAction("Read discovery source (${bundle.uid})") { state ->
                    val current = state.sources[bundle.uid] as? RemotePatchBundle ?: return@dispatchAction state
                    if (current.downloadSelectionKey != bundle.downloadSelectionKey) return@dispatchAction state
                    recoverSelections(bundle.uid)
                    val row = dao.getProps(bundle.uid) ?: return@dispatchAction state
                    if (row.source.toString() != current.endpoint || row.versionHash != current.installedVersionSignature) {
                        return@dispatchAction withTrackedReload { doReload(setOf(bundle.uid)) }
                    }
                    snapshotBeforeLookup = row to ExternalBundleMetadataStore.read(directoryOf(bundle.uid))
                    state
                }
                val (before, metadata) = snapshotBeforeLookup ?: continue
                val registrySource = if (legacy != null) null else registryReleaseSource(
                    bundle.endpoint, metadata?.sourceUrl, metadata?.ownerName, metadata?.repoName, metadata?.isPrerelease
                )
                if (legacy == null && (registrySource == null ||
                    (bundle is ExternalGraphqlPatchBundle &&
                        metadata?.apiHost == ExternalBundlesEndpoints.REGISTRY_HOST &&
                        // The first download must use the selected release, even if it has no icon.
                        ((metadata.bundleId > 0 && !bundle.patchesJarFile.exists()) ||
                            !metadata.iconUrl.isNullOrBlank() || !metadata.ownerAvatarUrl.isNullOrBlank())))) continue
                val canLookup = bundleUpdateNetworkBlock(networkInfo.isConnected(),
                    networkInfo.isUnmetered(), prefs.allowMeteredUpdates.get(), allowUnsafeNetwork) == null
                val resolved = when {
                    legacy == null -> registrySource?.let {
                        DiscoveryRegistryMigration(bundle.endpoint, it.sourceUrl, it.prerelease)
                    }
                    legacy.bundleId != null -> resolveNumericDiscoveryMigration(legacy, metadata) {
                        // Retry rejected partial identities against the original catalog, not its cached reply.
                        if (canLookup) externalBundlesApi.getBundleById(
                            legacy.bundleId, legacy.host, forceRefresh = true
                        ) { row ->
                            !row.conflictsWithSavedRepository(metadata) &&
                                numericDiscoverySource(row.sourceUrl, row.ownerName, row.repoName) != null
                        }.getOrNull() else null
                    }
                    else -> discoveryRegistryMigration(
                        legacy, metadata?.sourceUrl, metadata?.ownerName, metadata?.repoName, metadata?.isPrerelease
                    )
                } ?: continue
                val requestedVersion = legacy?.version
                    ?: runCatching { Url(resolved.endpoint).parameters["version"] }.getOrNull() ?: "latest"
                val (snapshot, fallbackSnapshot) = if (canLookup) {
                    externalBundlesApi.lookupDiscoveryHydration(resolved, requestedVersion) ?: continue
                } else DiscoveryHydration(null, null)
                // A cross-channel result can provide icons, never the selected artifact.
                // Repair entries converted by earlier versions too. On failure, preserve the
                // installed bundle and retry hydration at the next check.
                if (legacy == null && snapshot == null && fallbackSnapshot == null) continue
                val hydrated = snapshot?.toExternalBundleMetadata(resolved.prerelease)
                dispatchAction("Migrate discovery source metadata (${bundle.uid})") { state ->
                    val current = state.sources[bundle.uid] as? RemotePatchBundle
                        ?: return@dispatchAction state
                    if (current.endpoint != bundle.endpoint ||
                        current.downloadSelectionKey != bundle.downloadSelectionKey
                    ) return@dispatchAction state
                    // The lookup can span a second failed commit, even for a registry URL.
                    recoverSelections(bundle.uid)
                    val entity = dao.all().firstOrNull { it.uid == bundle.uid } ?: return@dispatchAction state
                    if (entity.source.toString() != current.endpoint || entity.versionHash != current.installedVersionSignature) {
                        return@dispatchAction withTrackedReload { doReload(setOf(bundle.uid)) }
                    }
                    if (entity.source != before.source || entity.versionHash != before.versionHash ||
                        entity.name != before.name || entity.createdAt != before.createdAt || entity.updatedAt != before.updatedAt
                    ) return@dispatchAction state
                    // In-place icon hydration has no reason to rewrite the Room row.
                    val updated = if (legacy == null) entity else entity.copy(source = SourceInfo.from(resolved.endpoint))
                    if (staged != null) {
                        // Hydration is private to this download. Even an empty result can
                        // move a named legacy URL, but a numeric ID needs a verified snapshot.
                        if (current !is JsonPatchBundle || metadata != null || !predicate(current) ||
                            !current.ownsDiscoveryMetadata() || ExternalBundleMetadataStore.read(directoryOf(current.uid)) != null
                        ) return@dispatchAction state
                        val candidate = when {
                            hydrated != null -> updated.load(hydrated) as ExternalGraphqlPatchBundle
                            legacy != null && discoveryRegistryMigration(legacy) == resolved ->
                                (updated.load() as JsonPatchBundle).withRepositorySettings(staged.repositorySettings)
                            else -> return@dispatchAction state
                        }
                        stagedImports[current.uid] = candidate
                        return@dispatchAction state
                    }
                    val migrationEndpoint = updated.source.toString().takeIf { legacy != null }
                    changelogHistoryMutex.withLock {
                        if (!current.hydrateDiscoveryMetadata(resolved, hydrated, fallbackSnapshot, migrationEndpoint, metadata)) {
                            return@dispatchAction state
                        }
                    }
                    if (legacy != null) dao.upsert(updated)
                    val source = updated.load()
                    val next = state.copy(sources = state.sources.put(bundle.uid, source))
                    reconcileDiscoverySelection(
                        current.uid, current.endpoint, current.downloadSelectionKey,
                        (source as? RemotePatchBundle)?.downloadSelectionKey,
                        legacyMigration = legacy != null, onMigration = pendingDownloads::migrated,
                    ) { manualUpdateInfoFlow.update { it - bundle.uid } }
                    next
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(tag, "Could not hydrate discovery source ${bundle.uid}; will retry next check", error)
            }
        }
    }

    internal suspend fun downloadNetworkBlock(allowMeteredOnce: Boolean = false): BundleUpdateNetworkBlock? {
        val allowMetered = prefs.allowMeteredUpdates.get()
        return bundleUpdateNetworkBlock(networkInfo.isConnected(), networkInfo.isUnmetered(), allowMetered, allowMeteredOnce)
    }

    internal suspend fun planSelectedDownloads(sources: List<RemotePatchBundle>, force: Boolean) =
        pendingDownloads.track(sources.associate { it.uid to it.downloadSelectionKey }) { requested ->
            withContext(Dispatchers.IO) {
                val block = downloadNetworkBlock()
                // Resolve selected legacy endpoints before a metered version check, never for a forced download.
                if (!force && block == BundleUpdateNetworkBlock.METERED &&
                    sources.any { legacyDiscoveryEndpoint(it.endpoint) != null }
                ) {
                    migrateLegacyDiscoveryEndpoints(allowUnsafeNetwork = true) {
                        requested.matches(it.uid, it.downloadSelectionKey) && legacyDiscoveryEndpoint(it.endpoint) != null
                    }
                }
                val current = store.state.value.sources
                val targets = sources.mapNotNull { original ->
                    val source = current[original.uid] as? RemotePatchBundle ?: return@mapNotNull null
                    source.takeIf { requested.matches(it.uid, it.downloadSelectionKey) }
                }
                planManualBundleDownload(targets, force, block, ::needsBundleDownload)
            }
        }

    private val RemotePatchBundle.downloadSelectionKey: String
        get() = (this as? JsonPatchBundle)?.releaseSelectionKey ?: endpoint

    suspend fun updateSelectedBundles(sources: List<RemotePatchBundle>, force: Boolean, allowMeteredOnce: Boolean) {
        // Register before dispatch or queue suspension. The download, not the tab, owns the request.
        scope.async(start = CoroutineStart.UNDISPATCHED) {
            pendingDownloads.track(sources.associate { it.uid to it.downloadSelectionKey }) { requested ->
                updateNowResult(force = force, showToast = true, allowUnsafeNetwork = allowMeteredOnce,
                    selectedDownloads = requested, refreshMetadata = true)
            }
        }.await()
    }

    /** Check the actual selected artifact (including pins) without fetching its payload. */
    private suspend fun needsBundleDownload(bundle: RemotePatchBundle): Boolean {
        if (bundle is JsonPatchBundle && bundle.useSpecificVersion && bundle.selectedVersion == null) return false
        val badge = manualUpdateInfoFlow.value[bundle.uid]
        val generation = runCatching { bundle.releaseCredentialGeneration() }.getOrNull()
        val publicationKey = runCatching { bundle.latestPublicationKey() }.getOrNull()
        val fetched = if (bundle.isVersionPinned) bundle.fetchLatestReleaseInfo(refresh = true)
            else bundle.availableUpdateOrNull(refresh = true)
        return withRemoteUpdatesIdleLock {
            val answer = if (bundle.isVersionPinned || publicationKey == null) {
                ManualUpdateAnswer(true, fetched, null)
            } else latestManualUpdateAnswer(bundle, publicationKey, generation, fetched)
            if (!answer.allowed) {
                throw IllegalStateException(app.getString(R.string.patch_bundle_discovery_error))
            }
            val info = answer.asset
            val needed = info != null && (bundle.isUpdateAvailable(info) ||
                (bundle as? ExternalGraphqlPatchBundle)?.artifactDiffers(info, installedBundleSha256(bundle.uid)) == true)
            if (needed || bundle.isVersionPinned || (info != null && normalizeVersionForCompare(info.version) == null)) {
                return@withRemoteUpdatesIdleLock needed
            }
            clearWithdrawnDownload(bundle, badge)
            false
        }
    }

    // Caller holds updateJobMutex. A cold repository may have a posted row but no badge.
    private suspend fun clearWithdrawnDownload(bundle: RemotePatchBundle, badge: ManualBundleUpdateInfo?) {
        val current = store.state.value.sources[bundle.uid] as? RemotePatchBundle ?: return
        if (current.updatedAt != bundle.updatedAt || current.installedVersionSignature != bundle.installedVersionSignature ||
            current.isVersionPinned || bundle.downloadSelectionKey != current.downloadSelectionKey ||
            manualUpdateInfoFlow.value[bundle.uid] !== badge) return
        coroutineContext.ensureActive()
        if (badge != null) manualUpdateInfoFlow.clearWithdrawnBundleBadge(
            bundle.uid, badge, bundle.downloadSelectionKey, current.downloadSelectionKey, current.isVersionPinned
        )
        if (current.isManualUpdateEligible()) removeWithdrawnAlerts(setOf(bundle.uid))
    }

    private suspend fun checkManualUpdates(
        vararg bundleUids: Int,
        refreshMetadata: Boolean = false,
        userInitiated: Boolean = false,
        includeAutomatic: Boolean = false,
    ): String? = withContext(catalogRequestPolicy(allowMetered = userInitiated)) {
        fun RemotePatchBundle.eligible() = isManualUpdateEligible() ||
            (includeAutomatic && updatesAutomatically && enabled)
        val targetUids = bundleUids.toSet().takeIf { it.isNotEmpty() }
        migrateLegacyDiscoveryEndpoints(allowUnsafeNetwork = userInitiated) {
            it.eligible() && (targetUids == null || it.uid in targetUids)
        }
        val snapshot = store.state.value
        val manualBundles = snapshot.sources.values
            .filterIsInstance<RemotePatchBundle>()
            .filter { bundle ->
                bundle.eligible() &&
                    (targetUids == null || bundle.uid in targetUids)
            }
        // A skipped background check has no new information. In particular, keep the
        // automatic-source badges discovered by a foreground metadata-only refresh.
        val networkBlock = bundleVersionCheckBlock(downloadNetworkBlock(), userInitiated)
        if (networkBlock != null) {
            Log.d(tag, "Skipping manual update check because the network is down or metered.")
            if (manualBundles.isEmpty()) return@withContext null
            return@withContext app.getString(
                if (networkBlock == BundleUpdateNetworkBlock.METERED) R.string.bundle_update_metered
                else R.string.bundle_update_offline
            )
        }

        val fetched = manualBundles.map { bundle ->
            async {
                var failure: String? = null
                val result = try {
                    val generation = bundle.releaseCredentialGeneration()
                    val publicationKey = bundle.latestPublicationKey()
                    Triple(generation, publicationKey, bundle.availableUpdateOrNull(refresh = refreshMetadata))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(tag, "Failed to check manual update for ${bundle.name}", error)
                    failure = error.simpleMessage() ?: app.getString(R.string.patch_bundle_discovery_error)
                    null
                }
                Triple(bundle, result, failure)
            }
        }.awaitAll()

        var checkError = fetched.firstNotNullOfOrNull { it.third }
        withRemoteUpdatesIdleLock {
            val current = store.state.value
            val currentManualUids = current.sources.values
                .filterIsInstance<RemotePatchBundle>()
                .filter { bundle ->
                    bundle.eligible() &&
                        (targetUids == null || bundle.uid in targetUids)
                }
                .mapTo(mutableSetOf(), RemotePatchBundle::uid)
            val active = gitLabCredentials.generation.first()
            // Finish every suspension before the state transition is computed. The
            // final publication check inside the update lambda is non-suspending.
            val currentGenerations = mutableMapOf<Int, String?>()
            val failedGenerations = mutableSetOf<Int>()
            for ((fetchedFrom, result) in fetched) {
                if (result == null) continue
                val bundle = current.sources[fetchedFrom.uid] as? RemotePatchBundle ?: continue
                try {
                    currentGenerations[bundle.uid] = bundle.releaseCredentialGeneration()
                } catch (_: java.io.IOException) {
                    failedGenerations += bundle.uid
                }
            }
            val withdrawn = mutableSetOf<Int>()
            val appliedPublications = mutableListOf<Triple<String, RemotePatchBundle.PublishedRelease, String?>>()
            manualUpdateInfoFlow.update { map ->
                withdrawn.clear()
                val next = map.filterValues { it.visibleFor(active) }.toMutableMap()
                // The manual lane did not check automatic downloads. In particular, a failed
                // Wi-Fi download must not erase a known update discovered earlier on mobile data.
                next.keys.removeAll { uid ->
                    (targetUids == null || uid in targetUids) &&
                        (current.sources[uid] as? RemotePatchBundle)?.canHaveUpdateBadge() != true
                }

                fetched.forEach { (fetchedFrom, result) ->
                    val (generation, publicationKey, fetchedInfo) = result ?: return@forEach
                    val bundle = current.sources[fetchedFrom.uid] as? RemotePatchBundle
                        ?: return@forEach
                    if (bundle.uid !in currentManualUids) return@forEach
                    if (bundle.endpoint != fetchedFrom.endpoint) return@forEach
                    if (
                        bundle is JsonPatchBundle &&
                        fetchedFrom is JsonPatchBundle &&
                        bundle.releaseSelectionKey != fetchedFrom.releaseSelectionKey
                    ) {
                        return@forEach
                    }

                    if (bundle.uid in failedGenerations) {
                        if (checkError == null) checkError = app.getString(R.string.patch_bundle_discovery_error)
                        return@forEach
                    }
                    if (generation != currentGenerations[bundle.uid]) return@forEach
                    val answer = latestManualUpdateAnswer(fetchedFrom, publicationKey, generation, fetchedInfo)
                    if (!answer.allowed) return@forEach
                    if (publicationAlreadyApplied(bundle, publicationKey, generation, answer.publication)) return@forEach
                    val info = answer.asset
                    if (info == null) {
                        next.remove(bundle.uid)
                        if (bundle.isManualUpdateEligible()) withdrawn += bundle.uid
                        answer.publication?.let { appliedPublications += Triple(publicationKey, it, null) }
                        return@forEach
                    }
                    val latestSignature = normalizeVersionForCompare(info.version) ?: return@forEach
                    val artifactChanged = (bundle as? ExternalGraphqlPatchBundle)
                        ?.artifactDiffers(info, installedBundleSha256(bundle.uid))
                        ?: false
                    if (!artifactChanged && !bundle.isUpdateAvailable(info, forNotification = true)) {
                        next.remove(bundle.uid)
                        if (bundle.isManualUpdateEligible()) withdrawn += bundle.uid
                        answer.publication?.let { appliedPublications += Triple(publicationKey, it, null) }
                    } else {
                        val artifactIdentity = (bundle as? ExternalGraphqlPatchBundle)
                            ?.artifactNotificationIdentity(info)
                        val notificationIdentity = artifactIdentity?.let {
                            "$latestSignature|$it"
                        } ?: latestSignature
                        next[bundle.uid] = ManualBundleUpdateInfo(
                            latestVersion = info.version,
                            pageUrl = info.pageUrl,
                            notificationIdentity = notificationIdentity,
                            credentialGeneration = info.updateOwner(generation),
                        )
                        answer.publication?.let { appliedPublications += Triple(publicationKey, it, info.version) }
                    }
                }
                next
            }
            appliedPublications.forEach { (publicationKey, publication, badgeVersion) ->
                recordAppliedPublication(publicationKey, publication, badgeVersion)
            }
            removeWithdrawnAlerts(withdrawn)
        }
        checkError
    }

    suspend fun reorderBundles(prioritizedUids: List<Int>) = withTrackedReload {
        dispatchAction("Reorder bundles") { state ->
            val currentOrder = state.sources.keys.toList()
            if (currentOrder.isEmpty()) return@dispatchAction state

            val sanitized = LinkedHashSet(prioritizedUids.filter { it in currentOrder })
            if (sanitized.isEmpty()) return@dispatchAction state

            val finalOrder = buildList {
                addAll(sanitized)
                currentOrder.filterNotTo(this) { it in sanitized }
            }

            if (finalOrder == currentOrder) {
                return@dispatchAction state
            }

            finalOrder.forEachIndexed { index, uid ->
                dao.updateSortOrder(uid, index)
            }

            doReload()
        }
    }

    private inner class Update(
        private val force: Boolean = false,
        private val showToast: Boolean = false,
        private val allowUnsafeNetwork: Boolean = false,
        private val showProgress: Boolean = true,
        private val onPerBundleProgress: ((bundle: RemotePatchBundle, bytesRead: Long, bytesTotal: Long?) -> Unit)? = null,
        private val predicate: (bundle: RemotePatchBundle) -> Boolean = { true },
    ) : Action<State> {
        override fun toString() = if (force) "Redownload remote bundles" else "Update check"

        override suspend fun ActionContext.execute(
            current: State
        ): State {
            startRemoteUpdateJob(
                force = force,
                showToast = showToast,
                allowUnsafeNetwork = allowUnsafeNetwork,
                showProgress = showProgress,
                onPerBundleProgress = onPerBundleProgress,
                predicate = predicate
            )
            return current
        }

        override suspend fun catch(exception: Exception) {
            Log.e(tag, "Failed to update patches", exception)
            toast(R.string.patches_download_fail, exception.simpleMessage())
        }
    }

    private suspend fun startRemoteUpdateJob(
        force: Boolean,
        showToast: Boolean,
        allowUnsafeNetwork: Boolean,
        showProgress: Boolean,
        onPerBundleProgress: ((bundle: RemotePatchBundle, bytesRead: Long, bytesTotal: Long?) -> Unit)?,
        predicate: (bundle: RemotePatchBundle) -> Boolean,
    ) {
        val request = UpdateRequest(
            force,
            showToast,
            allowUnsafeNetwork,
            showProgress,
            onPerBundleProgress,
            predicate
        )
        updateJobMutex.withLock {
            if (updateJob?.isCompleted == false) {
                // Queue while holding the same mutex the active job uses before it drains
                // pending work. Otherwise the active job can finish between observing it
                // above and enqueueing here, leaving this request stranded with no runner.
                enqueueUpdateRequest(request)
            } else {
                updateJob = launchRemoteUpdateJob(request)
            }
        }
    }

    private suspend fun performRemoteUpdate(
        force: Boolean,
        showToast: Boolean,
        allowUnsafeNetwork: Boolean,
        showProgress: Boolean,
        onPerBundleProgress: ((bundle: RemotePatchBundle, bytesRead: Long, bytesTotal: Long?) -> Unit)?,
        onBundleUpdated: ((bundle: RemotePatchBundle, updatedName: String?, updatedVersion: String) -> Unit)?,
        predicate: (bundle: RemotePatchBundle) -> Boolean,
        refreshMetadata: Boolean = false,
        keepDownloadedRelease: Boolean = false,
        selectionOverrides: Map<Int, RemotePatchBundle> = emptyMap(),
        discoverySelections: Map<Int, RepositoryBundleSettings> = emptyMap(),
        selectedDownloads: SelectedBundleDownloads? = null,
        importedSettings: Map<Int, ImportedSelection> = emptyMap(),
        onBundleCommitted: ((RemotePatchBundle) -> Unit)? = null,
    ): RemoteUpdateResult = withContext(catalogRequestPolicy(allowMetered = allowUnsafeNetwork)) {
        // Imported candidates join the same private set after any legacy endpoint handoff.
        val selectionOverrides = selectionOverrides.toMutableMap()
        val progressStartedOrder = if (showProgress) bundleUpdateProgressOrder() else 0L
        var updateFailed = false
        try {
            recoverSelections()
            if (showProgress) {
                cancelBundleUpdateAutoClear()
            }
            val networkBlock = downloadNetworkBlock(allowUnsafeNetwork)
            if (networkBlock != null) {
                Log.d(tag, "Skipping update check because the network is down or metered.")
                updateFailed = true
                val error = app.getString(
                    if (networkBlock == BundleUpdateNetworkBlock.METERED) R.string.bundle_update_metered
                    else R.string.bundle_update_offline
                )
                if (showToast) toast(R.string.patches_download_fail, error)
                if (showProgress) {
                    cancelBundleUpdateAutoClear()
                    bundleUpdateProgressFlow.value = null
                }
                return@withContext RemoteUpdateResult(error = error)
            }

            // Metadata and earlier bundles can take time; the network may change before each payload.
            suspend fun requireDownloadNetwork() {
                downloadNetworkBlock(allowUnsafeNetwork)?.let { block ->
                    error(app.getString(if (block == BundleUpdateNetworkBlock.METERED) R.string.bundle_update_metered
                        else R.string.bundle_update_offline))
                }
            }
            // Prepare unpinned candidates and legacy pins without publishing their sidecars.
            for ((uid, selection) in importedSettings) {
                val current = selection.source
                selectionOverrides[uid] = when {
                    selection.pinsDiscoveryBundle || selection.reversesMigration -> current.legacyPin(selection.endpoint, selection.settings)
                    current is JsonPatchBundle -> current.withRepositorySettings(selection.settings)
                    else -> error("Unexpected imported release source")
                }
            }
            if (importedSettings.isNotEmpty()) {
                migrateLegacyDiscoveryEndpoints(allowUnsafeNetwork, selectionOverrides, predicate)
            }
            fun isTarget(bundle: RemotePatchBundle) = predicate(bundle) &&
                selectedDownloads?.matches(bundle.uid, bundle.downloadSelectionKey) != false
            // Settings already chose a candidate from the current sidecar. Hydrating the old
            // channel here can replace that baseline before the candidate even starts its lookup.
            if (selectionOverrides.isEmpty()) migrateLegacyDiscoveryEndpoints(allowUnsafeNetwork, predicate = ::isTarget)
            val targets = store.state.value.sources.values
                .filterIsInstance<RemotePatchBundle>()
                .filter(::isTarget)
                .map { bundle ->
                    if (bundle.uid in importedSettings) {
                        val candidate = selectionOverrides.getValue(bundle.uid)
                        candidate.stageImportedSelection(bundle).also { selectionOverrides[bundle.uid] = it }
                    } else selectionOverrides[bundle.uid] ?: bundle
                }

            if (targets.isEmpty()) {
                if (showToast) toast(R.string.patches_update_unavailable)
                if (showProgress) {
                    cancelBundleUpdateAutoClear()
                    bundleUpdateProgressFlow.value = null
                }
                return@withContext RemoteUpdateResult()
            }

            markActiveUpdateUids(targets.map(RemotePatchBundle::uid).toSet())

            if (showProgress) {
                bundleUpdateProgressFlow.value = BundleUpdateProgress(
                    total = currentUpdateTotal(targets.size),
                    completed = 0,
                    phase = BundleUpdatePhase.Checking,
                    startedOrder = progressStartedOrder,
                )
            }

            var hadBundleFailures = false
            var lastUpdateError: Throwable? = null
            val selectionHistory = mutableMapOf<RemotePatchBundle, String>()
            val updated: Map<RemotePatchBundle, PatchBundleDownloadResult> = try {
                val results = LinkedHashMap<RemotePatchBundle, PatchBundleDownloadResult>()
                var completed = 0

                for (bundle in targets) {
                    val total = currentUpdateTotal(targets.size)
                    if (total <= 0) {
                        if (showProgress) {
                            bundleUpdateProgressFlow.value = null
                        }
                        return@withContext RemoteUpdateResult()
                    }
                    if (isRemoteUpdateCancelled(bundle.uid)) {
                        completed = (completed + 1).coerceAtMost(total)
                        if (showProgress) {
                            bundleUpdateProgressFlow.update { progress ->
                                progress?.copy(
                                    completed = completed,
                                    currentBundleName = progressLabelFor(bundle),
                                    phase = BundleUpdatePhase.Finalizing,
                                    bytesRead = 0L,
                                    bytesTotal = null,
                                )
                            }
                        }
                        continue
                    }

                    Log.d(tag, "Updating patch bundle: ${bundle.name}")

                    if (showProgress) {
                        bundleUpdateProgressFlow.value = BundleUpdateProgress(
                            total = total,
                            completed = completed.coerceAtMost(total),
                            currentBundleName = progressLabelFor(bundle),
                            phase = BundleUpdatePhase.Checking,
                            bytesRead = 0L,
                            bytesTotal = null,
                            startedOrder = progressStartedOrder,
                        )
                    }
                    onPerBundleProgress?.invoke(bundle, 0L, null)
                    var progressNotification: DownloadProgressNotifier.Session? = null

                    val onProgress: PatchBundleDownloadProgress = { bytesRead, bytesTotal ->
                        if (isRemoteUpdateCancelled(bundle.uid)) {
                            throw BundleUpdateCancelled(bundle.uid)
                        }
                        if (showProgress) {
                            bundleUpdateProgressFlow.update { progress ->
                                progress?.copy(
                                    currentBundleName = progressLabelFor(bundle),
                                    phase = BundleUpdatePhase.Downloading,
                                    bytesRead = bytesRead,
                                    bytesTotal = bytesTotal,
                                )
                            }
                        }
                        if (showProgress && onPerBundleProgress == null) {
                            val notification = progressNotification
                                ?: downloadProgressNotifier.begin(bundleImportLabel(bundle.endpoint, progressLabelFor(bundle))).also {
                                    progressNotification = it
                                }
                            notification.update(bytesRead, bytesTotal)
                        }
                        onPerBundleProgress?.invoke(bundle, bytesRead, bytesTotal)
                    }

                    var bundleFailed = false
                    val badge = manualUpdateInfoFlow.value[bundle.uid]
                    val lookupGeneration = runCatching { bundle.releaseCredentialGeneration() }.getOrNull()
                    val publicationKey = runCatching { bundle.latestPublicationKey() }.getOrNull()
                    // A pin or an uncommitted selection does not check the current notification channel.
                    val checksChannel = !bundle.isVersionPinned && bundle.uid !in selectionOverrides
                    var canWithdraw = false
                    val historyIdentity = runCatching { bundle.changelogHistoryIdentity() }.getOrNull()
                    val result = try {
                        withTimeout(REMOTE_BUNDLE_UPDATE_TIMEOUT_MS) {
                            // A dismissed version picker leaves no artifact to refresh or download.
                            if (bundle is JsonPatchBundle && bundle.useSpecificVersion && bundle.selectedVersion == null) {
                                return@withTimeout null
                            }
                            val refreshed = if (refreshMetadata) bundle.fetchLatestReleaseInfo(refresh = true) else null
                            if (force) {
                                bundle.downloadLatest(onProgress, ::requireDownloadNetwork)
                            } else {
                                // A cached or blank version can also make update() return null.
                                canWithdraw = checksChannel && normalizeVersionForCompare(refreshed?.version) != null
                                val external = bundle as? ExternalGraphqlPatchBundle
                                if (external == null) {
                                    bundle.update(onProgress, ::requireDownloadNetwork)
                                } else {
                                    val latest = external.fetchLatestReleaseInfo()
                                    if (
                                        external.artifactDiffers(
                                            latest,
                                            installedBundleSha256(external.uid)
                                        )
                                    ) {
                                        external.downloadLatest(onProgress, ::requireDownloadNetwork)
                                    } else {
                                        external.update(onProgress, ::requireDownloadNetwork)
                                    }
                                }
                            }
                        }
                    } catch (e: BundleUpdateCancelled) {
                        canWithdraw = false
                        null
                    } catch (e: TimeoutCancellationException) {
                        bundleFailed = true
                        hadBundleFailures = true
                        updateFailed = true
                        if (lastUpdateError == null) lastUpdateError = e
                        Log.e(tag, "Timed out while updating patch bundle: ${bundle.name}", e)
                        null
                    } catch (e: CancellationException) {
                        progressNotification?.cancel()
                        throw e
                    } catch (e: Exception) {
                        if (e is NoAvailableBundleException && checksChannel) {
                            canWithdraw = true
                        } else {
                            bundleFailed = true
                            hadBundleFailures = true
                            updateFailed = true
                            if (lastUpdateError == null) lastUpdateError = e
                            Log.e(tag, "Failed to update patch bundle: ${bundle.name}", e)
                        }
                        null
                    }

                    if (result == null && !bundleFailed && canWithdraw) {
                        // This job owns the update slot, so it does not wait for idle here.
                        updateJobMutex.withLock {
                            if (!isRemoteUpdateCancelled(bundle.uid)) {
                                val answer = if (publicationKey == null) ManualUpdateAnswer(true, null, null)
                                    else latestManualUpdateAnswer(bundle, publicationKey, lookupGeneration, null)
                                val latest = answer.asset
                                val latestNeedsDownload = latest != null &&
                                    (bundle.isUpdateAvailable(latest) ||
                                        (bundle as? ExternalGraphqlPatchBundle)?.artifactDiffers(
                                            latest, installedBundleSha256(bundle.uid)
                                        ) == true)
                                if (answer.allowed && !latestNeedsDownload) clearWithdrawnDownload(bundle, badge)
                            }
                        }
                    }
                    when {
                        result != null -> progressNotification?.complete()
                        bundleFailed -> progressNotification?.fail()
                        else -> progressNotification?.cancel()
                    }

                    val downloadedName = if (result != null) {
                        runCatching {
                            PatchBundle(bundle.patchesJarFile.absolutePath).manifestAttributes?.name
                        }.getOrNull()?.trim().takeUnless { it.isNullOrBlank() }
                    } else {
                        null
                    }
                    val displayLabel = progressLabelFor(bundle)
                    if (downloadedName != null && showProgress) {
                        bundleUpdateProgressFlow.update { progress ->
                            progress?.copy(currentBundleName = displayLabel)
                        }
                    }

                    val nextTotal = currentUpdateTotal(targets.size)
                    completed = (completed + 1).coerceAtMost(nextTotal)
                    if (showProgress) {
                        bundleUpdateProgressFlow.update { progress ->
                            progress?.copy(
                                completed = completed,
                                currentBundleName = displayLabel,
                                phase = BundleUpdatePhase.Finalizing,
                                bytesRead = 0L,
                                bytesTotal = null,
                            )
                        }
                    }

                    if (result != null) {
                        results[bundle] = result
                        if (historyIdentity != null) {
                            if (bundle.uid in selectionOverrides) selectionHistory[bundle] = historyIdentity
                            else runCatching {
                                recordChangelog(
                                    bundle,
                                    result.changelogAsset ?: bundle.fetchLatestReleaseInfo(),
                                    historyIdentity,
                                    keepDownloadedRelease = keepDownloadedRelease
                                )
                            }
                        }
                        onBundleUpdated?.invoke(
                            bundle,
                            downloadedName ?: displayLabel,
                            result.versionSignature
                        )
                    }
                }

                results
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(tag, "Failed to update patches", e)
                updateFailed = true
                hadBundleFailures = true
                if (lastUpdateError == null) lastUpdateError = e
                emptyMap()
            }

            val failureMessage = if (hadBundleFailures) {
                lastUpdateError?.simpleMessage() ?: app.getString(R.string.patch_bundle_discovery_error)
            } else null
            if (updated.isEmpty()) {
                if (showToast) {
                    if (hadBundleFailures) {
                        toast(R.string.patches_download_fail, lastUpdateError?.simpleMessage()
                            ?: app.getString(R.string.patch_bundle_discovery_error))
                    } else {
                        toast(R.string.patches_update_unavailable)
                    }
                }
                return@withContext RemoteUpdateResult(error = failureMessage)
            }

            val updatedUids = updated.keys.mapTo(mutableSetOf(), RemotePatchBundle::uid)
            withContext(NonCancellable) {
                // Store commits outlive their caller; keep the update slot until they finish.
                withTrackedReload {
                    // A migrated identity becomes current only after Redux accepts the reload.
                    // Keep notes for earlier commits even if a later sibling fails.
                    val importedHistory = mutableListOf<suspend () -> Unit>()
                    dispatchUpdate(afterReload = { importedHistory.forEach { it() } }) { markChanged ->
                        updated.forEach { (src, downloadResult) ->
                            val previous = checkNotNull(dao.getProps(src.uid)) { "Missing bundle ${src.uid}" }
                            val imported = importedSettings[src.uid]?.settings
                            val settings = discoverySelections[src.uid] ?: imported
                            val archive = if (settings != null) src.stagedReleaseFile else src.patchesJarFile
                            val rawName = runCatching {
                                PatchBundle(archive.absolutePath).manifestAttributes?.name
                            }.getOrNull()?.trim().takeUnless { it.isNullOrBlank() } ?: src.name
                            val name = ensureUniqueName(rawName, src.uid)
                            val now = System.currentTimeMillis()

                            suspend fun saveProperties() = updateDb(src.uid) {
                                it.copy(
                                    source = if (settings != null) SourceInfo.from(src.endpoint) else it.source,
                                    versionHash = downloadResult.versionSignature,
                                    lastNotifiedVersion = null,
                                    name = name,
                                    createdAt = downloadResult.assetCreatedAtMillis ?: it.createdAt,
                                    updatedAt = now
                                )
                            }

                            if (settings != null) {
                                // Room can still fail after the transaction body returns. Recheck the
                                // durable row before undoing files in case the commit actually succeeded.
                                if (imported != null) {
                                    val active = checkNotNull(src.importBaseline)
                                    val current = store.state.value.sources[src.uid] as? RemotePatchBundle
                                    check(current != null && current::class == active::class &&
                                        current.downloadSelectionKey == active.downloadSelectionKey &&
                                        active.ownsDiscoveryMetadata() && previous.source.toString() == active.endpoint &&
                                        previous.versionHash == active.installedVersionSignature)
                                }
                                fun committed() {
                                    markChanged(src.uid)
                                    onBundleCommitted?.invoke(src)
                                }
                                var readAttempts = 0
                                src.commitReleaseSelection(
                                    settings, rolledBack = {
                                        withContext(NonCancellable) {
                                            // Preferences can change while recovery waits for Room. Only
                                            // compare the publication, including same-version replacements.
                                            val current = try {
                                                dao.getProps(src.uid)
                                            } catch (error: Exception) {
                                                // Restore can still read the full row when both projections fail.
                                                if (imported == null || ++readAttempts < 2) throw error
                                                dao.all().firstOrNull { it.uid == src.uid }?.let { row ->
                                                    previous.copy(source = row.source, versionHash = row.versionHash,
                                                        name = row.name, createdAt = row.createdAt, updatedAt = row.updatedAt)
                                                }
                                            }
                                            current != null && current.source == previous.source &&
                                                current.versionHash == previous.versionHash &&
                                                current.name == previous.name && current.createdAt == previous.createdAt &&
                                                current.updatedAt == previous.updatedAt
                                        }
                                    },
                                    onDurableChange = ::committed,
                                    onUnresolved = { pendingSelections[src.uid] = it },
                                    withChangelogLock = { block ->
                                        changelogHistoryMutex.withLock { block() }
                                    }
                                ) { publish ->
                                    db.withTransaction {
                                        // A second source can claim the old URL while its pin downloads.
                                        if (src.movesDiscoveryEndpoint) {
                                            check(dao.all().none { it.uid != src.uid && it.source.toString() == src.endpoint })
                                        }
                                        saveProperties()
                                        publish()
                                    }
                                    // Room committed even if clearing history or reloading fails next.
                                    committed()
                                }
                                if (imported == null) {
                                    changelogHistoryMutex.withLock { changelogStore(src.uid).clear() }
                                } else {
                                    val identity = selectionHistory.remove(src)
                                    val asset = downloadResult.changelogAsset
                                    if (identity != null && asset != null) importedHistory.add {
                                        runCatching { recordChangelog(src, asset, identity) }
                                    }
                                }
                            } else {
                                (selectionOverrides[src.uid] as? JsonPatchBundle)?.repositorySettings?.let {
                                    RepositoryBundleSettingsStore.write(directoryOf(src.uid), it)
                                }
                                saveProperties()
                                markChanged(src.uid)
                            }
                        }

                        doReload(updatedUids)
                    }
                }

                // Only the committed channel owns the downloaded notes. Keep the pre-download
                // identity so a later account or source change still rejects this writer.
                selectionHistory.forEach { (bundle, identity) ->
                    updated.getValue(bundle).changelogAsset?.let { asset ->
                        runCatching { recordChangelog(bundle, asset, identity) }
                    }
                }

                updateJobMutex.withLock {
                    manualUpdateInfoFlow.update { currentMap -> currentMap - updatedUids }
                    runCatching {
                        removeUpdatedBundleNotifications(app, updatedUids)
                    }.onFailure { error -> Log.w(tag, "Failed to refresh bundle update notification", error) }
                }
                if (showToast) {
                    if (hadBundleFailures) toast(R.string.patches_download_fail,
                        lastUpdateError?.simpleMessage() ?: app.getString(R.string.patch_bundle_discovery_error))
                    else toast(R.string.patches_update_success)
                }
            }
            RemoteUpdateResult(updated = true, error = failureMessage)
        } catch (cancel: CancellationException) {
            updateFailed = true
            throw cancel
        } catch (error: Exception) {
            updateFailed = true
            Log.e(tag, "Failed to update patch bundles", error)
            if (showToast) toast(R.string.patches_download_fail, error.simpleMessage())
            return@withContext RemoteUpdateResult(
                error = error.simpleMessage() ?: app.getString(R.string.patch_bundle_discovery_error)
            )
        } finally {
            selectionOverrides.values.forEach { it.discardReleaseSelection() }
            withContext(NonCancellable) {
                if (showProgress) {
                    val progress = bundleUpdateProgressFlow.value
                    if (updateFailed || progress == null || progress.completed < progress.total) {
                        cancelBundleUpdateAutoClear()
                        bundleUpdateProgressFlow.value = null
                    } else {
                        scheduleBundleUpdateProgressClear()
                    }
                }
                clearActiveUpdateState()
            }
        }
    }

    private class BundleUpdateCancelled(val uid: Int) : Exception()

    private fun suggestedVersionsForRevanced(patches: Set<RevancedPatch>): Map<String, String?> {
        val versionCounts = patches.revancedMostCommonCompatibleVersions(countUnusedPatches = true)

        return versionCounts.mapValues { (_, versions) ->
            if (versions.keys.size < 2) {
                return@mapValues versions.keys.firstOrNull()
            }

            var currentHighestPatchCount = -1
            versions.entries.last { (_, patchCount) ->
                if (patchCount >= currentHighestPatchCount) {
                    currentHighestPatchCount = patchCount
                    true
                } else false
            }.key
        }
    }

    data class BundleVersionMatch(
        val bundleUid: Int,
        val versionOverride: String?,
        val targetsAllVersions: Boolean,
        val usesUniversalFallback: Boolean = false
    )

    data class VersionSelectionAssessment(
        val isAllowed: Boolean,
        val suggestedVersion: String?,
        val suggestedVersionCodes: Set<Long> = emptySet(),
        val canContinueWithUniversalFallback: Boolean = false,
        val requiresUniversalPatchesEnabled: Boolean = false,
        val missingBuild: String? = null
    )

    private data class BundleVersionCandidate(
        val bundleUid: Int,
        val score: Int,
        val versionOverride: String?,
        val targetsAllVersions: Boolean,
        val usesUniversalFallback: Boolean
    )

    private enum class RevancedPatcherVersion(
        val versionName: String,
        val storageValue: String
    ) {
        V21(versionName = "21.0.0", storageValue = "21"),
        V22(versionName = "22.0.0", storageValue = "22");

        companion object {
            fun fromStorage(value: String): RevancedPatcherVersion? = entries.firstOrNull {
                it.storageValue == value
            }
        }
    }

    data class State(
        val sources: PersistentMap<Int, PatchBundleSource> = persistentMapOf(),
        val info: PersistentMap<Int, PatchBundleInfo.Global> = persistentMapOf(),
        val metadataLoaded: Boolean = true
    )

    data class BundleUpdateProgress(
        val total: Int,
        val completed: Int,
        val currentBundleName: String? = null,
        val phase: BundleUpdatePhase = BundleUpdatePhase.Checking,
        val bytesRead: Long = 0L,
        val bytesTotal: Long? = null,
        val startedOrder: Long = 0L,
    )

    enum class BundleUpdatePhase {
        Checking,
        Downloading,
        Finalizing,
    }

    data class ImportProgress(
        val processed: Int,
        val total: Int,
        val currentBundleName: String? = null,
        val phase: BundleImportPhase = BundleImportPhase.Processing,
        val bytesRead: Long = 0L,
        val bytesTotal: Long? = null,
        val isStepBased: Boolean = false,
        val bundleCount: Int = total,
        val startedOrder: Long = 0L,
    ) {
        val ratio: Float?
            get() {
                val safeTotal = total.coerceAtLeast(1)
                val clampedProcessed = processed.coerceIn(0, safeTotal)
                if (clampedProcessed >= safeTotal) return 1f

                val totalBytes = bytesTotal?.takeIf { it > 0L }
                    ?: return (clampedProcessed.toFloat() / safeTotal).coerceIn(0f, 1f)

                val perStepFraction = (bytesRead.toFloat() / totalBytes).coerceIn(0f, 1f)
                return ((clampedProcessed + perStepFraction) / safeTotal).coerceIn(0f, 1f)
            }
    }

    enum class BundleImportPhase {
        Processing,
        Downloading,
        Finalizing,
    }

    // Each instance marks one publication. With value equality, StateFlow would discard a
    // refresh confirming the same version and let an older metered check erase its badge.
    class ManualBundleUpdateInfo(
        val latestVersion: String?,
        val pageUrl: String?,
        val notificationIdentity: String,
        internal val credentialGeneration: String? = null,
    ) {
        internal fun visibleFor(activeGeneration: String?) =
            credentialGeneration == null || credentialGeneration == activeGeneration
    }

    private fun normalizeVersionForCompare(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val noPrefix = trimmed.removePrefix("v").removePrefix("V")
        val noBuild = noPrefix.substringBefore('+')
        return noBuild.ifBlank { null }
    }

    private companion object {
        const val LOCAL_IMPORT_STEPS = 2
        const val LOCAL_BUNDLE_HINT_FILE = "bundle_hint.txt"
        const val REVANCED_PATCHER_HINT_FILE = "revanced_patcher_hint.txt"
        val supportedBundleExtensions = setOf("rvp", "mpp", "reseam")
        const val REMOTE_BUNDLE_UPDATE_TIMEOUT_MS = 120_000L

    }

    private data class DiscoveryImportRequest(
        val key: String,
        val bundle: ExternalBundleSnapshot,
        val searchUpdate: Boolean,
        val autoUpdate: Boolean,
        val preferLatestAcrossChannels: Boolean
    )

    data class DiscoveryImportProgress(
        val bytesRead: Long,
        val bytesTotal: Long?,
        val status: DiscoveryImportStatus
    )

    enum class DiscoveryImportStatus {
        Queued,
        Importing
    }

    enum class DiscoveryImportEnqueueResult {
        Started,
        Queued,
        Duplicate
    }

    private fun updateDiscoveryQueuedLocked() {
        discoveryImportQueuedFlow.value = discoveryImportQueuedKeys.toSet()
    }

    private suspend fun runDiscoveryImportQueue() {
        var completed = 0
        while (true) {
            val request = discoveryImportMutex.withLock {
                val next = discoveryImportQueue.removeFirstOrNull()
                if (next != null) {
                    discoveryImportQueuedKeys.remove(next.key)
                }
                updateDiscoveryQueuedLocked()
                next
            } ?: break

            val bundleKey = request.key
            val label = discoveryImportLabel(request.bundle, request.preferLatestAcrossChannels)
            discoveryImportProgressFlow.update { current ->
                current + (bundleKey to DiscoveryImportProgress(0L, null, DiscoveryImportStatus.Importing))
            }
            updateDiscoveryImportBanner(
                completed = completed,
                total = discoveryImportTotal(completed),
                label = label,
                phase = BundleImportPhase.Processing,
                bytesRead = 0L,
                bytesTotal = null
            )
            try {
                withContext(NonCancellable) {
                    createRemoteFromDiscovery(
                        bundle = request.bundle,
                        searchUpdate = request.searchUpdate,
                        autoUpdate = request.autoUpdate,
                        preferLatestAcrossChannels = request.preferLatestAcrossChannels,
                        onProgress = { bytesRead, bytesTotal ->
                            discoveryImportProgressFlow.update { current ->
                                if (!current.containsKey(bundleKey)) current
                                else current + (bundleKey to DiscoveryImportProgress(bytesRead, bytesTotal, DiscoveryImportStatus.Importing))
                            }
                            updateDiscoveryImportBanner(
                                completed = completed,
                                total = discoveryImportTotal(completed),
                                label = label,
                                phase = BundleImportPhase.Downloading,
                                bytesRead = bytesRead,
                                bytesTotal = bytesTotal
                            )
                        }
                    )
                }
            } catch (e: CancellationException) {
                Log.w(tag, "Discovery import cancelled for $label", e)
            } catch (e: Exception) {
                toast(R.string.patches_download_fail, e.simpleMessage())
            } finally {
                discoveryImportProgressFlow.update { current -> current - bundleKey }
                completed += 1
                val total = discoveryImportTotal(completed - 1)
                if (discoveryImportQueue.isEmpty()) {
                    updateDiscoveryImportBanner(
                        completed = completed,
                        total = total.coerceAtLeast(completed),
                        label = label,
                        phase = BundleImportPhase.Finalizing,
                        bytesRead = 0L,
                        bytesTotal = null
                    )
                }
            }
        }
    }

    private fun discoveryImportTotal(completed: Int): Int {
        val queued = discoveryImportQueuedFlow.value.size
        return (completed + queued + 1).coerceAtLeast(1)
    }

    private fun updateDiscoveryImportBanner(
        completed: Int,
        total: Int,
        label: String,
        phase: BundleImportPhase,
        bytesRead: Long,
        bytesTotal: Long?
    ) {
        setBundleImportProgress(
            ImportProgress(
                processed = completed.coerceAtMost(total),
                total = total.coerceAtLeast(1),
                currentBundleName = label,
                phase = phase,
                bytesRead = bytesRead,
                bytesTotal = bytesTotal,
            )
        )
    }

    private fun discoveryImportLabel(
        bundle: ExternalBundleSnapshot,
        preferLatestAcrossChannels: Boolean
    ): String {
        val owner = bundle.ownerName.trim()
        val repo = bundle.repoName.trim()
        val identity = listOf(owner, repo).filter { it.isNotBlank() }.joinToString("/").ifBlank {
            bundle.sourceUrl
        }
        val channel = when {
            preferLatestAcrossChannels -> "latest"
            bundle.isPrerelease -> "pre-release"
            else -> "release"
        }
        return "$identity $channel patch bundle"
    }
}
