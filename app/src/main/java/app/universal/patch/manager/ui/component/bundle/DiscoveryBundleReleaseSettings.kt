package app.universal.patch.manager.ui.component.bundle

import androidx.compose.foundation.clickable
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.universal.patch.manager.R
import app.universal.patch.manager.domain.bundles.*
import app.universal.patch.manager.domain.repository.BundleUpdateNetworkBlock
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.network.api.ExternalBundlesApi
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.dto.ExternalBundleSnapshot
import app.universal.patch.manager.network.utils.getOrThrow
import app.universal.patch.manager.network.utils.getOrNull
import app.universal.patch.manager.ui.component.settings.ExpressiveSettingsSwitch
import app.universal.patch.manager.ui.screen.BundleHistorySheet
import app.universal.patch.manager.ui.screen.MeteredDownloadConfirmationDialog
import app.universal.patch.manager.ui.viewmodel.BundleDiscoveryViewModel
import app.universal.patch.manager.util.toast
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import org.koin.androidx.compose.koinViewModel
import java.net.URLEncoder

private data class DiscoveryReleaseState(
    val endpoint: String,
    val sourceUrl: String,
    val settings: RepositoryBundleSettings,
    val version: String?,
    val metadata: ExternalBundleMetadata?
)

internal suspend fun discoveryPickerSnapshot(
    api: ExternalBundlesApi, endpoint: String, sourceUrl: String, metadata: ExternalBundleMetadata
): ExternalBundleSnapshot {
    val selected = registryReleaseSource(endpoint, metadata.sourceUrl, metadata.ownerName, metadata.repoName)
    require(selected != null && sameDiscoveryRepository(selected.sourceUrl, sourceUrl))
    val path = Url(sourceUrl).encodedPath.trim('/')
    fun accepts(row: ExternalBundleSnapshot) = row.bundleType.isNotBlank() &&
        !row.conflictsWithRepository(path.substringBeforeLast('/'), path.substringAfterLast('/'), sourceUrl)

    val legacy = legacyDiscoveryEndpoint(endpoint)
    val numeric = legacy?.bundleId != null
    if (legacy?.bundleId != null) {
        // Only an unavailable legacy row permits fallback. A conflicting publisher must stop here.
        api.getBundleById(legacy.bundleId, legacy.host, forceRefresh = true, cacheRelease = ::accepts)
            .getOrNull()?.let { original ->
                require(accepts(original))
                return original.copy(sourceUrl = sourceUrl)
            }
        require(numericDiscoverySource(metadata.sourceUrl, metadata.ownerName, metadata.repoName) == sourceUrl)
        require(metadata.version.isNotBlank() && !metadata.version.equals("latest", true))
    }

    fun acceptsRelease(row: ExternalBundleSnapshot) = accepts(row) && (!numeric ||
        (row.sourceUrl.isNotBlank() && row.version == metadata.version &&
            (metadata.isPrerelease == null || row.isPrerelease == metadata.isPrerelease)))

    // A refresh can save a registry ID before the numeric endpoint migrates. Never guess its catalog.
    val registry = ExternalBundlesEndpoints.REGISTRY_HOST
    val byId = if (metadata.bundleId > 0 && (!numeric || metadata.apiHost.equals(registry, true))) {
        api.getBundleById(metadata.bundleId, if (numeric) registry else metadata.apiHost ?: registry,
            cacheRelease = ::acceptsRelease).getOrNull()
    } else null
    val snapshot = requireNotNull(byId ?: api.getBundleForSource(sourceUrl,
        metadata.isPrerelease, metadata.version, cacheRelease = ::acceptsRelease).getOrThrow())
    // The cache filter skips invalid entries but still returns a fresh reply to its caller.
    require(acceptsRelease(snapshot))
    return snapshot.copy(sourceUrl = sourceUrl)
}

@Composable
internal fun DiscoveryBundleReleaseSettings(source: RemotePatchBundle) {
    val repository = koinInject<PatchBundleRepository>()
    val api = koinInject<ExternalBundlesApi>()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Keep the rows in the scroll layout while the replacement endpoint loads.
    var selection by remember(source.uid) { mutableStateOf<DiscoveryReleaseState?>(null) }
    var busy by remember(source.uid) { mutableStateOf(false) }
    // Discard the picker and any pending result if the bundle source changes.
    var history by remember(source.uid, source.endpoint) {
        mutableStateOf<ExternalBundleSnapshot?>(null)
    }

    // History can resolve a different publisher without replacing the numeric endpoint.
    var reload by remember(source.uid, source.endpoint) { mutableIntStateOf(0) }
    LaunchedEffect(source.uid, source.endpoint, reload) {
        selection = withContext(Dispatchers.IO) {
            val metadata = ExternalBundleMetadataStore.read(source.bundleDirectory)
                ?: return@withContext null
            // An icon hint cannot authorize a channel change. Numeric IDs need a resolved source.
            val registry = registryReleaseSource(source.endpoint, metadata.sourceUrl,
                metadata.ownerName, metadata.repoName, metadata.isPrerelease) ?: return@withContext null
            // Room can still hold the legacy path pin after the sidecar was migrated.
            val version = (discoveryManifestEndpoint(source.endpoint)?.version
                ?: runCatching { Url(source.endpoint).parameters["version"] }.getOrNull())
                ?.takeUnless { it.equals("latest", true) || it.isBlank() }
            val stored = RepositoryBundleSettingsStore.read(source.bundleDirectory)
            val settings = if (version != null) stored.copy(useSpecificVersion = true)
                else stored.copy(usePrereleases = registry.prerelease ?: stored.usePrereleases,
                    useLatest = registry.prerelease == null, useSpecificVersion = false)
            DiscoveryReleaseState(source.endpoint, registry.sourceUrl, settings, version, metadata)
        }
    }
    val state = selection ?: return
    val isCurrent = state.endpoint == source.endpoint
    val canEdit = isCurrent && !busy

    var pendingMetered by remember(source.uid, source.endpoint) {
        mutableStateOf<Pair<RepositoryBundleSettings, String?>?>(null)
    }
    fun apply(settings: RepositoryBundleSettings, version: String? = null, confirmed: Boolean = false) {
        if (!isCurrent || busy) return
        busy = true
        scope.launch {
            try {
                when (repository.downloadNetworkBlock(allowMeteredOnce = confirmed)) {
                    BundleUpdateNetworkBlock.OFFLINE -> {
                        context.toast(context.getString(R.string.bundle_update_offline))
                        return@launch
                    }
                    BundleUpdateNetworkBlock.METERED -> {
                        pendingMetered = settings to version
                        return@launch
                    }
                    null -> Unit
                }
                // History can select a pre-release while the saved tracking channel is Release.
                // Exact versions must not be restricted by that saved channel.
                val channel = if (version != null || settings.useLatest) null else settings.usePrereleases
                val latest = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
                    ExternalBundlesEndpoints.REGISTRY_HOST, state.sourceUrl, channel))
                val url = if (version == null) latest else latest.replace("version=latest",
                    "version=" + URLEncoder.encode(version, "UTF-8"))
                val updated = repository.updateRemoteEndpoint(source, url,
                    discoverySettings = settings, allowMeteredOnce = confirmed)
                if (!updated) reload++
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                reload++
                context.toast(failure.message ?: context.getString(R.string.patch_bundle_discovery_error))
            } finally {
                busy = false
            }
        }
    }

    pendingMetered?.let { (settings, version) ->
        MeteredDownloadConfirmationDialog(
            onDismiss = { pendingMetered = null },
            onDownloadAnyways = { apply(settings, version, confirmed = true) },
        )
    }

    fun openHistory() {
        if (!isCurrent || busy) return
        busy = true
        scope.launch {
            try {
                val metadata = state.metadata ?: error(context.getString(R.string.patch_bundle_discovery_error))
                history = discoveryPickerSnapshot(api, state.endpoint, state.sourceUrl, metadata)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                reload++
                context.toast(failure.message ?: context.getString(R.string.patch_bundle_discovery_error))
            } finally {
                busy = false
            }
        }
    }

    val settings = state.settings
    @Composable fun Toggle(title: Int, description: Int, checked: Boolean, enabled: Boolean, change: () -> Unit) {
        val interactive = enabled && canEdit
        BundleListItem(headlineText = stringResource(title), supportingText = stringResource(description),
            trailingContent = {
                ExpressiveSettingsSwitch(checked = checked, enabled = interactive,
                    onCheckedChange = { change() })
            }, modifier = Modifier.alpha(if (enabled) 1f else 0.38f)
                .clickable(enabled = interactive, onClick = change))
    }
    Toggle(R.string.repository_bundle_prereleases, R.string.repository_bundle_prereleases_description,
        settings.usePrereleases && !settings.useLatest && !settings.useSpecificVersion, !settings.useSpecificVersion && !settings.useLatest) {
        apply(settings.copy(usePrereleases = !settings.usePrereleases, useLatest = false))
    }
    Toggle(R.string.repository_bundle_latest, R.string.repository_bundle_latest_description,
        settings.useLatest && !settings.useSpecificVersion, !settings.useSpecificVersion) {
        apply(settings.copy(useLatest = !settings.useLatest))
    }
    Toggle(R.string.bundle_use_specific_version, R.string.bundle_use_specific_version_description,
        settings.useSpecificVersion, true) {
        if (settings.useSpecificVersion) apply(settings.copy(useSpecificVersion = false)) else openHistory()
    }
    BundleListItem(headlineText = stringResource(R.string.bundle_select_version),
        supportingText = state.version ?: stringResource(R.string.field_not_set),
        modifier = Modifier.alpha(if (settings.useSpecificVersion) 1f else 0.38f)
            .clickable(enabled = settings.useSpecificVersion && canEdit) { openHistory() })

    history?.let { bundle ->
        val viewModel: BundleDiscoveryViewModel = koinViewModel()
        BundleHistorySheet(bundle, viewModel, onDismiss = { history = null }, selectionMode = true,
            onViewPatches = { selected ->
                history = null
                apply(settings.copy(useSpecificVersion = true), selected.version)
            })
    }
}
