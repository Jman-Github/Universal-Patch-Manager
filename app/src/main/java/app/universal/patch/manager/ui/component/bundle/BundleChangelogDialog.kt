package app.universal.patch.manager.ui.component.bundle

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.bundles.isSameRelease
import app.universal.patch.manager.domain.bundles.mergePatchBundleChangelogs
import app.universal.patch.manager.domain.manager.GitLabCredentialReadException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.universal.patch.manager.ui.component.design.CircularProgressIndicator
import app.universal.patch.manager.ui.component.design.Button
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.universal.patch.manager.domain.bundles.ExternalGraphqlPatchBundle
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.bundles.RemotePatchBundle
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.network.dto.ReVancedAsset
import app.universal.patch.manager.ui.component.CheckedFilterChip
import app.universal.patch.manager.ui.component.ColumnWithScrollbar
import app.universal.patch.manager.ui.component.FullscreenDialog
import app.universal.patch.manager.ui.component.settings.Changelog
import app.universal.patch.manager.util.relativeTime
import app.universal.patch.manager.util.simpleMessage
import app.universal.patch.manager.R
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BundleChangelogDialog(
    src: RemotePatchBundle,
    title: String = stringResource(R.string.bundle_changelog),
    forAvailableUpdate: Boolean = false,
    availableUpdateIdentity: String? = null,
    subject: AppChangelogSubject? = null,
    detailsLoading: Boolean = false,
    appliedVersion: String? = null,
    installedBundleVersion: String? = null,
    sourceSelector: @Composable () -> Unit = {},
    onDismissRequest: () -> Unit,
) {
    val bundleRepo = koinInject<PatchBundleRepository>()
    var refreshKey by remember { mutableStateOf(0) }
    val account by bundleRepo.changelogAccountRevision.collectAsStateWithLifecycle()
    val revisionKey = remember(src) { src.changelogRevisionKey() }
    // The manifest is temporarily absent while the repository rebuilds details.
    var lastRelease by remember(revisionKey) { mutableStateOf(installedBundleVersion) }
    if (!detailsLoading) SideEffect { lastRelease = installedBundleVersion }
    val release = if (detailsLoading) lastRelease else installedBundleVersion
    // A numeric lookup can establish the publisher during this very request. Keep
    // the request across equivalent reloads, but not across a publisher change.
    var owner by remember(
        revisionKey, account, forAvailableUpdate, availableUpdateIdentity, appliedVersion, release
    ) { mutableStateOf(ChangelogRequest(src)) }
    val request = if (owner.accepts(src)) owner else ChangelogRequest(src)
    if (request !== owner) SideEffect { owner = request }
    var state: BundleChangelogState by remember(request) {
        mutableStateOf(BundleChangelogState.Loading)
    }

    val success = state as? BundleChangelogState.Success
    val cached = state as? BundleChangelogState.Cached
    // Only offline content follows disk changes. Online writes must not restart the fetch
    // or replace in-memory releases that fall outside the storage limit.
    val sourceRevision = remember(bundleRepo, src.uid) { bundleRepo.changelogRevisionFor(src.uid) }
    val revision = if (cached != null) sourceRevision.collectAsStateWithLifecycle().value else null
    var offlineEntries by remember(cached, revision) {
        mutableStateOf<List<PatchBundleChangelogEntry>?>(null)
    }
    LaunchedEffect(cached, revision) {
        if (cached == null) return@LaunchedEffect
        try {
            if (cached.identity != src.changelogHistoryIdentity()) throw GitLabCredentialReadException()
            val entries = bundleRepo.getChangelogHistory(src)
            if (cached.identity != src.changelogHistoryIdentity()) throw GitLabCredentialReadException()
            // A retry may have lost the network after our own latest write evicted a match.
            // Once this source changes again, follow disk alone so a trim can remove notes.
            val prior = cached.previous?.takeIf { it.revision == revision }
            offlineEntries = if (prior == null) entries else {
                mergePatchBundleChangelogs(prior.history, entries, Int.MAX_VALUE)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            state = BundleChangelogState.Error(error)
        }
    }
    val history = success?.history ?: offlineEntries
    val throughVersion = if (success != null) success.asset.version else installedBundleVersion
    var filtered by remember(history, subject, appliedVersion, throughVersion, account) {
        mutableStateOf<List<PatchBundleChangelogEntry>?>(null)
    }
    val matches = if (detailsLoading) emptyList() else filtered.orEmpty()
    var showLatest by remember(request) { mutableStateOf(false) }
    LaunchedEffect(history, subject, appliedVersion, throughVersion, account) {
        if (history != null && subject != null && appliedVersion != null) {
            filtered = withContext(Dispatchers.Default) {
                relevantPatchReleases(history, appliedVersion, throughVersion, subject)
            }
        }
    }
    LaunchedEffect(request, refreshKey) {
        state = BundleChangelogState.Loading
        state = try {
            val initialIdentity = src.changelogHistoryIdentity()
            val previous = success ?: cached?.previous?.takeIf { it.revision == sourceRevision.value }
            var result = try {
                src.fetchLatestChangelog(forAvailableUpdate)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is GitLabCredentialReadException || subject == null || appliedVersion == null) throw error
                state = BundleChangelogState.Cached(initialIdentity, error, previous?.takeIf { it.identity == initialIdentity })
                return@LaunchedEffect
            }
            // A numeric Discovery lookup can fill in the owner and repo. Use only the
            // resolved history, never rows from the incomplete identity.
            var historyIdentity = src.changelogHistoryIdentity()
            if (!result.matchesSource(src)) {
                result = src.fetchLatestChangelog(forAvailableUpdate)
                historyIdentity = src.changelogHistoryIdentity()
                if (!result.matchesSource(src)) throw GitLabCredentialReadException()
            }
            val pendingLookup = src is ExternalGraphqlPatchBundle && src.mayResolveHistoryIdentity()
            if (initialIdentity != historyIdentity && src !is ExternalGraphqlPatchBundle) {
                throw GitLabCredentialReadException()
            }
            suspend fun recordLatest(identity: String = historyIdentity) {
                try {
                    bundleRepo.recordChangelog(src, result, identity)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A history write failure must not prevent reading downloaded notes.
                }
            }
            var latest = PatchBundleChangelogEntry.fromAsset(result.asset, result.hasReleaseBody)
            // A retry can already know the repository while the shared latest cache
            // still contains a mirror summary. Prefer a matching resolved row in both views.
            val provisional = pendingLookup || result.provisional
            fun displayLatest(rows: List<PatchBundleChangelogEntry>, identity: String = historyIdentity): BundleChangelogState.Success {
                if (!result.matchesSource(src)) throw GitLabCredentialReadException()
                val match = if (!result.hasReleaseBody && (provisional || identity != historyIdentity)) {
                    rows.firstOrNull { it.isSameRelease(latest) }
                } else null
                return BundleChangelogState.Success(
                    asset = if (match == null) result.asset else result.asset.copy(
                        description = match.description, pageUrl = match.pageUrl
                    ),
                    history = if (match == null) mergePatchBundleChangelogs(rows, listOf(latest), Int.MAX_VALUE) else rows,
                    identity = identity
                )
            }
            if (subject == null || appliedVersion == null) {
                if (!provisional) recordLatest()
                val rows = if (provisional && !pendingLookup) bundleRepo.getChangelogHistory(src) else emptyList()
                state = BundleChangelogState.Success(displayLatest(rows).asset)
                return@LaunchedEffect
            }
            // Only an explicitly opened app changelog fetches earlier releases. List
            // indicators read the existing history without making network requests.
            // Retry can follow a write that already evicted the matching release. The
            // remembered state is source/account scoped; also check the resolved identity.
            val retained = previous?.takeIf { it.identity == historyIdentity }?.history.orEmpty()
            var priorRows = retained
            var available = displayLatest(priorRows)
            val synced = try {
                // Recording the latest release can evict the only matching earlier release.
                val cached = if (pendingLookup) emptyList() else bundleRepo.getChangelogHistory(src)
                if (!provisional) recordLatest()
                if (historyIdentity != src.changelogHistoryIdentity()) throw GitLabCredentialReadException()
                priorRows = mergePatchBundleChangelogs(retained, cached, Int.MAX_VALUE)
                available = displayLatest(priorRows)
                // A known warm origin can still prove foreign when the ID lookup finishes.
                state = when {
                    !pendingLookup -> available
                    result.discoveryOrigin?.hasNames == true -> BundleChangelogState.Loading
                    else -> BundleChangelogState.Success(result.asset)
                }
                // Both history sync and the JSON provider read the install asset. A restored
                // pin with saved notes can use local history without renewing its link.
                if (src.supportsHistoricalChangelog && src.restoredChangelogPin() == null) {
                    bundleRepo.synchronizeScopedChangelogHistory(src, includeFetched = true)
                } else RemotePatchBundle.FetchedHistory(historyIdentity, cached)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: GitLabCredentialReadException) {
                throw error
            } catch (error: Exception) {
                available = available.copy(historyError = error)
                null
            }
            val resolvedIdentity = src.changelogHistoryIdentity()
            val staleHistory = synced != null && synced.identity != resolvedIdentity
            val history = synced?.entries.orEmpty()
            if (staleHistory || historyIdentity != resolvedIdentity || (provisional && !pendingLookup) || !result.matchesSource(src)) {
                if (src !is ExternalGraphqlPatchBundle) throw GitLabCredentialReadException()
                // A cached latest can leave Discovery unresolved until history loads.
                // A failed request can still resolve the source. Read its skipped releases
                // before the latest write can evict them at a low storage limit.
                // If a resolved publisher changed after sync returned, even the fetched
                // rows can contain the previous body. Reopen only the current disk key.
                val changedPublisher = staleHistory || (!pendingLookup && !result.matchesSource(src))
                val resolved = when {
                    changedPublisher -> bundleRepo.getChangelogHistory(src)
                    historyIdentity == resolvedIdentity -> priorRows
                    available.historyError != null -> bundleRepo.getChangelogHistory(src)
                    else -> emptyList()
                }
                if (!result.matchesSource(src)) {
                    // History resolved a different repository than the shared latest hit.
                    result = src.fetchLatestChangelog(forAvailableUpdate)
                    latest = PatchBundleChangelogEntry.fromAsset(result.asset, result.hasReleaseBody)
                }
                if (resolvedIdentity != src.changelogHistoryIdentity() || !result.matchesSource(src)) {
                    throw GitLabCredentialReadException()
                }
                val rows = if (staleHistory) resolved else mergePatchBundleChangelogs(resolved, history, Int.MAX_VALUE)
                // A new by-tag response is authoritative even if the discarded warm
                // summary was provisional and the history backfill only found a title.
                if (result.hasReleaseBody ||
                    ((changedPublisher || available.historyError != null) && rows.none { it.isSameRelease(latest) })
                ) {
                    recordLatest(resolvedIdentity)
                }
                state = displayLatest(rows, resolvedIdentity).copy(
                    historyError = available.historyError,
                    revision = sourceRevision.value
                )
                return@LaunchedEffect
            }
            available.copy(
                history = mergePatchBundleChangelogs(available.history, history + latest, Int.MAX_VALUE),
                revision = sourceRevision.value
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (t: Exception) {
            BundleChangelogState.Error(t)
        } finally {
            request.completed(src)
        }
    }

    FullscreenDialog(
        onDismissRequest = onDismissRequest,
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                Column {
                    BundleTopBar(
                        title = title,
                        onBackClick = onDismissRequest,
                        backIcon = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.back)
                            )
                        }
                    )
                    sourceSelector()
                    if (success != null && matches.isNotEmpty() && subject != null) {
                        CheckedFilterChip(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            selected = !showLatest,
                            onClick = { showLatest = !showLatest },
                            label = { Text(stringResource(R.string.app_changes_since_version,
                                subject.appNames.firstOrNull() ?: subject.packageName, appliedVersion.orEmpty())) }
                        )
                    }
                }
            }
        ) { paddingValues ->
            when (val current = if (detailsLoading) BundleChangelogState.Loading else state) {
                BundleChangelogState.Loading -> BundleChangelogLoading(paddingValues)
                is BundleChangelogState.Error -> BundleChangelogError(
                    paddingValues = paddingValues,
                    error = current.throwable,
                    onRetry = { refreshKey++ }
                )
                is BundleChangelogState.Cached -> when {
                    filtered == null && subject != null -> BundleChangelogLoading(paddingValues)
                    matches.isEmpty() -> BundleChangelogError(paddingValues, current.error) { refreshKey++ }
                    else -> BundleChangelogHistoryContent(
                        paddingValues, matches, false, current.error, { refreshKey++ }
                    )
                }
                is BundleChangelogState.Success -> if (matches.isNotEmpty() && !showLatest) {
                    BundleChangelogHistoryContent(
                        paddingValues, matches, false, current.historyError, { refreshKey++ }
                    )
                } else {
                    BundleChangelogContent(
                        paddingValues = paddingValues,
                        asset = current.asset,
                        subject = subject.takeIf { matches.isEmpty() },
                        error = current.historyError,
                        onRetry = { refreshKey++ },
                    )
                }
            }
        }
    }
}

@Composable
private fun BundleChangelogLoading(paddingValues: PaddingValues) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(paddingValues),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            CircularProgressIndicator()
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.changelog_loading),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.outline
            )
        }
    }
}

@Composable
private fun BundleChangelogError(
    paddingValues: PaddingValues,
    error: Throwable,
    onRetry: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(paddingValues),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(
                    R.string.bundle_changelog_error,
                    error.simpleMessage().orEmpty()
                ),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Button(onClick = onRetry) {
                Text(stringResource(R.string.bundle_changelog_retry))
            }
        }
    }
}

@Composable
private fun BundleChangelogContent(
    paddingValues: PaddingValues,
    asset: ReVancedAsset,
    subject: AppChangelogSubject?,
    error: Throwable?,
    onRetry: () -> Unit,
) {
    val context = LocalContext.current
    val publishDate = remember(asset.createdAt) {
        asset.createdAt.relativeTime(context)
    }
    val full = remember(asset.description) {
        asset.description
            .replace("\r\n", "\n")
            .sanitizePatchChangelogMarkdown()
    }

    val matching = remember(full, subject) { full.defaultChangelogMarkdown(subject) }
    var showAll by remember(asset, subject) { mutableStateOf(false) }
    val markdown = if (showAll) full else matching

    ColumnWithScrollbar(
        modifier = Modifier
            .fillMaxWidth()
            .padding(paddingValues)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (error != null) {
                Text(
                    stringResource(R.string.bundle_changelog_error, error.simpleMessage().orEmpty()),
                    color = MaterialTheme.colorScheme.error
                )
                Button(onClick = onRetry) {
                    Text(stringResource(R.string.bundle_changelog_retry))
                }
            }
            if (subject != null && matching != full) {
                CheckedFilterChip(
                    selected = !showAll,
                    onClick = { showAll = !showAll },
                    label = { Text(subject.appNames.firstOrNull() ?: subject.packageName) }
                )
            }
            Changelog(
                markdown = if (markdown.isBlank()) {
                    stringResource(R.string.bundle_changelog_empty)
                } else markdown,
                version = asset.version,
                publishDate = publishDate
            )
        }
    }
}

internal fun RemotePatchBundle.changelogRevisionKey() = listOf(
    javaClass, uid, endpoint, createdAt, updatedAt, installedVersionSignature,
    (this as? JsonPatchBundle)?.run { listOf(useLatest, usePrereleases, useSpecificVersion, selectedVersion) }
)

private class ChangelogRequest(private val source: RemotePatchBundle) {
    private var publisher = (source as? ExternalGraphqlPatchBundle)?.changelogOrigin()
    private var loading = true

    fun accepts(current: RemotePatchBundle): Boolean {
        if (loading && source === current) return true
        return publisher == (current as? ExternalGraphqlPatchBundle)?.changelogOrigin()
    }

    fun completed(current: RemotePatchBundle) {
        publisher = (current as? ExternalGraphqlPatchBundle)?.changelogOrigin()
        loading = false
    }
}

private sealed interface BundleChangelogState {
    data object Loading : BundleChangelogState
    data class Success(
        val asset: ReVancedAsset,
        val history: List<PatchBundleChangelogEntry> = emptyList(),
        val historyError: Throwable? = null,
        val identity: String? = null,
        val revision: Long? = null,
    ) : BundleChangelogState
    data class Cached(val identity: String, val error: Throwable, val previous: Success?) : BundleChangelogState
    data class Error(val throwable: Throwable) : BundleChangelogState
}
