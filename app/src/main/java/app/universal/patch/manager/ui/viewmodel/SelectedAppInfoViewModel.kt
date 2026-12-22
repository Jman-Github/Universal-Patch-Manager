package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.patcher.patch.suggestedMorpheVersions
import app.universal.patch.manager.util.selectSuggestedPatchVersion

import app.universal.patch.manager.patcher.runtime.PatcherJvm
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageInfo
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Parcelable
import android.util.Log
import androidx.activity.result.ActivityResult
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.SavedStateHandleSaveableApi
import androidx.lifecycle.viewmodel.compose.saveable
import app.universal.patch.manager.R
import app.universal.patch.manager.patcher.patch.mostCommonCompatibleVersions as revancedMostCommonCompatibleVersions
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.room.apps.downloaded.DownloadedApp
import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.installer.RootInstaller
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.installer.copyInstallPayloadTo
import app.universal.patch.manager.domain.installer.installerTokenMatchesPatchMode
import app.universal.patch.manager.domain.installer.shouldApplyProfileInstallerPreference
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.repository.DownloadedAppRepository
import app.universal.patch.manager.domain.repository.DownloaderPluginRepository
import app.universal.patch.manager.domain.repository.InstalledAppRepository
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.PatchOptionsRepository
import app.universal.patch.manager.domain.repository.PatchOptionInputManager
import app.universal.patch.manager.domain.batch.BatchConfiguration
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.repository.PatchProfile
import app.universal.patch.manager.domain.repository.PatchProfileConfiguration
import app.universal.patch.manager.domain.repository.PatchProfileRepository
import app.universal.patch.manager.domain.repository.PatchSelectionRepository
import app.universal.patch.manager.domain.repository.resolvePatchProfileAppVersion
import app.universal.patch.manager.domain.repository.PatchOptionsRepository.ResetEvent as OptionsResetEvent
import app.universal.patch.manager.domain.repository.PatchSelectionRepository.ResetEvent as SelectionResetEvent
import app.universal.patch.manager.domain.repository.launchAvailability
import app.universal.patch.manager.domain.repository.remapLocalBundles
import app.universal.patch.manager.domain.repository.toSignatureMap
import app.universal.patch.manager.domain.repository.applyRestoredOptionsTo
import app.universal.patch.manager.domain.repository.restoreVisibleOptions
import app.universal.patch.manager.domain.repository.toConfiguration
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleInfo.Extensions.selectsPackageRename
import app.universal.patch.manager.patcher.patch.PatchBundleInfo.Extensions.toPatchSelection
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.patcher.patch.PatchInstallerType
import app.universal.patch.manager.patcher.patch.applyAvailability
import app.universal.patch.manager.patcher.patch.forEditedBuilds
import app.universal.patch.manager.patcher.patch.needsMatchingMorpheBuild
import app.universal.patch.manager.patcher.patch.installerTypeFor
import app.universal.patch.manager.patcher.patch.removeGmsCoreSupport
import app.universal.patch.manager.patcher.split.SplitArchiveDisplayResolver
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.network.downloader.ApkDownloadHelperContract
import app.universal.patch.manager.network.downloader.LoadedDownloaderPlugin
import app.universal.patch.manager.network.downloader.ParceledDownloaderData
import app.universal.patch.manager.patcher.patch.PatchBundleInfo.Extensions.requiredOptionsSet
import app.universal.patch.manager.plugin.downloader.DownloadUrl
import app.universal.patch.manager.plugin.downloader.GetScope
import app.universal.patch.manager.plugin.downloader.PluginHostApi
import app.universal.patch.manager.plugin.downloader.Package as DownloaderPackage
import app.universal.patch.manager.plugin.downloader.UserInteractionException
import app.universal.patch.manager.ui.model.DownloadPatchScope
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.ui.model.SupportedVersionInfo
import app.universal.patch.manager.ui.model.navigation.Patcher
import app.universal.patch.manager.ui.model.navigation.SelectedApplicationInfo
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.APK_FILE_EXTENSIONS
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.PatchSelection
import app.universal.patch.manager.util.mergeWith
import app.universal.patch.manager.util.resolveSupportedApkExtension
import app.universal.patch.manager.util.simpleMessage
import app.universal.patch.manager.util.noPatchesForBuild
import app.universal.patch.manager.util.toast
import androidx.documentfile.provider.DocumentFile
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

// Setup and overlapping patcher screens can all own the same approved private APK.
// Submission completion can run off Main, so count owners under one lock.
internal object ApprovedLocalInputs {
    private val owners = mutableMapOf<File, Int>()

    @Synchronized
    fun register(file: File) {
        owners[file] = (owners[file] ?: 0) + 1
    }

    @Synchronized
    fun acquire(app: SelectedApp): File? {
        if (app !is SelectedApp.Local || !app.temporary) return null
        val count = owners[app.file] ?: return null
        owners[app.file] = count + 1
        return app.file
    }

    @Synchronized
    fun release(file: File): Boolean {
        val count = owners[file] ?: return true
        if (count > 1) {
            owners[file] = count - 1
            return true
        }
        owners.remove(file)
        return file.delete() || !file.exists()
    }
}

internal fun selectionRecommendedVersion(
    scopedBundles: List<PatchBundleInfo.Scoped>, selectedPatchNames: PatchSelection, activePackageName: String,
): String? {
    val selectedBundles = scopedBundles.filter { scoped ->
        selectedPatchNames[scoped.uid]?.isNotEmpty() == true
    }
    val bundleType = selectedBundles.firstOrNull()?.bundleType
    val patches = selectedBundles.flatMap { scoped ->
        val selected = selectedPatchNames[scoped.uid].orEmpty()
        scoped.patches.filter { it.name in selected }
    }
    return when (bundleType) {
        PatchBundleType.REVANCED -> {
            val versionCounts = patches
                .asSequence()
                .map { it.toPatcherPatch() }
                .toSet()
                .revancedMostCommonCompatibleVersions(countUnusedPatches = true)[activePackageName]
            selectSuggestedPatchVersion(versionCounts.orEmpty())
        }
        PatchBundleType.MORPHE,
        PatchBundleType.RESEAM,
        PatchBundleType.AMPLE -> suggestedMorpheVersions(patches, activePackageName)[activePackageName]
        else -> null
    }
}

private suspend fun Job?.awaitRepatchSelection() {
    if (this == null) return
    join()
    if (isCancelled) throw CancellationException("Repatch selection load cancelled")
}

internal fun recommendationSelections(
    bundleInfoFlow: Flow<List<PatchBundleInfo.Scoped>>,
    selectionFlow: Flow<Triple<SelectionState, Boolean, Map<Int, Set<String>>>>,
    compatibilityFlow: Flow<Boolean>,
    patchAvailabilityEnabled: Boolean,
    shouldRemoveGmsCore: (Boolean) -> Boolean,
    savedConfiguration: () -> Job?,
) = combine(bundleInfoFlow, selectionFlow, compatibilityFlow) { bundles, selection, allowIncompatible ->
    val (state, useMount, builds) = selection
    state.forCurrentBuild(bundles, builds).patches(
        bundles,
        allowIncompatible,
        installerTypeFor(useMount),
        patchAvailabilityEnabled,
        shouldRemoveGmsCore(useMount)
    )
}.onStart {
    // Subscribe after restoration, not before: a buffered applied selection can retarget Search.
    savedConfiguration().awaitRepatchSelection()
}

@OptIn(SavedStateHandleSaveableApi::class, PluginHostApi::class, ExperimentalCoroutinesApi::class)
class SelectedAppInfoViewModel(
    input: SelectedApplicationInfo.ViewModelParams
) : ViewModel(), KoinComponent {
    private val app: Application = get()
    private val bundleRepository: PatchBundleRepository = get()
    private val selectionRepository: PatchSelectionRepository = get()
    private val optionsRepository: PatchOptionsRepository = get()
    private val patchOptionInputManager: PatchOptionInputManager = get()
    private val pluginsRepository: DownloaderPluginRepository = get()
    private val downloadedAppRepository: DownloadedAppRepository = get()
    private val patchProfileRepository: PatchProfileRepository = get()
    private val installedAppRepository: InstalledAppRepository = get()
    private val rootInstaller: RootInstaller = get()
    private val installerManager: InstallerManager = get()
    private val json: Json = get()
    private val pm: PM = get()
    private val filesystem: Filesystem = get()
    private val savedStateHandle: SavedStateHandle = get()
    val prefs: PreferencesManager = get()
    private val patchAvailabilityEnabled = prefs.patchAvailabilityEnabled.getBlocking()
    private val removeGmsCoreForPrimaryMountEnabled =
        prefs.removeGmsCoreForPrimaryMount.getBlocking()
    private var selectionLoadJob: Job? = null
    private var profileLoadJob: Job? = null
    private var savedConfigurationLoadJob: Job? = null
    private var optionsLoadJob: Job? = null
    // Resolving a legacy alias for the current APK is a preview, not a picker edit.
    private var uneditedOptions: PatchProfilePayload? = null
    private var pendingMorpheOptions: PatchProfilePayload? = null
    private var configurationUpdateJob: Job? = null
    // Recommendation mode scopes the active selection to one bundle, so retain each bundle's custom choices here.
    private val rememberedBundleSelections = mutableMapOf<Int, Set<String>>()
    private var optionResetScopes = emptySet<Pair<Int, String?>>()
    private var editedBuilds by mutableStateOf<Map<Int, Set<String>>>(emptyMap())
    val plugins = pluginsRepository.loadedPluginsFlow
    val apkDownloadHelpers = pluginsRepository.trustedApkDownloadHelpers
    val desiredVersion = input.app.version
    val packageName = input.app.packageName
    private val profileId = input.profileId
    private val sourceEntryKey = input.sourceEntryKey
    private var requiresSourceSelection by savedStateHandle.saveable {
        mutableStateOf(input.requiresSourceSelection)
    }
    private val inputSelectionPayload = input.selectionPayloadJson?.let { encoded ->
        runCatching { json.decodeFromString<PatchProfilePayload>(encoded) }
            .onFailure { error ->
                if (error !is SerializationException) return@onFailure
                Log.e(TAG, "Failed to decode selection payload", error)
            }
            .getOrNull()
    }
    val sourceSelectionRequired get() = requiresSourceSelection
    private val persistConfiguration = input.persistConfiguration
    private val storageInputDir = filesystem.uiTempDir
    private val splitWorkspace = filesystem.tempDir
    private var preparedApkCleanup: (() -> Unit)? = null
    private val temporaryLocalCleanupPaths = linkedSetOf<String>()
    private var downloadedInputPath: String?
        get() = savedStateHandle["downloaded_input_path"]
        set(value) { savedStateHandle["downloaded_input_path"] = value }
    private var inputSubmission: Job? = null
    private val storageSelectionChannel = Channel<Unit>(Channel.CONFLATED)
    val requestStorageSelection = storageSelectionChannel.receiveAsFlow()
    private val _profileLaunchState = MutableStateFlow<ProfileLaunchState?>(null)
    val profileLaunchState = _profileLaunchState.asStateFlow()
    private var autoLaunchProfilePatcher by savedStateHandle.saveable {
        mutableStateOf(profileId != null)
    }
    private var autoPatchProfile = false
    private val allowUniversalFlow = prefs.disableUniversalPatchCheck.flow
    private var allowUniversalPatches = true
    private var _selectedApp by savedStateHandle.saveable {
        mutableStateOf(input.app)
    }
    private val selectedAppState = MutableStateFlow(_selectedApp)
    private val bundleInfoFlowInternal =
        MutableStateFlow<List<PatchBundleInfo.Scoped>>(emptyList())
    val bundleInfoFlow = bundleInfoFlowInternal.asStateFlow()
    internal data class ScopedPatchConfiguration(
        val app: SelectedApp,
        val bundles: List<PatchBundleInfo.Scoped>,
        val allowIncompatible: Boolean
    )

    private val scopedPatchConfiguration = MutableStateFlow<ScopedPatchConfiguration?>(null)
    internal val patchConfigurationReady = combine(selectedAppState, scopedPatchConfiguration) { app, scoped ->
        scoped?.app == app
    }.onStart { savedConfigurationLoadJob.awaitRepatchSelection() }.distinctUntilChanged()
    private val preferredBundleOverrideFlow =
        savedStateHandle.getStateFlow("preferred_bundle_override", null as String?)
    val suggestedVersionsByBundle = combine(
        bundleInfoFlow,
        selectedAppState.map { it.packageName }.distinctUntilChanged()
    ) { bundles, packageName ->
        bundleRepository.suggestedVersionsByBundleFor(bundles).mapValues { (_, versions) -> versions[packageName] }
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())
    private val preferredBundleUidFlow =
        savedStateHandle.getStateFlow("preferred_bundle_uid", null as Int?)
    private val preferredBundleAllVersionsFlow =
        savedStateHandle.getStateFlow("preferred_bundle_all_versions", false)
    val selectedBundleUidFlow = preferredBundleUidFlow
    val selectedBundleVersionOverrideFlow = preferredBundleOverrideFlow
    val preferredBundleTargetsAllVersionsFlow = preferredBundleAllVersionsFlow
    private val selectedPatchNamesByBundleFlow = recommendationSelections(
        bundleInfoFlow,
        snapshotFlow { Triple(selectionState, usingMountInstall, editedBuilds) },
        prefs.disablePatchVersionCompatCheck.flow,
        patchAvailabilityEnabled,
        ::shouldRemoveGmsCore,
        { savedConfigurationLoadJob },
    ).shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)
    val selectionRecommendedVersionFlow = combine(
        bundleInfoFlow,
        selectedPatchNamesByBundleFlow,
        selectedAppState.map { it.packageName }
    ) { scopedBundles, selectedPatchNames, activePackageName ->
        selectionRecommendedVersion(scopedBundles, selectedPatchNames, activePackageName)
    }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    private val recommendedVersionsByBundleFlow = combine(
        bundleInfoFlow,
        selectedPatchNamesByBundleFlow,
        selectedAppState.map { it.packageName }
    ) { scopedBundles, selectedPatchNames, activePackageName ->
        scopedBundles.associate { scoped ->
            val selected = selectedPatchNames[scoped.uid]?.takeIf { it.isNotEmpty() }
            val patches = scoped.appSpecificRecommendationPatches(activePackageName, selected)
            scoped.uid to scoped.recommendedVersionForPatches(activePackageName, patches)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())
    val preferredBundleVersionFlow = combine(
        preferredBundleUidFlow,
        preferredBundleOverrideFlow,
        recommendedVersionsByBundleFlow
    ) { uid, override, versions ->
        if (uid == null) null else override ?: versions[uid]
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val preferredBundleVersion get() = preferredBundleVersionFlow.value
    val effectiveDesiredVersion get() = preferredBundleVersion ?: selectionRecommendedVersionFlow.value ?: desiredVersion
    val bundleRecommendationDetailsFlow = combine(
        bundleInfoFlow,
        selectedPatchNamesByBundleFlow,
        selectedAppState.map { it.packageName },
        bundleRepository.sources
    ) { scopedBundles, selectedPatchNames, activePackageName, sources ->
        val bundlesByUid = scopedBundles.associateBy { it.uid }
        sources.mapNotNull { source ->
            val scoped = bundlesByUid[source.uid] ?: return@mapNotNull null
            val selected = selectedPatchNames[scoped.uid]?.takeIf { it.isNotEmpty() }
            val patches = scoped.appSpecificRecommendationPatches(activePackageName, selected)
            if (patches.isEmpty()) return@mapNotNull null
            val support = scoped.collectBundleSupport(activePackageName, patches)
            val recommended = scoped.recommendedVersionForPatches(activePackageName, patches)
            if (
                recommended == null &&
                support.versions.isEmpty() &&
                !support.supportsAllVersions
            ) return@mapNotNull null

            val recommendedExperimental = recommended != null &&
                recommended in support.experimentalVersions &&
                recommended !in support.stableVersions
            val otherVersions = support.versions
                .filterNot { recommended.equals(it, ignoreCase = true) }
                .sorted()
                .map { version ->
                    SupportedVersionInfo(
                        version = version,
                        experimental = version in support.experimentalVersions &&
                            version !in support.stableVersions,
                        versionCodes = support.versionCodes[version].orEmpty()
                    )
                }

            BundleRecommendationDetail(
                bundleUid = scoped.uid,
                name = source.displayTitle.takeIf { it.isNotBlank() } ?: scoped.name,
                recommendedVersion = recommended,
                recommendedVersionCodes = recommended?.let(support.versionCodes::get).orEmpty(),
                recommendedVersionExperimental = recommendedExperimental,
                otherSupportedVersions = otherVersions,
                supportsAllVersions = support.supportsAllVersions
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val hasRoot = rootInstaller.hasRootAccess()
    // Choosing Standard can leave the value unchanged while the profile preview is pending.
    private var patchModeInitialized by savedStateHandle.saveable {
        mutableStateOf(input.useMount != null)
    }
    var usingMountInstall by savedStateHandle.saveable {
        mutableStateOf(initialPickerMount(
            input.useMount, hasRoot, prefs.chooseInstallerPerInstall.getBlocking(), installerManager.primaryIsMount(),
        ))
    }
        private set

    init {
        if (!hasRoot) usingMountInstall = false
        // Code adapted from Morphe, see third-party/NOTICE for more information.
        // https://github.com/MorpheApp/morphe-manager/pull/1212
        PatcherJvm.get(app).startAhead()
    }

    fun selectPatchMode(useMount: Boolean) {
        patchModeInitialized = true
        usingMountInstall = useMount && hasRoot
    }
    var installedAppData: Pair<SelectedApp.Installed, InstalledApp?>? by mutableStateOf(null)
        private set
    val downloadedApps =
        downloadedAppRepository.getAll().map { apps ->
            apps.filter { it.packageName == packageName }
                .sortedByDescending { it.lastUsed }
        }

    var selectedAppInfo: PackageInfo? by mutableStateOf(null)
        private set
    var selectedAppInfoLabelOverride: String? by mutableStateOf(null)
        private set
    var selectedAppInfoIconOverride: Drawable? by mutableStateOf(null)
        private set

    var selectedApp
        get() = _selectedApp
        set(value) {
            replaceSelection(value, downloaded = isDownloadedCopy(value))
        }

    private fun isDownloadedCopy(app: SelectedApp) =
        app is SelectedApp.Local && app.temporary && app.file.absolutePath == downloadedInputPath

    internal fun isDownloadedSource(app: SelectedApp.Local) = !app.temporary || isDownloadedCopy(app)

    private fun replaceSelection(value: SelectedApp, downloaded: Boolean) {
        val previous = (_selectedApp as? SelectedApp.Local)?.takeIf { it.temporary }
        val local = value as? SelectedApp.Local
        val path = local?.file?.absolutePath
        // Resolving version metadata keeps the same input. A different APK needs a new launch.
        val profileSource = _selectedApp as? SelectedApp.Local
        if (autoLaunchProfilePatcher && profileSource != null && !requiresSourceSelection &&
            (local == null || profileSource.file.absolutePath != path || profileSource.temporary != local.temporary)
        ) markProfileAutoLaunchConsumed()
        downloadedInputPath = path.takeIf { downloaded && local?.temporary == true }
        _selectedApp = value
        if (value !is SelectedApp.Search) requiresSourceSelection = false
        selectedAppState.value = value
        if (previous?.file?.absolutePath != path) {
            trackApprovedInput(value)
            previous?.let { releaseApprovedInput(it.file) }
        }
        invalidateSelectedAppInfo()
    }

    private suspend fun inputForSubmission(target: SelectedApp): SelectedApp {
        if (applyingSource || target != selectedApp) throw CancellationException("APK selection changed")
        if (target is SelectedApp.Local && target.temporary) {
            // A pending picker must not replace the input after navigation to the patcher.
            cancelSourcePick()
            // The manual batch queue copies it asynchronously in the submitting coroutine.
            inputSubmission = currentCoroutineContext()[Job]
        }
        return target
    }

    private fun releaseApprovedInput(file: File) {
        val submission = inputSubmission
        inputSubmission = null
        if (!temporaryLocalCleanupPaths.remove(file.absolutePath)) return
        if (submission != null && !submission.isCompleted) {
            submission.invokeOnCompletion { ApprovedLocalInputs.release(file) }
        } else if (!ApprovedLocalInputs.release(file)) {
            temporaryLocalCleanupPaths += file.absolutePath
        }
    }

    var options: Options by savedStateHandle.saveable {
        mutableStateOf<Options>(emptyMap())
    }
        private set
    private val pendingOptionInputOwnership = patchOptionInputManager.pendingInputOwnership(
        initiallyReferenced = patchOptionInputManager.pendingInputsIn(listOf(options, pendingMorpheOptions, uneditedOptions))
    )

    private fun replaceOptions(value: Options) {
        options = value
        val currentPendingInputs = patchOptionInputManager.pendingInputsIn(listOf(value, pendingMorpheOptions, uneditedOptions))
        pendingOptionInputOwnership.reconcile(currentPendingInputs)
    }

    data class RemovedPatchesNotice(val patchNames: List<String>)

    var removedPatchesNotice by mutableStateOf<RemovedPatchesNotice?>(null)
        private set

    fun dismissRemovedPatchesNotice() {
        removedPatchesNotice = null
    }

    private fun restorePendingOptions(bundles: List<PatchBundleInfo.Scoped>) {
        val stored = uneditedOptions
        val pending = stored ?: pendingMorpheOptions ?: return
        if (stored == null && bundles.none { scoped -> pending.bundles.any { it.bundleUid == scoped.uid &&
                it.options.keys.any(scoped.storedPatchIndex::containsKey) } }) return
        val restored = pending.restoreVisibleOptions(bundles.associateBy { it.uid })
        pendingMorpheOptions = restored.pendingOptions
        replaceOptions(if (stored != null) restored.options else restored.applyRestoredOptionsTo(options))
    }

    private fun loadOptionsFromRepository() {
        if (optionsLoadJob?.isActive == true) return
        optionsLoadJob = viewModelScope.launch {
            bundleRepository.awaitReady()
            while (true) {
                val target = selectedAppState.value
                val (stored, restored) = withContext(Dispatchers.Default) {
                    val bundles = bundleRepository.scopedBundleInfoFlow(target.packageName, target.version, target.versionCode, target)
                        .first().associateBy { it.uid }
                    val rows = optionsRepository.storedOptionPayload(target.packageName)
                    rows to rows.restoreVisibleOptions(bundles)
                }
                // A legacy key decoded for phone cannot be safely relabelled for a newly selected TV APK.
                if (target != selectedAppState.value) continue
                uneditedOptions = stored.takeIf { it.bundles.isNotEmpty() }
                pendingMorpheOptions = restored.pendingOptions
                replaceOptions(restored.options)
                scopedPatchConfiguration.value?.takeIf(::isCurrentPatchConfiguration)?.let { restorePendingOptions(it.bundles) }
                break
            }
        }
    }

    private var selectionState: SelectionState by mutableStateOf(
        when {
            // Defaults are actionable, so only a successfully loaded profile can opt into them.
            profileId != null -> SelectionState.Customized(emptyMap(), fromRecord = true)
            input.patches != null -> SelectionState.Customized(input.patches)
            else -> SelectionState.Default
        }
    )

    // Options are already saveable. Keep the matching picker state only after a profile edit commits.
    @Parcelize
    internal data class ProfilePickerEdits(
        val selection: SelectionState,
        val builds: Map<Int, Set<String>>,
        val resets: Map<Int, List<String?>>,
        val pendingJson: String?
    ) : Parcelable

    private var profilePickerEdits by savedStateHandle.saveable {
        mutableStateOf<ProfilePickerEdits?>(null)
    }

    private val shouldLoadPersistedSelection =
        persistConfiguration &&
            input.profileId == null &&
            input.patches == null &&
            input.selectionPayloadJson == null

    init {
        if (shouldLoadPersistedSelection) {
            selectionLoadJob = viewModelScope.launch {
                if (!prefs.disableSelectionWarning.get()) return@launch
                bundleRepository.reloadInProgress.first { loading -> !loading }
                val (previous, builds) = selectionRepository.getPickerSelection(packageName)
                if (previous.values.sumOf { it.size } == 0) return@launch

                editedBuilds = builds
                selectionState = SelectionState.Customized(previous)
                val scoped = awaitScopedBundles()
                removeDeletedPatchesFromSavedSelection()
                pruneSelectionForAvailability(scoped.bundles, scoped.allowIncompatible)
            }
            loadOptionsFromRepository()
        }
    }

    init {
        val initialPreview = invalidateSelectedAppInfo()
        profileId?.let { loadProfileConfiguration(it, initialPreview) }
        val installedAppLoadJob = viewModelScope.launch(Dispatchers.Main) {
            val packageInfo = async(Dispatchers.IO) { pm.getPackageInfo(packageName) }
            val installedAppDeferred =
                async(Dispatchers.IO) { installedAppRepository.get(packageName) }
            val installedApp = installedAppDeferred.await()

            installedAppData =
                packageInfo.await()?.let {
                    SelectedApp.Installed(
                        packageName,
                        it.versionName!!,
                        pm.getVersionCode(it)
                    ) to installedApp
                }
            if (profileId == null && input.patches != null) {
                // The scope collector prunes legacy history independently of recommendations.
                // Apply saved choices afterwards so its first pass cannot erase explicit empty bundles.
                awaitScopedBundles()
                val payload = inputSelectionPayload
                    // The installed package can have its own saved entry alongside the selected variant.
                    ?: installedApp?.takeIf {
                        it.installType == InstallType.SAVED && (sourceEntryKey == null || it.currentPackageName == sourceEntryKey)
                    }?.selectionPayload
                if (payload != null) {
                    applySavedSelectionPayload(payload, input.patches).join()
                } else {
                    loadOptionsFromRepository()
                }
            }
        }
        savedConfigurationLoadJob = installedAppLoadJob.takeIf { profileId == null && input.patches != null }

        allowUniversalPatches = prefs.disableUniversalPatchCheck.getBlocking()

        viewModelScope.launch {
            // Cached app-list previews can open this screen before execution metadata is ready.
            // Do not prune a remembered selection against the initial empty bundle state.
            bundleRepository.awaitReady()
            selectedAppState
                .flatMapLatest { app ->
                    bundleRepository.scopedBundleInfoFlow(app.packageName, app.version, app.versionCode, app)
                        .map { app to it }
                }
                .combine(allowUniversalFlow.distinctUntilChanged()) { (app, bundles), allowUniversal ->
                    Triple(app, bundles, allowUniversal)
                }
                .combine(prefs.disablePatchVersionCompatCheck.flow) { scoped, allowIncompatible ->
                    scoped to allowIncompatible
                }
                .collect { (scoped, allowIncompatible) ->
                    val (app, bundles, allowUniversal) = scoped
                    allowUniversalPatches = allowUniversal
                    val visibleBundles = if (allowUniversal) {
                        bundles
                    } else {
                        bundles.map(PatchBundleInfo.Scoped::withoutUniversalPatches)
                    }
                    scopedPatchConfiguration.value = null
                    bundleInfoFlowInternal.value = visibleBundles
                    validateBundleRecommendation(visibleBundles)
                    removeDeletedPatchesFromSavedSelection()
                    pruneSelectionForAvailability(visibleBundles, allowIncompatible)
                    scopedPatchConfiguration.value = ScopedPatchConfiguration(app, visibleBundles, allowIncompatible)
                }
        }

        viewModelScope.launch {
            combine(
                preferredBundleVersionFlow,
                selectionRecommendedVersionFlow,
                preferredBundleAllVersionsFlow
            ) { preferred, selectionRecommended, targetsAll ->
                if (targetsAll) null else preferred ?: selectionRecommended ?: desiredVersion
            }.distinctUntilChanged().collect { target ->
                val current = selectedApp
                when (current) {
                    is SelectedApp.Search -> if (current.version != target) {
                        selectedApp = current.copy(version = target, versionCode = null)
                    }

                    is SelectedApp.Download -> if (
                        current.version.isNullOrBlank() ||
                        (target != null && current.version != target)
                    ) {
                        val version = target ?: current.version
                        selectedApp = current.copy(
                            version = version,
                            versionCode = current.versionCode.takeIf { current.version == version }
                        )
                    }

                    else -> Unit
                }
            }
        }

        viewModelScope.launch {
            combine(
                prefs.disablePatchVersionCompatCheck.flow,
                prefs.suggestedVersionSafeguard.flow,
                selectedBundleUidFlow,
                selectedBundleVersionOverrideFlow
            ) { allowIncompatible, requireSuggested, selectedUid, override ->
                val overridesAllowed = allowIncompatible && !requireSuggested
                val hasSelection = selectedUid != null || override != null
                overridesAllowed to hasSelection
            }.collect { (overridesAllowed, hasSelection) ->
                if (!overridesAllowed && hasSelection) {
                    selectBundleRecommendation(null, null)
                }
            }
        }

        if (shouldLoadPersistedSelection) {
            viewModelScope.launch {
                prefs.disableSelectionWarning.flow.distinctUntilChanged().collect { allowCustomSelection ->
                    if (allowCustomSelection) {
                        if (selectionState is SelectionState.Customized) return@collect
                        val (previous, builds) = selectionRepository.getPickerSelection(packageName)
                        if (previous.values.sumOf { it.size } == 0) return@collect
                        editedBuilds = builds
                        selectionState = SelectionState.Customized(previous)
                        pruneSelectionForAvailability(
                            bundleInfoFlowInternal.value,
                            prefs.disablePatchVersionCompatCheck.get()
                        )
                    } else {
                        clearSelectionState()
                    }
                }
            }
        }

        if (persistConfiguration) {
            viewModelScope.launch {
                selectionRepository.resetEvents.collect(::handleSelectionResetEvent)
            }
            viewModelScope.launch {
                optionsRepository.resetEvents.collect(::handleOptionsResetEvent)
            }
        }
    }

    private fun handleSelectionResetEvent(event: SelectionResetEvent) {
        if (!persistConfiguration) return
        when (event) {
            SelectionResetEvent.All -> clearSelectionState()
            is SelectionResetEvent.Package -> if (event.packageName == packageName) {
                clearSelectionState()
            }

            is SelectionResetEvent.Bundle -> clearSelectionForBundle(event.bundleUid)
        }
    }

    private fun clearSelectionState() {
        editedBuilds = emptyMap()
        rememberedBundleSelections.clear()
        if (selectionState is SelectionState.Customized) {
            selectionState = SelectionState.Default
        }
    }

    private fun clearSelectionForBundle(bundleUid: Int) {
        editedBuilds = editedBuilds - bundleUid
        rememberedBundleSelections.remove(bundleUid)
        val current = selectionState
        if (current !is SelectionState.Customized) return
        if (bundleUid !in current.patchSelection && current.recommendationBundleUid != bundleUid) return
        val updated = current.patchSelection
            .filterKeys { it != bundleUid }
        selectionState = if (updated.isEmpty()) SelectionState.Default else SelectionState.Customized(updated)
    }

    private fun handleOptionsResetEvent(event: OptionsResetEvent) {
        if (!persistConfiguration) return
        optionResetScopes = when (event) {
            OptionsResetEvent.All -> emptySet()
            is OptionsResetEvent.Package -> if (event.packageName == packageName) emptySet() else optionResetScopes
            is OptionsResetEvent.Bundle -> optionResetScopes.filterNotTo(mutableSetOf()) { it.first == event.bundleUid }
        }
        fun remaining(payload: PatchProfilePayload?) = when (event) {
            OptionsResetEvent.All -> null
            is OptionsResetEvent.Package -> payload.takeUnless { event.packageName == packageName }
            is OptionsResetEvent.Bundle -> payload?.bundles?.filterNot { it.bundleUid == event.bundleUid }
                ?.takeIf { it.isNotEmpty() }?.let { PatchProfilePayload(it) }
        }
        uneditedOptions = remaining(uneditedOptions)
        pendingMorpheOptions = remaining(pendingMorpheOptions)
        // A reset can drop the last deferred file without changing any visible option.
        when (event) {
            OptionsResetEvent.All -> replaceOptions(emptyMap())
            is OptionsResetEvent.Package -> if (event.packageName == packageName) replaceOptions(emptyMap())
            is OptionsResetEvent.Bundle -> replaceOptions(options.filterKeys { it != event.bundleUid })
        }
    }

    private fun loadProfileConfiguration(id: Int, initialPreview: Job) {
        profileLoadJob = viewModelScope.launch(Dispatchers.Default) {
            // Do not scope or auto-launch a profile on the existence of a reference alone.
            initialPreview.join()
            if (initialPreview.isCancelled) return@launch
            bundleRepository.awaitReady()
            val profile = patchProfileRepository.getProfile(id) ?: run {
                withContext(Dispatchers.Main) {
                    app.toast(app.getString(R.string.patch_profile_launch_error))
                }
                markProfileAutoLaunchConsumed()
                return@launch
            }
            profile.installerToken?.let { storedToken ->
                withContext(Dispatchers.Main) {
                    if (patchModeInitialized) return@withContext
                    selectPatchMode(
                        installerTokenMatchesPatchMode(
                            installerManager.parseToken(storedToken),
                            useMount = true
                        )
                    )
                }
            }

            val sourcesList = bundleRepository.sources.first()
            val bundleInfoSnapshot = bundleRepository.bundleInfoFlow.first()
            val signatureMap = bundleInfoSnapshot.toSignatureMap()
            val remappedPayload = profile.payload.remapLocalBundles(sourcesList, signatureMap)
            val workingProfile = if (remappedPayload === profile.payload) profile else profile.copy(payload = remappedPayload)

            val scopedBundles = bundleRepository
                .scopedBundleInfoFlow(
                    profile.packageName,
                    resolvePatchProfileAppVersion(
                        appVersion = profile.appVersion,
                        apkPath = profile.apkPath,
                        apkVersion = profile.apkVersion,
                        useSelectedApkVersion = profile.useSelectedApkVersion
                    ),
                    selectedApp = selectedAppState.value
                )
                .first()
                .associateBy { it.uid }
            val sources = sourcesList.associateBy { it.uid }
            if (!prefs.disableUniversalPatchCheck.get() &&
                workingProfile.payload.launchAvailability(sources, scopedBundles, bundleInfoSnapshot).containsUniversalPatches
            ) {
                markProfileAutoLaunchConsumed()
                withContext(Dispatchers.Main) {
                    app.toast(
                        app.getString(
                            R.string.universal_patches_profile_blocked_description,
                            app.getString(R.string.universal_patches_safeguard)
                        )
                    )
                }
                return@launch
            }

            // A manual replacement satisfies the chooser, not the profile's automatic patch request.
            autoPatchProfile = profile.autoPatch && autoLaunchProfilePatcher && !requiresSourceSelection &&
                (selectedApp as? SelectedApp.Local)?.temporary == false && !profile.apkPath.isNullOrBlank()
            val configuration = remappedPayload.toConfiguration(scopedBundles, sources, forPicker = true)
            // Refresh profile metadata and warnings, but don't replay the original options over
            // Required Options edits when Android restores the task during APK replacement.
            val edits = profilePickerEdits
            if (edits == null) {
                val initialization = updateConfiguration(
                    configuration.selectionForLaunch,
                    configuration.options,
                    persistState = false,
                    filterOptions = false,
                    deferredOptions = configuration.pendingOptions,
                    storedOptions = configuration.storedOptions
                )
                initialization.join()
                if (initialization.isCancelled) return@launch
            } else withContext(Dispatchers.Main) {
                selectionState = edits.selection
                (edits.selection as? SelectionState.Customized)?.patchSelection?.let(::rememberBundleSelections)
                editedBuilds = edits.builds
                optionResetScopes = edits.resets.flatMapTo(mutableSetOf()) { (uid, builds) ->
                    builds.map { uid to it }
                }
                pendingMorpheOptions = edits.pendingJson?.let { json.decodeFromString<PatchProfilePayload>(it) }
                replaceOptions(options)
                scopedPatchConfiguration.value?.takeIf(::isCurrentPatchConfiguration)?.let { restorePendingOptions(it.bundles) }
            }

            _profileLaunchState.value = ProfileLaunchState(
                profile = workingProfile,
                selection = (selectionState as? SelectionState.Customized)?.patchSelection,
                options = options,
                missingBundles = configuration.missingBundles,
                changedBundles = configuration.changedBundles
            )

            if (configuration.missingBundles.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    app.toast(app.getString(R.string.patch_profile_missing_bundles_toast))
                }
            }
            if (configuration.changedBundles.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    app.toast(app.getString(R.string.patch_profile_changed_patches_toast))
                }
            }
        }
    }

    private fun applySavedSelectionPayload(payload: PatchProfilePayload, applied: PatchSelection): Job {
        return viewModelScope.launch(Dispatchers.Default) {
            bundleRepository.awaitReady()
            val sourcesList = bundleRepository.sources.first()
            val bundleInfoSnapshot = bundleRepository.bundleInfoFlow.first()
            val signatureMap = bundleInfoSnapshot.toSignatureMap()
            val remappedPayload = payload.remapLocalBundles(sourcesList, signatureMap)
            val sources = sourcesList.associateBy { it.uid }
            val config: PatchProfileConfiguration
            while (true) {
                val target = selectedAppState.value
                val scopedBundles = bundleRepository
                    .scopedBundleInfoFlow(packageName, target.version, target.versionCode, target)
                    .first().associateBy { it.uid }
                val restored = remappedPayload.manualRepatchConfiguration(
                    packageName, applied, scopedBundles, sources,
                    prefs.disableUniversalPatchCheck.get(), prefs.disablePatchVersionCompatCheck.get(),
                ) { optionsRepository.storedOptionPayload(packageName) }
                if (target != selectedAppState.value) continue
                config = restored
                break
            }
            val selection = config.selectionForLaunch
            if (config.missingBundles.isNotEmpty() && selection.isNullOrEmpty()) {
                withContext(Dispatchers.Main) { app.toast(app.getString(R.string.no_patches_selected)) }
            }
            updateConfiguration(
                selection,
                config.options,
                persistState = false,
                filterOptions = false,
                deferredOptions = config.pendingOptions,
                storedOptions = config.storedOptions
            ).join()
        }
    }

    private suspend fun removeDeletedPatchesFromSavedSelection() {
        if (!shouldLoadPersistedSelection) return
        val currentState = selectionState as? SelectionState.Customized ?: return
        val availablePatches = bundleRepository.allBundlesInfoFlow.first()
            .mapValues { (_, bundle) ->
                bundle.patches.flatMapTo(mutableSetOf()) { it.formerMorpheIds + listOfNotNull(it.name, it.legacyMorpheName) }
            }
        val removedPatchesByBundle = currentState.patchSelection.mapValues { (bundleUid, selectedPatches) ->
            val available = availablePatches[bundleUid].orEmpty()
            selectedPatches.filterNotTo(mutableSetOf()) { it in available }
        }.filterValues { it.isNotEmpty() }
        val removedPatches = removedPatchesByBundle.values
            .flatten()
            .sorted()
        if (removedPatches.isEmpty()) return

        val cleanedSelection = currentState.patchSelection.mapNotNull { (bundleUid, selectedPatches) ->
            val available = availablePatches[bundleUid].orEmpty()
            selectedPatches.filterTo(mutableSetOf()) { it in available }
                .takeIf { it.isNotEmpty() }
                ?.let { bundleUid to it }
        }.toMap()

        selectionState = currentState.copy(patchSelection = cleanedSelection)
        replaceOptions(
            options.mapNotNull { (bundleUid, patchOptions) ->
                val removedForBundle = removedPatchesByBundle[bundleUid].orEmpty()
                patchOptions.filterKeys { it !in removedForBundle }
                    .takeIf { it.isNotEmpty() }
                    ?.let { bundleUid to it }
            }.toMap()
        )
        val pendingNames = removedPatchesNotice?.patchNames.orEmpty()
        removedPatchesNotice = RemovedPatchesNotice((pendingNames + removedPatches).sorted())
    }

    private fun pruneSelectionForAvailability(
        bundles: List<PatchBundleInfo.Scoped>,
        allowIncompatible: Boolean
    ) {
        if (bundles.isEmpty()) return

        val currentState = selectionState
        if (currentState is SelectionState.Customized) {
            selectionState = currentState.forPickerAvailability(
                bundles, allowIncompatible, installerTypeFor(usingMountInstall), patchAvailabilityEnabled,
                shouldRemoveGmsCore(usingMountInstall), preferredBundleUidFlow.value, preferredBundleOverrideFlow.value,
            )
        }

        restorePendingOptions(bundles)
        val filteredOptions = options.mergePickerEdits(options, bundles)
        if (filteredOptions != options) {
            replaceOptions(filteredOptions)
        }
    }

    val requiredVersion = combine(
        prefs.suggestedVersionSafeguard.flow,
        bundleRepository.suggestedVersions,
        selectionRecommendedVersionFlow,
        preferredBundleVersionFlow
    ) { suggestedVersionSafeguard, suggestedVersions, selectionRecommended, preferred ->
        if (!suggestedVersionSafeguard) return@combine null

        preferred ?: selectionRecommended ?: suggestedVersions[input.app.packageName]
    }

    var nonSuggestedVersionDialogSubject by mutableStateOf<SelectedApp.Local?>(null)
        private set
    var nonSuggestedVersionDialogSuggestedVersion by mutableStateOf<String?>(null)
        private set
    var nonSuggestedVersionDialogSuggestedVersionCodes by mutableStateOf<Set<Long>>(emptySet())
        private set
    var nonSuggestedVersionDialogRequiresUniversalEnabled by mutableStateOf(false)
        private set
    var universalFallbackDialogSubject by mutableStateOf<SelectedApp.Local?>(null)
        private set
    var universalFallbackDialogSuggestedVersion by mutableStateOf<String?>(null)
        private set

    internal var applyingSource by mutableStateOf(false)
        private set

    private fun releaseRejectedStorageInput(local: SelectedApp.Local?) {
        if (local == null || !local.temporary) return
        val path = local.file.absolutePath
        if (path !in temporaryLocalCleanupPaths || path == (selectedApp as? SelectedApp.Local)?.file?.absolutePath ||
            path == universalFallbackDialogSubject?.file?.absolutePath ||
            path == nonSuggestedVersionDialogSubject?.file?.absolutePath
        ) return
        if (local.file.delete() || !local.file.exists()) temporaryLocalCleanupPaths.remove(path)
    }

    fun dismissNonSuggestedVersionDialog() {
        val local = nonSuggestedVersionDialogSubject
        nonSuggestedVersionDialogSubject = null
        nonSuggestedVersionDialogSuggestedVersion = null
        nonSuggestedVersionDialogSuggestedVersionCodes = emptySet()
        nonSuggestedVersionDialogRequiresUniversalEnabled = false
        releaseRejectedStorageInput(local)
    }

    fun dismissUniversalFallbackDialog() {
        val local = universalFallbackDialogSubject
        universalFallbackDialogSubject = null
        universalFallbackDialogSuggestedVersion = null
        releaseRejectedStorageInput(local)
    }

    fun continueWithUniversalFallbackSelection() {
        val local = universalFallbackDialogSubject ?: return
        if (applyingSource) return
        // Detach without deleting: the promotion now owns this pending decision.
        universalFallbackDialogSubject = null
        universalFallbackDialogSuggestedVersion = null
        dismissNonSuggestedVersionDialog()
        launchSourcePick(applying = true) { approveStorageApk(local) }
    }

    var showSourceSelector by mutableStateOf(requiresSourceSelection)
        private set
    private var sourcePick: Job? = null
    var activePluginAction by mutableStateOf<String?>(null)
        private set
    private var launchedActivity by mutableStateOf<CompletableDeferred<ActivityResult>?>(null)
    private val launchActivityChannel = Channel<Intent>()
    val launchActivityFlow = launchActivityChannel.receiveAsFlow()

    private val downloaderEmptyStateFlow = combine(
        pluginsRepository.pluginStates,
        pluginsRepository.sourceStates,
        pluginsRepository.apkDownloadHelpers,
        pluginsRepository.hasLoadedInitialState
    ) { pluginStates, sourceStates, helpers, hasLoadedDownloaderState ->
        hasLoadedDownloaderState to
            (pluginStates.isNotEmpty() || sourceStates.isNotEmpty() || helpers.isNotEmpty())
    }

    val errorFlow = combine(
        plugins,
        apkDownloadHelpers,
        downloaderEmptyStateFlow,
        downloadedApps,
        snapshotFlow { selectedApp }
    ) { pluginsList, helpers, downloaderEmptyState, downloadedApps, app ->
        val (hasLoadedDownloaderState, hasAnyDownloaderPluginState) = downloaderEmptyState
        when {
            app is SelectedApp.Search &&
                downloadedApps.isEmpty() &&
                hasLoadedDownloaderState -> when {
                    pluginsList.isNotEmpty() -> null
                    helpers.isNotEmpty() -> Error.SourceSelectionRequired
                    hasAnyDownloaderPluginState -> Error.NoUsablePlugins
                    else -> Error.NoPluginsInstalled
                }
            else -> null
        }
    }

    fun showSourceSelector() {
        if (!cancelSourcePick()) return
        if (selectedApp is SelectedApp.Local) markProfileAutoLaunchConsumed()
        showSourceSelector = true
    }

    fun requestLocalSelection() {
        if (!cancelSourcePick()) return
        storageSelectionChannel.trySend(Unit)
    }

    internal fun cancelSourcePick(): Boolean {
        if (applyingSource) return false
        val previous = sourcePick
        sourcePick = null
        activePluginAction = null
        previous?.cancel()
        return true
    }

    // All source actions start on Main. Register ownership before an immediate launch can finish.
    private fun launchSourcePick(
        id: String? = null,
        applying: Boolean = false,
        action: suspend CoroutineScope.() -> Unit
    ) {
        if (!cancelSourcePick()) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                action()
            } finally {
                if (sourcePick === coroutineContext[Job]) {
                    sourcePick = null
                    applyingSource = false
                    activePluginAction = null
                }
            }
        }
        sourcePick = job
        applyingSource = applying
        activePluginAction = id
        job.start()
    }

    fun dismissSourceSelector() {
        if (!cancelSourcePick()) return
        showSourceSelector = false
    }

    fun handleStorageResult(uri: Uri?) {
        if (uri == null) {
            if (requiresSourceSelection && selectedApp is SelectedApp.Search) {
                showSourceSelector = true
            }
            return
        }

        launchSourcePick {
            when (val loadResult = loadLocalApk(uri)) {
                is LocalApkLoadResult.Success -> handleSelectedStorageApk(loadResult.app)
                LocalApkLoadResult.InvalidType -> {
                    app.toast(app.getString(R.string.selected_file_not_supported_apk))
                    if (requiresSourceSelection && selectedApp is SelectedApp.Search) {
                        showSourceSelector = true
                    }
                }

                LocalApkLoadResult.Failed -> {
                    app.toast(app.getString(R.string.failed_to_load_apk))
                    if (requiresSourceSelection && selectedApp is SelectedApp.Search) {
                        showSourceSelector = true
                    }
                }
            }
        }
    }

    fun handleStorageFile(file: File?) {
        if (file == null) {
            if (requiresSourceSelection && selectedApp is SelectedApp.Search) {
                showSourceSelector = true
            }
            return
        }

        launchSourcePick {
            when (val loadResult = loadLocalApk(file)) {
                is LocalApkLoadResult.Success -> handleSelectedStorageApk(loadResult.app)
                LocalApkLoadResult.InvalidType -> {
                    app.toast(app.getString(R.string.selected_file_not_supported_apk))
                    if (requiresSourceSelection && selectedApp is SelectedApp.Search) {
                        showSourceSelector = true
                    }
                }

                LocalApkLoadResult.Failed -> {
                    app.toast(app.getString(R.string.failed_to_load_apk))
                    if (requiresSourceSelection && selectedApp is SelectedApp.Search) {
                        showSourceSelector = true
                    }
                }
            }
        }
    }

    internal val architectureCheck = ApkArchitectureCheck(app.cacheDir)

    private suspend fun handleSelectedStorageApk(staged: SelectedApp.Local) {
        try {
            if (profileId != null && staged.packageName != packageName) {
                app.toast(app.getString(R.string.failed_to_load_apk))
                if (requiresSourceSelection && selectedApp is SelectedApp.Search) showSourceSelector = true
                return
            }
            if (!architectureCheck.confirm(staged.file)) {
                if (requiresSourceSelection && selectedApp is SelectedApp.Search) showSourceSelector = true
                return
            }
            assessStorageApk(staged)
        } finally {
            releaseRejectedStorageInput(staged)
        }
    }

    private suspend fun approveStorageApk(staged: SelectedApp.Local) {
        // Never move a restored selection, a durable file, or an input handed to another owner.
        if (!staged.temporary || staged.file.parentFile != splitWorkspace ||
            staged.file.absolutePath !in temporaryLocalCleanupPaths ||
            staged.file.absolutePath == (selectedApp as? SelectedApp.Local)?.file?.absolutePath
        ) return
        var moved: File? = null
        applyingSource = true
        try {
            val approved = staged.file.promoteApprovedInput(storageInputDir, "profile_input-") { moved = it }
            currentCoroutineContext().ensureActive()
            clearBundleVersionOverride()
            selectedApp = staged.copy(file = approved)
            moved = null
            showSourceSelector = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: java.io.IOException) {
            currentCoroutineContext().ensureActive()
            app.toast(app.getString(R.string.failed_to_load_apk))
            if (requiresSourceSelection && selectedApp is SelectedApp.Search) showSourceSelector = true
        } finally {
            applyingSource = false
            moved?.delete()
            releaseRejectedStorageInput(staged)
        }
    }

    private suspend fun assessStorageApk(local: SelectedApp.Local) {
        val assessment = bundleRepository.assessVersionSelection(
            local.packageName,
            local.version,
            local.versionCode,
            local
        )
        currentCoroutineContext().ensureActive()
        // A new assessment supersedes either warning, including another of the same kind.
        dismissUniversalFallbackDialog()
        dismissNonSuggestedVersionDialog()
        if (!assessment.isAllowed) {
            val missingBuildMessage = app.noPatchesForBuild(assessment.missingBuild)
            if (missingBuildMessage != null) {
                app.toast(missingBuildMessage)
            } else if (assessment.canContinueWithUniversalFallback) {
                universalFallbackDialogSubject = local
                universalFallbackDialogSuggestedVersion = assessment.suggestedVersion
            } else {
                nonSuggestedVersionDialogSubject = local
                nonSuggestedVersionDialogSuggestedVersion = assessment.suggestedVersion
                nonSuggestedVersionDialogSuggestedVersionCodes = assessment.suggestedVersionCodes
                nonSuggestedVersionDialogRequiresUniversalEnabled =
                    assessment.requiresUniversalPatchesEnabled
            }

            showSourceSelector = false
            return
        }

        approveStorageApk(local)
    }

    private suspend fun loadLocalApk(uri: Uri): LocalApkLoadResult = loadLocalApk(
        extension = { resolveExtension(uri) },
        open = { app.contentResolver.openInputStream(uri) }
    )

    private suspend fun loadLocalApk(file: File): LocalApkLoadResult = loadLocalApk(
        extension = { file.extension.lowercase(Locale.ROOT).takeIf { it in APK_FILE_EXTENSIONS } ?: "apk" },
        open = { file.inputStream() }
    )

    private suspend fun loadLocalApk(
        extension: () -> String,
        open: () -> InputStream?
    ): LocalApkLoadResult {
        // A failed replacement must not overwrite the current selection or another pending pick.
        var pending: File? = null
        try {
            val result = withContext(Dispatchers.IO) {
                val suffix = extension()
                if (suffix.isBlank()) return@withContext LocalApkLoadResult.InvalidType
                val staged = File.createTempFile("profile_input-", ".$suffix", splitWorkspace)
                pending = staged
                val stream = open() ?: return@withContext LocalApkLoadResult.Failed
                stream.use { input -> staged.outputStream().use { input.copyInstallPayloadTo(it) } }

                val checkCancelled = coroutineContext::ensureActive
                val source = staged.materializeStagedInput(splitWorkspace)
                pending = source
                val input = SplitApkPreparer.prepareLocalInput(
                    source = source,
                    workspace = splitWorkspace,
                    checkCancelled = checkCancelled,
                    moveStagedCopy = true,
                    readPackage = pm::getPatchInputInfo
                ) ?: return@withContext LocalApkLoadResult.Failed
                pending = input.file
                val info = input.standalonePackage ?: SplitArchiveDisplayResolver.resolvePackageInfo(
                    input.file, splitWorkspace, pm, checkCancelled
                ) ?: return@withContext LocalApkLoadResult.Failed
                checkCancelled()
                LocalApkLoadResult.Success(
                    SelectedApp.Local(
                        packageName = info.packageName,
                        version = info.versionName.orEmpty(),
                        file = input.file,
                        temporary = true,
                        versionCode = pm.getVersionCode(info)
                    )
                )
            }
            if (result is LocalApkLoadResult.Success) {
                trackTemporaryLocalCleanup(result.app)
                pending = null
            }
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return LocalApkLoadResult.Failed
        } finally {
            pending?.delete()
        }
    }

    private fun resolveExtension(uri: Uri): String {
        val document = DocumentFile.fromSingleUri(app, uri)
        val mime = app.contentResolver.getType(uri)
        return resolveSupportedApkExtension(document?.name, mime).orEmpty()
    }

    private suspend fun resolveLocalPackageInfo(file: File, preview: Lazy<File>? = null): PackageInfoResolution {
        if (!file.exists()) return PackageInfoResolution(null)
        fun readPackage() = if (preview == null) pm.getPatchInputInfo(file)
            else pm.getPreviewInputInfo(file) { preview.value }
        val hasApkExtension = file.extension.equals("apk", ignoreCase = true)
        if (hasApkExtension) {
            readPackage()?.let { return PackageInfoResolution(it) }
        }
        if (!SplitApkPreparer.isSplitArchive(file)) {
            return PackageInfoResolution(
                if (hasApkExtension) null else readPackage()
            )
        }

        val resolved = runCatching {
            SplitArchiveDisplayResolver.resolve(file, splitWorkspace, app, pm)
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            null
        }
        if (resolved != null) {
            return PackageInfoResolution(
                packageInfo = resolved.packageInfo,
                labelOverride = resolved.label.takeUnless { it.isBlank() },
                iconOverride = resolved.icon
            )
        }

        return PackageInfoResolution(readPackage())
    }

    private data class PackageInfoResolution(
        val packageInfo: PackageInfo?,
        val labelOverride: String? = null,
        val iconOverride: Drawable? = null
    )

    private sealed interface LocalApkLoadResult {
        data class Success(val app: SelectedApp.Local) : LocalApkLoadResult
        data object InvalidType : LocalApkLoadResult
        data object Failed : LocalApkLoadResult
    }

    fun selectDownloadedApp(downloadedApp: DownloadedApp) {
        launchSourcePick {
            var pending: File? = null
            try {
                // The download owner can become a pool reference or disappear during approval.
                // Confirm and retain the same private copy without blocking cleanup on the dialog.
                val staged = withContext(Dispatchers.IO) {
                    CacheCleanupGuard.withCacheInUse {
                        val source = downloadedAppRepository.getApkFileForApp(downloadedApp)
                        val copy = File.createTempFile("download_input-", ".${source.extension}", splitWorkspace)
                        pending = copy
                        source.inputStream().use { input ->
                            copy.outputStream().use { input.copyInstallPayloadTo(it) }
                        }
                        val info = SplitArchiveDisplayResolver.resolvePackageInfo(
                            copy, splitWorkspace, pm, coroutineContext::ensureActive
                        )
                        check(info?.packageName == downloadedApp.packageName && downloadedApp.packageName == packageName) {
                            "Invalid downloaded APK for $packageName"
                        }
                        // Publish the validated build up front so preview cannot change the target during submission.
                        SelectedApp.Local(
                            packageName = info.packageName,
                            version = info.versionName?.takeUnless(String::isNullOrBlank) ?: downloadedApp.version,
                            file = copy,
                            temporary = true,
                            versionCode = pm.getVersionCode(info)
                        )
                    }
                }
                if (!architectureCheck.confirm(staged.file)) return@launchSourcePick
                ensureActive()
                if (sourcePick !== coroutineContext[Job]) return@launchSourcePick
                // Room can commit before it resumes us. Keep this picker until publication finishes.
                applyingSource = true
                val approved = staged.file.promoteApprovedInput(storageInputDir, "download_input-") { pending = it }
                check(downloadedAppRepository.markUsedIfCurrent(downloadedApp, approved)) {
                    "Downloaded APK changed during selection"
                }
                ensureActive()
                replaceSelection(staged.copy(file = approved), downloaded = true)
                pending = null
                showSourceSelector = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                Log.e(TAG, "Failed to select downloaded app", error)
                app.toast(app.getString(R.string.failed_to_load_apk))
            } finally {
                pending?.delete()
            }
        }
    }

    private fun validateBundleRecommendation(bundles: List<PatchBundleInfo.Scoped>) {
        val uid = preferredBundleUidFlow.value ?: return
        val bundle = bundles.firstOrNull { it.uid == uid }
        val patches = bundle?.appSpecificRecommendationPatches(packageName).orEmpty()
        if (bundle == null || patches.isEmpty()) {
            selectBundleRecommendation(null, null)
            return
        }

        val override = preferredBundleOverrideFlow.value
        val targetsAllVersions = preferredBundleAllVersionsFlow.value
        if ((override != null || targetsAllVersions) &&
            !bundle.collectBundleSupport(packageName, patches).allowsRecommendation(override, targetsAllVersions)
        ) {
            savedStateHandle["preferred_bundle_override"] = null
            savedStateHandle["preferred_bundle_all_versions"] = false
        }
    }

    private fun clearBundleVersionOverride() {
        savedStateHandle["preferred_bundle_uid"] = null
        savedStateHandle["preferred_bundle_override"] = null
        savedStateHandle["preferred_bundle_all_versions"] = false
    }

    fun selectBundleRecommendation(
        bundleUid: Int?,
        versionOverride: String?,
        targetsAllVersions: Boolean = false
    ) {
        if (bundleUid != null) {
            val bundle = bundleInfoFlow.value.firstOrNull { it.uid == bundleUid } ?: return
            val patches = bundle.appSpecificRecommendationPatches(packageName)
            if (patches.isEmpty()) return
            if ((versionOverride != null || targetsAllVersions) &&
                !bundle.collectBundleSupport(packageName, patches).allowsRecommendation(versionOverride, targetsAllVersions)
            ) return
        }

        if (bundleUid == null) {
            clearBundleVersionOverride()
            selectionState = selectionState.afterRecommendationCleared()
        } else {
            savedStateHandle["preferred_bundle_uid"] = bundleUid
            savedStateHandle["preferred_bundle_override"] = versionOverride
            savedStateHandle["preferred_bundle_all_versions"] = targetsAllVersions
        }

        // Keep the selected app version in sync when no APK has been chosen yet (Search/download flows).
        val bundleRecommended = bundleUid?.let { recommendedVersionsByBundleFlow.value[it] }
        val targetVersion = if (targetsAllVersions) {
            null
        } else {
            versionOverride?.takeUnless { it.isBlank() }
                ?: bundleRecommended
                ?: selectionRecommendedVersionFlow.value
                ?: desiredVersion
        }
        when (val current = selectedApp) {
            is SelectedApp.Search -> {
                if (current.version != targetVersion) {
                    selectedApp = current.copy(version = targetVersion, versionCode = null)
                }
            }

            is SelectedApp.Download -> {
                if (current.version.isNullOrBlank() || (targetVersion != null && current.version != targetVersion)) {
                    val version = targetVersion ?: current.version
                    selectedApp = current.copy(
                        version = version,
                        versionCode = current.versionCode.takeIf { current.version == version }
                    )
                }
            }

            else -> Unit
        }

        if (bundleUid != null) {
            applyBundleRecommendationSelection(bundleUid)
        }
    }

    private fun applyBundleRecommendationSelection(bundleUid: Int) = viewModelScope.launch {
        selectionLoadJob?.join()
        (selectionState as? SelectionState.Customized)
            ?.patchSelection
            ?.let(::rememberBundleSelections)

        val bundles = bundleInfoFlow.first()
        val bundle = bundles.firstOrNull { it.uid == bundleUid } ?: return@launch
        val allowIncompatible = prefs.disablePatchVersionCompatCheck.get()
        if (preferredBundleUidFlow.value != bundleUid) return@launch
        selectionState = bundle.recommendationSelection(
            rememberedBundleSelections[bundleUid].orEmpty(), allowIncompatible,
        )
    }

    private fun rememberBundleSelections(selection: PatchSelection) {
        selection.forEach { (bundleUid, patches) ->
            if (patches.isEmpty()) {
                rememberedBundleSelections.remove(bundleUid)
            } else {
                rememberedBundleSelections[bundleUid] = patches.toSet()
            }
        }
    }

    private suspend fun awaitDownloaderActivityResult(intent: Intent): ActivityResult =
        withContext(Dispatchers.Main) {
            if (launchedActivity != null) error("Previous activity has not finished")
            try {
                val result = with(CompletableDeferred<ActivityResult>()) {
                    launchedActivity = this
                    launchActivityChannel.send(intent)
                    await()
                }
                when (result.resultCode) {
                    Activity.RESULT_OK -> result
                    Activity.RESULT_CANCELED -> throw UserInteractionException.Activity.Cancelled()
                    else -> throw UserInteractionException.Activity.NotCompleted(result.resultCode, result.data)
                }
            } finally {
                launchedActivity = null
            }
        }

    private suspend fun handleApkDownloadHelperInstalledResult(resultIntent: Intent) {
        val resultPackageName = ApkDownloadHelperContract.resultPackageName(resultIntent)
            ?: error("APK download helper did not report the installed package name")
        check(resultPackageName == packageName) {
            "APK download helper returned installed package $resultPackageName; expected $packageName"
        }

        val packageInfo = withContext(Dispatchers.IO) { pm.getPackageInfo(packageName) }
            ?: error("APK download helper requested an installed app that is no longer installed")
        val installedVersion = packageInfo.versionName
            ?.takeUnless { it.isBlank() }
            ?: error("Installed app does not report a version")
        val resultVersion = ApkDownloadHelperContract.resultVersionName(resultIntent)
            ?.takeUnless { it.isBlank() }
        check(resultVersion == null || resultVersion == installedVersion) {
            "APK download helper reported installed version $resultVersion; actual version is $installedVersion"
        }

        val installedRecord = withContext(Dispatchers.IO) {
            installedAppRepository.get(packageName)
        }
        when {
            installedRecord?.installType == InstallType.MOUNT && !hasRoot ->
                error(app.getString(R.string.app_source_dialog_option_installed_no_root))
            installedRecord?.installType == InstallType.DEFAULT ||
                installedRecord?.installType == InstallType.PLAY_STORE ||
                installedRecord?.installType == InstallType.ROOT_PLAY_STORE ||
                installedRecord?.installType == InstallType.CUSTOM ||
                installedRecord?.installType == InstallType.SHIZUKU ||
                installedRecord?.installType == InstallType.SHIZUKU_PLAY_STORE ->
                error(app.getString(R.string.already_patched))
        }

        val required = requiredVersion.first()
        if (required != null && installedVersion != required) {
            error(
                app.getString(
                    R.string.app_source_dialog_option_installed_version_not_suggested,
                    installedVersion
                )
            )
        }

        currentCoroutineContext().ensureActive()
        selectedApp = SelectedApp.Installed(
            packageName = packageName,
            version = installedVersion,
            versionCode = pm.getVersionCode(packageInfo)
        )
    }

    // Code adapted from Morphe, see third-party/NOTICE for more information
    // https://github.com/MorpheApp/morphe-manager/pull/797
    fun searchUsingApkDownloadHelper(helper: ApkDownloadHelperContract.Helper) {
        launchSourcePick(helper.id) {
            try {
                val targetsAllVersions = preferredBundleAllVersionsFlow.value
                val selectionRecommended = selectionRecommendedVersionFlow.value
                val override = preferredBundleOverrideFlow.value?.takeUnless { it.isBlank() }
                val targetVersion = if (targetsAllVersions) {
                    null
                } else {
                    override ?: preferredBundleVersion ?: selectionRecommended ?: desiredVersion
                }
                val compatiblePackages = bundleInfoFlow.value
                    .asSequence()
                    .flatMap { it.patches.asSequence() }
                    .flatMap { it.compatiblePackages.orEmpty().asSequence() }
                    .filter { it.packageName == packageName }
                    .toList()
                val compatibleVersionNames = compatiblePackages
                    .flatMap { it.versions.orEmpty() }
                    .distinct()
                val versionCodes = targetVersion
                    ?.let { version ->
                        compatiblePackages.flatMap { it.versionCodes?.get(version).orEmpty() }
                    }
                    ?.distinct()
                    ?.toLongArray()
                    ?: longArrayOf()
                val appName = selectedAppInfoLabelOverride
                    ?: selectedAppInfo?.applicationInfo?.loadLabel(app.packageManager)?.toString()
                    ?: packageName
                val searchEngineHost = prefs.searchEngineHost.get()
                    .trim()
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .substringBefore('/')
                    .substringBefore('?')
                    .substringBefore('#')
                    .trim()
                    .trimEnd('/')
                    .ifBlank { "google.com" }
                val fallbackWebUrl = "https://$searchEngineHost/search?q=" +
                    Uri.encode(listOfNotNull(packageName, targetVersion, "APK").joinToString(" "))
                val intent = ApkDownloadHelperContract.createRequestIntent(
                    helper = helper,
                    callerPackage = app.packageName,
                    packageName = packageName,
                    appName = appName,
                    versionName = targetVersion,
                    versionCodes = versionCodes,
                    compatibleVersionNames = compatibleVersionNames,
                    supportedAbis = Build.SUPPORTED_ABIS,
                    fileType = null,
                    allowSplitArchive = true,
                    stockInstallRequired = false,
                    fallbackWebUrl = fallbackWebUrl
                )
                val result = awaitDownloaderActivityResult(intent)
                val resultIntent = result.data
                if (ApkDownloadHelperContract.usesInstalledApp(resultIntent)) {
                    handleApkDownloadHelperInstalledResult(
                        resultIntent
                            ?: error("APK download helper returned an empty installed-app result")
                    )
                    showSourceSelector = false
                    return@launchSourcePick
                }

                val uri = ApkDownloadHelperContract.resultUri(resultIntent)
                    ?: error("APK download helper did not return a content URI")
                check(ApkDownloadHelperContract.grantsReadAccess(resultIntent)) {
                    "APK download helper did not grant read access to the returned file"
                }
                when (val loadResult = loadLocalApk(uri)) {
                    is LocalApkLoadResult.Success -> {
                        if (loadResult.app.packageName != packageName) {
                            loadResult.app.file.delete()
                            error(
                                "APK download helper returned ${loadResult.app.packageName}; " +
                                    "expected $packageName"
                            )
                        }
                        handleSelectedStorageApk(loadResult.app)
                    }
                    LocalApkLoadResult.InvalidType -> error(app.getString(R.string.selected_file_not_supported_apk))
                    LocalApkLoadResult.Failed -> error(app.getString(R.string.failed_to_load_apk))
                }
            } catch (_: UserInteractionException.Activity.Cancelled) {
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.toast(app.getString(R.string.downloader_error, e.simpleMessage()))
                Log.e(TAG, "APK download helper failed", e)
            }
        }
    }

    fun searchUsingPlugin(plugin: LoadedDownloaderPlugin) {
        launchSourcePick(plugin.id) {
            try {
                val scope = object : GetScope {
                    override val hostPackageName = app.packageName
                    override val pluginPackageName = plugin.packageName
                    override suspend fun requestStartActivity(intent: Intent) =
                        withContext(Dispatchers.Main) {
                            if (launchedActivity != null) error("Previous activity has not finished")
                            try {
                                val result = with(CompletableDeferred<ActivityResult>()) {
                                    launchedActivity = this
                                    launchActivityChannel.send(intent)
                                    await()
                                }
                                when (result.resultCode) {
                                    Activity.RESULT_OK -> result.data
                                    Activity.RESULT_CANCELED -> throw UserInteractionException.Activity.Cancelled()
                                    else -> throw UserInteractionException.Activity.NotCompleted(
                                        result.resultCode,
                                        result.data
                                    )
                                }
                            } finally {
                                launchedActivity = null
                            }
                        }
                }

                val targetsAllVersions = preferredBundleAllVersionsFlow.value
                val selectionRecommended = selectionRecommendedVersionFlow.value
                val override = preferredBundleOverrideFlow.value?.takeUnless { it.isBlank() }
                val targetVersion =
                    if (targetsAllVersions) null
                    else override ?: preferredBundleVersion ?: selectionRecommended ?: desiredVersion
                val result = withContext(Dispatchers.IO) {
                    plugin.get(scope, packageName, targetVersion)
                }
                if (result == null) {
                    app.toast(app.getString(R.string.downloader_app_not_found))
                    return@launchSourcePick
                }

                val (data, reportedVersion) = result

                val derivedVersion = resolveVersionFromDownloaderData(plugin, data, targetVersion)
                val resolvedVersion = when {
                    targetVersion != null && !looksLikeVersionCode(targetVersion) -> targetVersion
                    derivedVersion != null && !looksLikeVersionCode(derivedVersion) -> derivedVersion
                    else -> override ?: preferredBundleVersion ?: selectionRecommended ?: desiredVersion
                }
                if (targetVersion != null && resolvedVersion != targetVersion) {
                    Log.d(TAG, "Downloader provided $targetVersion, resolved version=$resolvedVersion")
                }
                ensureActive()
                selectedApp = SelectedApp.Download(
                    packageName,
                    resolvedVersion,
                    ParceledDownloaderData(plugin, data)
                )
            } catch (e: UserInteractionException.Activity) {
                app.toast(e.message!!)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.toast(app.getString(R.string.downloader_error, e.simpleMessage()))
                Log.e(TAG, "Downloader.get threw an exception", e)
            } finally {
                if (sourcePick === coroutineContext[Job]) showSourceSelector = false
            }
        }
    }

    fun handlePluginActivityResult(result: ActivityResult) {
        launchedActivity?.complete(result)
    }

    fun handlePluginActivityLaunchFailure(error: Throwable) {
        launchedActivity?.completeExceptionally(error)
    }

    private fun invalidateSelectedAppInfo() = viewModelScope.launch {
        val appToResolve = selectedApp
        // Each in-flight preview owns its directory, even for two readers of the same path.
        val preview = lazy { java.nio.file.Files.createTempDirectory(splitWorkspace.toPath(), "preview-").toFile() }
        val resolution: PackageInfoResolution
        var published = false
        try {
            resolution = when (val app = appToResolve) {
                is SelectedApp.Local -> withContext(Dispatchers.IO) {
                    resolveLocalPackageInfo(app.file, if (app.temporary) preview else null)
                }
                is SelectedApp.Installed -> withContext(Dispatchers.IO) {
                    PackageInfoResolution(pm.getPackageInfo(app.packageName))
                }
                is SelectedApp.Download, is SelectedApp.Search -> withContext(Dispatchers.IO) {
                    val version = app.version
                    val downloaded = when {
                        version != null -> downloadedAppRepository.get(app.packageName, version)
                            ?: downloadedAppRepository.getLatest(app.packageName)
                        else -> downloadedAppRepository.getLatest(app.packageName)
                    }
                    downloaded?.let {
                        try {
                            resolveLocalPackageInfo(downloadedAppRepository.getApkFileForApp(it))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            Log.w(TAG, "Cannot preview downloaded APK for ${app.packageName}", e)
                            null
                        }
                    } ?: PackageInfoResolution(pm.getPackageInfo(app.packageName))
                }
                else -> PackageInfoResolution(null)
            }

            if (selectedApp != appToResolve) {
                return@launch
            }
            val unresolvedLocal = selectedApp as? SelectedApp.Local
            if (profileId != null && unresolvedLocal != null &&
                (unresolvedLocal.packageName != packageName || resolution.packageInfo?.packageName != packageName)
            ) {
                requestProfileReplacement(unresolvedLocal)
                return@launch
            }
            if (
                unresolvedLocal?.resolved == false &&
                resolution.packageInfo?.packageName != unresolvedLocal.packageName
            ) {
                Log.w(
                    TAG,
                    "Remembered repatch source does not match ${unresolvedLocal.packageName}: " +
                        (resolution.packageInfo?.packageName ?: "unreadable")
                )
                val suggestedVersion = runCatching {
                    bundleRepository.awaitReady()
                    bundleRepository.suggestedVersions.first()[unresolvedLocal.packageName]
                }.getOrNull()
                if (selectedApp != appToResolve) return@launch
                app.toast(app.getString(R.string.repatch_source_missing_description))
                selectedApp = SelectedApp.Search(unresolvedLocal.packageName, suggestedVersion)
                return@launch
            }

            val previousCleanup = preparedApkCleanup
            selectedAppInfo = resolution.packageInfo
            selectedAppInfoLabelOverride = resolution.labelOverride
            selectedAppInfoIconOverride = resolution.iconOverride
            // Keep the displayed base readable until its replacement has actually been published.
            preparedApkCleanup = if (preview.isInitialized() && resolution.packageInfo != null) {
                published = true
                { preview.value.deleteRecursively() }
            } else null
            previousCleanup?.invoke()
        } finally {
            // Also covers cancellation while withContext is returning from IO.
            if (!published && preview.isInitialized()) preview.value.deleteRecursively()
        }

        val current = selectedApp
        val resolvedVersion = resolution.packageInfo?.versionName?.takeUnless(String::isNullOrBlank)
        val resolvedVersionCode = resolution.packageInfo?.let(pm::getVersionCode)
        if (resolution.packageInfo != null) {
            when (current) {
                is SelectedApp.Local -> if (
                    !current.resolved ||
                    current.versionCode != resolvedVersionCode ||
                    (
                        current.packageName == current.file.nameWithoutExtension &&
                            resolution.packageInfo.packageName != current.packageName
                    )
                ) {
                    selectedApp = current.copy(
                        packageName = resolution.packageInfo.packageName,
                        version = resolvedVersion ?: current.version,
                        resolved = true,
                        versionCode = resolvedVersionCode
                    )
                }

                is SelectedApp.Download -> {
                    val adoptResolvedVersion =
                        current.version.isNullOrBlank() || current.packageName == current.version
                    val resolvedVersionMatches =
                        resolvedVersion != null && resolvedVersion == current.version
                    val version = if (adoptResolvedVersion) {
                        resolvedVersion ?: resolution.packageInfo.versionName
                    } else {
                        current.version
                    }
                    if (
                        (adoptResolvedVersion || resolvedVersionMatches) &&
                        (
                            current.packageName != resolution.packageInfo.packageName ||
                            current.version != version ||
                            current.versionCode != resolvedVersionCode
                        )
                    ) {
                        selectedApp = current.copy(
                            packageName = resolution.packageInfo.packageName,
                            version = version,
                            versionCode = resolvedVersionCode
                        )
                    }
                }

                is SelectedApp.Search -> {
                    val adoptResolvedVersion = current.version.isNullOrBlank()
                    val resolvedVersionMatches =
                        resolvedVersion != null && resolvedVersion == current.version
                    val version = if (adoptResolvedVersion) {
                        resolvedVersion ?: resolution.packageInfo.versionName
                    } else {
                        current.version
                    }
                    if (
                        (adoptResolvedVersion || resolvedVersionMatches) &&
                        (
                            current.packageName != resolution.packageInfo.packageName ||
                            current.version != version ||
                            current.versionCode != resolvedVersionCode
                        )
                    ) {
                        selectedApp = current.copy(
                            packageName = resolution.packageInfo.packageName,
                            version = version,
                            versionCode = resolvedVersionCode
                        )
                    }
                }

                is SelectedApp.Installed -> if (current.versionCode != resolvedVersionCode) {
                    selectedApp = current.copy(
                        version = resolvedVersion ?: current.version,
                        versionCode = resolvedVersionCode
                    )
                }

                else -> Unit
            }
        }
    }

    fun getOptionsFiltered(bundles: List<PatchBundleInfo.Scoped>) =
        options.visiblePickerOptions(bundles, optionResetScopes)
    internal fun hasSetRequiredOptions(scoped: ScopedPatchConfiguration, patchSelection: PatchSelection) =
        scoped.bundles.requiredOptionsSet(
            allowIncompatible = scoped.allowIncompatible,
            isSelected = { bundle, patch -> patch.name in patchSelection[bundle.uid].orEmpty() },
            optionsForPatch = { bundle, patch -> options[bundle.uid]?.get(patch.name) },
        )

    init {
        trackApprovedInput(_selectedApp)
    }

    // Staged warning candidates need cleanup, but only an approved selection can reach a worker.
    private fun trackApprovedInput(app: SelectedApp) {
        if (app !is SelectedApp.Local || !app.temporary) return
        trackTemporaryLocalCleanup(app)
        ApprovedLocalInputs.register(app.file)
    }

    private fun trackTemporaryLocalCleanup(app: SelectedApp) {
        if (app is SelectedApp.Local && app.temporary) temporaryLocalCleanupPaths += app.file.absolutePath
    }

    override fun onCleared() {
        super.onCleared()
        pendingOptionInputOwnership.releaseAll()
        preparedApkCleanup?.invoke()
        preparedApkCleanup = null
        (_selectedApp as? SelectedApp.Local)?.takeIf { it.temporary }?.let { releaseApprovedInput(it.file) }
        temporaryLocalCleanupPaths
            .asSequence()
            .map(::File)
            .forEach { file ->
                runCatching {
                    if (file.exists()) file.delete()
                }
            }
        temporaryLocalCleanupPaths.clear()
    }

    internal suspend fun awaitPatchConfiguration(): ScopedPatchConfiguration {
        awaitProfileInitialization()
        savedConfigurationLoadJob.awaitRepatchSelection()
        configurationUpdateJob?.join()
        selectionLoadJob?.join()
        optionsLoadJob?.join()
        return awaitScopedBundles()
    }

    private suspend fun awaitProfileInitialization() {
        if (profileId == null) return
        val load = profileLoadJob ?: throw CancellationException("Profile not initialized")
        load.join()
        // Missing and blocked profiles return normally, without publishing a configuration.
        if (load.isCancelled || _profileLaunchState.value == null) {
            throw CancellationException("Profile unavailable")
        }
    }

    internal fun isCurrentPatchConfiguration(scoped: ScopedPatchConfiguration) =
        scopedPatchConfiguration.value === scoped && selectedAppState.value == scoped.app

    private suspend fun awaitScopedBundles(): ScopedPatchConfiguration =
        combine(selectedAppState, scopedPatchConfiguration) { app, scoped ->
            scoped?.takeIf { it.app == app }
        }.filterNotNull().first(::isCurrentPatchConfiguration)

    internal class ProfileSourceRequired(message: String) : CancellationException(message)

    private fun requestProfileReplacement(source: SelectedApp.Local) {
        requiresSourceSelection = true
        selectedApp = SelectedApp.Search(packageName, source.version)
        showSourceSelector = true
        app.toast(app.getString(R.string.failed_to_load_apk))
    }

    suspend fun getPatcherParams(): Patcher.ViewModelParams {
        if (applyingSource) throw CancellationException("Applying APK selection")
        val profile = profileId?.let { patchProfileRepository.getProfile(it) }
        val chooseInstallerPerInstall = prefs.chooseInstallerPerInstall.get()
        val globalSignatureWorkflow = prefs.injectSignatureMetadataAfterPatching.get()
        val (target, bundles, allowIncompatible) = awaitPatchConfiguration()
        if (profileId != null && target is SelectedApp.Search && requiresSourceSelection) {
            showSourceSelector = true
            markProfileAutoLaunchConsumed()
            throw ProfileSourceRequired("Profile needs an APK")
        }
        if (profileId != null && target is SelectedApp.Local) {
            // The backing APK may have disappeared since preview or while reviewing options.
            val actualPackage = withContext(Dispatchers.IO) {
                if (!target.temporary) return@withContext pm.getPatchInputInfo(target.file)?.packageName
                // Only the name escapes this read. Don't retain a base for each temporary path.
                val cache = lazy { java.nio.file.Files.createTempDirectory(splitWorkspace.toPath(), "submit-").toFile() }
                try {
                    pm.getPreviewInputInfo(target.file) { cache.value }?.packageName
                } finally {
                    if (cache.isInitialized()) cache.value.deleteRecursively()
                }
            }
            if (applyingSource || target != selectedApp) throw CancellationException("APK selection changed")
            if (target.packageName != packageName || actualPackage != packageName) {
                requestProfileReplacement(target)
                markProfileAutoLaunchConsumed()
                throw ProfileSourceRequired("Invalid profile APK")
            }
        }
        val profileInstallerToken = profile?.installerToken?.takeIf { storedToken ->
            shouldApplyProfileInstallerPreference(
                chooseInstallerPerInstall = chooseInstallerPerInstall,
                autoInstall = profile.autoInstall,
                installerMatchesPatchMode = installerTokenMatchesPatchMode(
                    installerManager.parseToken(storedToken),
                    usingMountInstall
                )
            )
        }
        val rememberedWorkflow = inputSelectionPayload?.signatureWorkflow?.takeIf { it.remembered }
        val injectSignature = rememberedWorkflow?.enabled
            ?: profile?.payload?.signatureWorkflow?.enabled
            ?: globalSignatureWorkflow
        val selection = getPatches(bundles, allowIncompatible)
        val downloading = target is SelectedApp.Download || target is SelectedApp.Search
        val downloadScope = if (downloading) selectionState.downloadPatchScope(
            editedBuilds, allowUniversalPatches, preferredBundleUidFlow.value
        ) else null
        val pending = pendingMorpheOptions?.takeIf { downloading }?.bundles?.filter { row ->
            selection[row.bundleUid].orEmpty().isNotEmpty() ||
                (downloadScope?.editedBuilds?.isNotEmpty() == true && bundles.any { it.uid == row.bundleUid })
        }
        return Patcher.ViewModelParams(
            selectedApp = inputForSubmission(target),
            selectedPatches = selection,
            downloadScope = downloadScope,
            pendingMorpheOptionJson = pending?.takeIf { it.isNotEmpty() }
                ?.let { json.encodeToString(PatchProfilePayload(it)) },
            deferredRenameSelection = persistConfiguration &&
                selectionState.forCurrentBuild(bundles, editedBuilds) is SelectionState.Customized &&
                bundles.selectsPackageRename(selection),
            options = getOptionsFiltered(bundles),
            profileId = profile?.uid,
            profileInstallerToken = profileInstallerToken,
            autoInstall = profile?.autoInstall == true && profileInstallerToken != null,
            injectSignatureMetadata = injectSignature,
            rememberSignatureWorkflow = rememberedWorkflow != null ||
                (globalSignatureWorkflow && injectSignature),
            sourceEntryKey = sourceEntryKey,
            useMount = usingMountInstall,
        )
    }

    fun needsMatchingBuild(bundles: List<PatchBundleInfo.Scoped>): Boolean =
        (selectionState as? SelectionState.Customized)?.patchSelection?.needsMatchingMorpheBuild(bundles, editedBuilds) == true

    fun getPatches(bundles: List<PatchBundleInfo.Scoped>, allowIncompatible: Boolean): PatchSelection {
        val state = selectionState.forCurrentBuild(bundles, editedBuilds)
        if (needsMatchingBuild(bundles)) return emptyMap()
        return state.patches(
            bundles,
            allowIncompatible,
            installerTypeFor(usingMountInstall),
            patchAvailabilityEnabled,
            shouldRemoveGmsCore(usingMountInstall)
        )
    }

    fun getCustomPatches(
        bundles: List<PatchBundleInfo.Scoped>,
        allowIncompatible: Boolean
    ): PatchSelection? =
        (selectionState.forCurrentBuild(bundles, editedBuilds) as? SelectionState.Customized)?.patches(
            bundles,
            allowIncompatible,
            installerTypeFor(usingMountInstall),
            patchAvailabilityEnabled,
            shouldRemoveGmsCore(usingMountInstall)
        )

    private fun shouldRemoveGmsCore(useMount: Boolean): Boolean =
        useMount && removeGmsCoreForPrimaryMountEnabled &&
            installerManager.primaryIsMount()


    fun updateConfiguration(
        selection: PatchSelection?,
        options: Options,
        persistState: Boolean = persistConfiguration,
        filterOptions: Boolean = true,
        pendingInputs: Set<String> = emptySet(),
        deferredOptions: PatchProfilePayload? = null,
        storedOptions: PatchProfilePayload? = null,
        resetSelectionBundles: Set<Int> = emptySet(),
        resetOptionPatches: PatchSelection = emptyMap(),
        initialSelection: PatchSelection? = null,
    ): Job {
        // A restored Required Options screen can submit before its parent finishes loading.
        // The loader's own update must neither wait on itself nor supersede that queued edit.
        val initializingProfile = profileId != null && !filterOptions
        val inputs = patchOptionInputManager.pendingInputsIn(pendingInputs)
        // The profile may reconcile its original options before the submitted files are visible.
        val reservation = if (profileId != null && inputs.isNotEmpty()) {
            patchOptionInputManager.pendingInputOwnership(initiallyReferenced = inputs)
        } else null
        if (profileId == null) pendingOptionInputOwnership.accept(inputs)
        if (!initializingProfile) configurationUpdateJob?.cancel()
        return viewModelScope.launch {
            if (!initializingProfile) awaitProfileInitialization()
            optionsLoadJob?.cancel()
            optionsLoadJob = null

            val scoped = if (filterOptions || (persistConfiguration && persistState)) awaitScopedBundles() else null
            val previousState = selectionState as? SelectionState.Customized
            val pickerEdit = scoped?.let {
                PickerSelectionEdit(
                    selection, it.bundles, resetSelectionBundles, resetOptionPatches, initialSelection,
                    previousState = previousState,
                    previousBuilds = editedBuilds,
                )
            }
            uneditedOptions = storedOptions
            pendingMorpheOptions = if (filterOptions) requireNotNull(pickerEdit).remainingPendingOptions(pendingMorpheOptions)
                else deferredOptions
            val mergedSelection = if (filterOptions) {
                requireNotNull(pickerEdit).applyTo(previousState?.patchSelection.orEmpty())
            } else selection
            if (!filterOptions || requireNotNull(pickerEdit).replacesSetupSelection) {
                if (!filterOptions || selection == null) rememberedBundleSelections.clear()
                else rememberedBundleSelections.keys.removeAll(requireNotNull(scoped).bundles.mapTo(mutableSetOf()) { it.uid })
                editedBuilds = if (filterOptions && mergedSelection != null) {
                    requireNotNull(pickerEdit).updatedBuilds(editedBuilds)
                } else emptyMap()
                mergedSelection?.let(::rememberBundleSelections)
            }
            selectionState = if (filterOptions) {
                requireNotNull(pickerEdit).setupAfterSave(selectionState, mergedSelection)
            } else {
                selection?.let { SelectionState.Customized(it, fromRecord = true) } ?: SelectionState.Default
            }

            val filteredOptions = if (filterOptions) {
                val bundles = requireNotNull(scoped).bundles
                val previous = this@SelectedAppInfoViewModel.options
                withContext(Dispatchers.Default) {
                    previous.mergePickerEdits(options, bundles, resetSelectionBundles, resetOptionPatches)
                }
            } else {
                options
            }
            val optionsToPersist = withContext(Dispatchers.Main) {
                optionResetScopes = if (filterOptions) optionResetScopes + requireNotNull(pickerEdit).optionResetScopes
                    else emptySet()
                replaceOptions(filteredOptions)
                scopedPatchConfiguration.value?.takeIf(::isCurrentPatchConfiguration)?.let { restorePendingOptions(it.bundles) }
                if (profileId != null && filterOptions) {
                    profilePickerEdits = ProfilePickerEdits(
                        selectionState,
                        editedBuilds,
                        optionResetScopes.groupBy({ it.first }, { it.second }),
                        pendingMorpheOptions?.let { json.encodeToString(it) }
                    )
                }
                scoped?.let { getOptionsFiltered(it.bundles) } ?: this@SelectedAppInfoViewModel.options
            }

            if (!persistConfiguration || !persistState) return@launch
            withContext(Dispatchers.Default) {
                val bundles = requireNotNull(scoped).bundles
                // A rename patch chooses its package during execution. Save its configuration once the APK exists.
                if (selection != null && bundles.selectsPackageRename(selection)) return@withContext
                requireNotNull(pickerEdit).persist(selectionRepository, packageName, mergedSelection)

                optionsRepository.saveOptions(packageName, optionsToPersist, pickerEdit.preserveOptionKeys)
            }
        }.also { update ->
            if (!initializingProfile) configurationUpdateJob = update
            if (reservation != null) update.invokeOnCompletion { reservation.releaseAll() }
        }
    }

    fun updateSelectedApp(app: SelectedApp) {
        if (selectedApp == app) return
        // A patcher retry can return a preserved copy at a different path.
        replaceSelection(app, downloaded = isDownloadedCopy(selectedApp))
    }

    fun shouldAutoLaunchProfile() = autoLaunchProfilePatcher

    fun markProfileAutoLaunchConsumed() {
        autoLaunchProfilePatcher = false
        autoPatchProfile = false
    }

    fun shouldAutoPatchProfile() = autoPatchProfile

    data class ProfileLaunchState(
        val profile: PatchProfile,
        val selection: PatchSelection?,
        val options: Options,
        val missingBundles: Set<Int>,
        val changedBundles: Set<Int>
    )

    enum class Error(@param:StringRes val resourceId: Int) {
        NoPluginsInstalled(R.string.downloader_no_plugins_installed),
        NoUsablePlugins(R.string.downloader_no_plugins_available),
        SourceSelectionRequired(R.string.downloader_helper_source_required)
    }

    private fun PatchBundleInfo.Scoped.appSpecificRecommendationPatches(
        packageName: String,
        selectedPatches: Set<String>? = null
    ): List<PatchInfo> {
        val appPatches = patches.filter { patch ->
            patch.compatiblePackages?.any { it.packageName.equals(packageName, ignoreCase = true) } == true
        }
        if (selectedPatches == null) return appPatches
        return appPatches.filter { it.name in selectedPatches }.ifEmpty { appPatches }
    }

    private fun PatchBundleInfo.Scoped.collectBundleSupport(
        packageName: String,
        patches: List<PatchInfo>
    ): BundleSupport {
        var supportsAllVersions = false
        val versions = mutableSetOf<String>()
        val stableVersions = mutableSetOf<String>()
        val experimentalVersions = mutableSetOf<String>()
        val versionCodes = mutableMapOf<String, MutableSet<Long>>()

        patches.asSequence()
            .flatMap { it.compatiblePackages.orEmpty().asSequence() }
            .filter { it.packageName.equals(packageName, ignoreCase = true) }
            .forEach { compatible ->
                if (bundleType == PatchBundleType.MORPHE) {
                    compatible.versionCodes.orEmpty().forEach { (version, codes) ->
                        versionCodes.getOrPut(version) { mutableSetOf() } += codes
                    }
                }
                val supportedVersions = compatible.versions
                if (supportedVersions.isNullOrEmpty()) {
                    supportsAllVersions = true
                } else {
                    val supportedExperimentalVersions = compatible.experimentalVersions.orEmpty()
                    versions += supportedVersions
                    experimentalVersions += supportedExperimentalVersions
                    stableVersions += supportedVersions.filterNot { it in supportedExperimentalVersions }
                }
            }

        return BundleSupport(
            supportsAllVersions = supportsAllVersions,
            versions = versions,
            stableVersions = stableVersions,
            experimentalVersions = experimentalVersions,
            versionCodes = versionCodes
        )
    }

    private data class BundleSupport(
        val supportsAllVersions: Boolean,
        val versions: Set<String>,
        val stableVersions: Set<String>,
        val experimentalVersions: Set<String>,
        val versionCodes: Map<String, Set<Long>>
    ) {
        fun allowsRecommendation(versionOverride: String?, targetsAllVersions: Boolean): Boolean = when {
            targetsAllVersions -> supportsAllVersions
            versionOverride != null -> supportsAllVersions || versionOverride in versions
            else -> true
        }
    }

    private fun PatchBundleInfo.Scoped.recommendedVersionForPatches(
        packageName: String,
        patches: List<PatchInfo>
    ): String? {
        if (patches.isEmpty()) return null

        return when (bundleType) {
            PatchBundleType.REVANCED -> {
                val versionCounts = patches
                    .asSequence()
                    .map { it.toPatcherPatch() }
                    .toSet()
                    .revancedMostCommonCompatibleVersions(countUnusedPatches = true)[packageName]
                    ?: return null
                selectSuggestedPatchVersion(versionCounts)
            }

            PatchBundleType.MORPHE,
            PatchBundleType.RESEAM,
            PatchBundleType.AMPLE -> suggestedMorpheVersions(patches, packageName)[packageName]
        }
    }

    private suspend fun resolveVersionFromDownloaderData(
        plugin: LoadedDownloaderPlugin,
        data: Parcelable,
        targetVersion: String?
    ): String? = when (data) {
        is DownloaderPackage -> sanitizeVersionString(data.version)
        is DownloadUrl -> resolveVersionFromDownloadUrl(data, sanitizeVersionString(targetVersion) ?: targetVersion)
        else -> {
            Log.d(TAG, "Unhandled downloader data type from ${plugin.packageName}: ${data::class.java.simpleName}")
            null
        }
    }

    private suspend fun resolveVersionFromDownloadUrl(
        downloadUrl: DownloadUrl,
        targetVersion: String?
    ): String? = withContext(Dispatchers.IO) {
        val probe = runCatching { probeDownloadUrl(downloadUrl) }.getOrNull()
        val candidates = buildList {
            probe?.filename?.let(::add)
            probe?.finalUrl?.let(::add)
            add(downloadUrl.url)
            sanitizeVersionString(targetVersion)?.let(::add)
        }

        candidates.firstNotNullOfOrNull { candidate ->
            candidate?.let(::extractVersionCandidate)
        }
    }

    private data class ProbeResult(val finalUrl: String, val filename: String?)

    private fun probeDownloadUrl(downloadUrl: DownloadUrl): ProbeResult {
        var currentUrl = downloadUrl.url
        var filename: String? = null

        repeat(4) {
            val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "HEAD"
                connectTimeout = 10_000
                readTimeout = 10_000
                useCaches = false
                doInput = true
                downloadUrl.headers.forEach(::setRequestProperty)
            }

            connection.connect()
            connection.getHeaderField("Content-Disposition")?.let { disposition ->
                parseFilename(disposition)?.let { resolved -> filename = resolved }
            }

            val code = runCatching { connection.responseCode }.getOrDefault(-1)
            val location = connection.getHeaderField("Location")

            if (code in 300..399 && !location.isNullOrBlank()) {
                currentUrl = URL(URL(currentUrl), location).toString()
                return@repeat
            }

            if (filename.isNullOrBlank()) {
                filename = connection.url.path.substringAfterLast('/').takeIf { it.isNotBlank() }
            }

            return ProbeResult(currentUrl, filename)
        }

        return ProbeResult(currentUrl, filename)
    }

    private fun parseFilename(contentDisposition: String): String? {
        contentDisposition.split(';').forEach { part ->
            val trimmed = part.trim()
            if (trimmed.startsWith("filename", ignoreCase = true)) {
                val value = trimmed.substringAfter('=').trim().trim('"')
                if (value.isNotBlank()) return value
            }
        }
        return null
    }

    private fun extractVersionCandidate(raw: String): String? {
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        // Strip build metadata / query markers that occasionally leak into filenames or URLs.
        val cleaned = decoded
            .substringBefore('$')
            .trimEnd('-', '_', '.', '+')
        if (cleaned.isBlank()) return null
        val qualifiedPattern = Regex(
            """\d+(?:[._-]\d+){1,5}(?:[._-](?:release|beta|alpha|rc|build)[A-Za-z0-9.]*)?""",
            RegexOption.IGNORE_CASE
        )
        val numericPattern = Regex("""\d+(?:[._-]\d+){1,5}""")
        val matches = (qualifiedPattern.findAll(cleaned) + numericPattern.findAll(cleaned))
            .map { it.value }
            .distinct()
            .toList()
        if (matches.isEmpty()) return null

        val best = matches
            .map { it to scoreVersionCandidate(it) }
            .maxWithOrNull(
                compareBy<Pair<String, Int>> { it.second }
                    .thenBy { it.first.length } // prefer shorter strings
                    .thenBy { leadingNumber(it.first) } // prefer smaller leading number
            )?.first ?: return null
        var normalized = best
            .trim('.', '-', '_')
            .replace("_", ".")
            .replace(Regex("(?<=\\d)-(\\d)")) { ".$1" }
        normalized = trimBuildMetadata(normalized)
        if (normalized.isBlank()) return null
        if (!normalized.first().isDigit()) return null
        if (!normalized.contains('.')) return null
        val firstNumeric = leadingNumber(normalized)
        val hasQualifier = hasQualifier(normalized)
        val dotCount = normalized.count { it == '.' }
        if (firstNumeric > 200000 && !hasQualifier && dotCount <= 1) return null
        return normalized
    }

    private fun sanitizeVersionString(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        extractVersionCandidate(trimmed)?.let { return it }
        val withoutPrefix = trimmed.removePrefix("v").trim()
        return withoutPrefix.takeIf { it.isNotBlank() && withoutPrefix.first().isDigit() }
    }

    private fun scoreVersionCandidate(candidate: String): Int {
        var score = 0
        val hasQualifier = hasQualifier(candidate)
        val parts = candidate.split('.', '-', '_').filter { it.isNotBlank() }
        val firstPart = parts.firstOrNull() ?: ""
        val firstNumeric = firstPart.toIntOrNull() ?: 0

        if (hasQualifier) score += 10
        if (parts.size >= 3) score += 6
        if (parts.size >= 4) score += 2
        if (firstPart.length <= 4) score += 4
        if (firstNumeric in 1..9999) score += 2
        if (candidate.length <= 20) score += 2

        // Penalize likely version codes (very large leading number with few segments and no qualifier)
        if (firstPart.length >= 6 && !hasQualifier) score -= 8
        if (firstNumeric > 200000 && !hasQualifier) score -= 6
        if (parts.size <= 2 && !hasQualifier) score -= 3

        return score
    }

    private fun trimBuildMetadata(value: String): String {
        return value.substringBefore('$').trim('.', '-', '_')
    }

    private fun leadingNumber(candidate: String): Int {
        val first = candidate.split('.', '-', '_').firstOrNull()?.trim() ?: return Int.MAX_VALUE
        return first.toIntOrNull() ?: Int.MAX_VALUE
    }

    private fun hasQualifier(candidate: String): Boolean =
        candidate.contains(Regex("(release|beta|alpha|rc|build)", RegexOption.IGNORE_CASE))

    private fun looksLikeVersionCode(value: String): Boolean {
        val numericOnly = value.all { it.isDigit() || it == '.' }
        val first = value.split('.', '-', '_').firstOrNull()?.trim().orEmpty()
        val firstNum = first.toLongOrNull() ?: return false
        val dotCount = value.count { it == '.' }
        return numericOnly && firstNum > 200000 && dotCount <= 1
    }

    private companion object {
        private val TAG = SelectedAppInfoViewModel::class.java.simpleName ?: "SelectedAppInfoViewModel"
    }
}

internal fun InstallerManager.primaryIsMount() = baseInstallerToken(getPrimaryToken()) == InstallerManager.Token.AutoSaved

internal fun initialPickerMount(
    remembered: Boolean?, hasRoot: Boolean, choosePerInstall: Boolean, primaryMount: Boolean,
) = hasRoot && (remembered ?: (!choosePerInstall && primaryMount))

internal fun SelectionState.downloadPatchScope(
    editedBuilds: Map<Int, Set<String>>, allowUniversal: Boolean, preferredBundleUid: Int?,
): DownloadPatchScope? {
    val custom = this as? SelectionState.Customized
    // An implicit recommendation submits the chosen bundle's defaults for every possible build.
    val defaults = this == SelectionState.Default ||
        (custom?.recommendationBundleUid != null && custom.patchSelection.isEmpty())
    if (!defaults && editedBuilds.isEmpty() && allowUniversal) return null
    return DownloadPatchScope(
        editedBuilds = editedBuilds,
        followsDefaults = defaults,
        allowUniversal = allowUniversal,
        limitDefaultsToRequestedBundles = preferredBundleUid != null || custom?.recommendationBundleUid != null,
    )
}

internal fun PatchBundleInfo.Scoped.recommendationSelection(
    remembered: Set<String>, allowIncompatible: Boolean,
): SelectionState.Customized {
    val available = patchSequence(allowIncompatible).mapTo(mutableSetOf()) { it.name }
    // Previewing one APK must not discard sibling rows or pin a legacy alias to that build.
    val request = remembered.filterTo(mutableSetOf()) { key ->
        storedPatchIndex[key]?.name in available || key in otherBuildPatches || key in ambiguousMorpheNames
    }
    return SelectionState.Customized(
        if (request.isEmpty()) emptyMap() else mapOf(uid to request),
        unsavedRecommendation = true,
        recommendationBundleUid = uid,
    )
}

private fun PatchBundleInfo.Scoped.recommendationDefaults(
    allowIncompatible: Boolean, installerType: PatchInstallerType, availabilityEnabled: Boolean,
): Set<String> {
    fun defaults(allow: Boolean) = patchSequence(allow)
        .filter { it.defaultSelected(installerType, availabilityEnabled) }
        .map { it.name }.toSet()
    return defaults(allowIncompatible).ifEmpty { defaults(false) }
        .ifEmpty { patchSequence(false).map { it.name }.toSet() }
}

internal fun SelectionState.forCurrentBuild(
    bundles: List<PatchBundleInfo.Scoped>, builds: Map<Int, Set<String>>,
): SelectionState {
    if (this !is SelectionState.Customized) return this
    // A scoped reset follows this recommendation's defaults, not every enabled bundle's.
    val active = patchSelection.forEditedBuilds(bundles, builds)
        ?: if (recommendationBundleUid != null) emptyMap() else return SelectionState.Default
    return if (active === patchSelection) this else copy(patchSelection = active)
}

// A fresh Repatch opens in automatic mode. An existing picker can have an explicit recommendation.
internal fun SelectionState.Customized.forPickerAvailability(
    bundles: List<PatchBundleInfo.Scoped>, allowIncompatible: Boolean,
    installerType: PatchInstallerType, availabilityEnabled: Boolean, removeGmsCore: Boolean,
    preferredBundleUid: Int? = null, versionOverride: String? = null,
): SelectionState {
    if (bundles.isEmpty()) return this
    val state = prunedForAvailability(bundles, allowIncompatible)
    if (state !is SelectionState.Customized || preferredBundleUid != null || !versionOverride.isNullOrBlank()) return state

    // Attaching an APK clears the version override before its patch list is available.
    if (state.recommendationBundleUid != null && state.patchSelection.isEmpty() &&
        bundles.none { it.uid == state.recommendationBundleUid && it.patchSequence(allowIncompatible).any() }
    ) return state.afterRecommendationCleared()
    if (!state.canUsePackageDefaults) return state

    val executable = state.patches(bundles, allowIncompatible, installerType, availabilityEnabled, removeGmsCore)
    if (executable.values.any { it.isNotEmpty() }) return state
    // Missing bundles and unresolved build aliases can still supply the requested patches later.
    for ((uid, keys) in state.patchSelection) {
        val bundle = bundles.firstOrNull { it.uid == uid } ?: return state
        if (keys.any { it in bundle.ambiguousMorpheNames || it in bundle.otherBuildPatches }) return state
    }
    return SelectionState.Default
}

internal fun SelectionState.Customized.prunedForAvailability(
    bundles: List<PatchBundleInfo.Scoped>, allowIncompatible: Boolean,
): SelectionState {
    if (bundles.isEmpty()) return this
    val byUid = bundles.associateBy { it.uid }
    val filtered = buildMap<Int, Set<String>> {
        for ((uid, patches) in patchSelection) {
            val bundle = byUid[uid]
            if (bundle == null) {
                put(uid, patches)
                continue
            }
            val allowed = bundle.patchSequence(allowIncompatible).mapTo(mutableSetOf()) { it.name }
            // Keep the original alias until the user chooses a specific variant.
            val kept = patches.filterTo(mutableSetOf()) { stored ->
                bundle.storedPatchIndex[stored]?.name in allowed ||
                    stored in bundle.ambiguousMorpheNames || stored in bundle.otherBuildPatches
            }
            if (kept.isNotEmpty()) put(uid, kept)
        }
    }
    if (filtered == patchSelection) return this
    if (filtered.isEmpty() && canUsePackageDefaults && patchSelection.values.any { it.isNotEmpty() }) {
        return SelectionState.Default
    }
    return copy(patchSelection = filtered)
}

internal fun SelectionState.afterRecommendationCleared(): SelectionState =
    if (this is SelectionState.Customized && !fromRecord && patchSelection.values.all { it.isEmpty() }) {
        SelectionState.Default
    } else this

internal sealed interface SelectionState : Parcelable {
    fun patches(
        bundles: List<PatchBundleInfo.Scoped>,
        allowIncompatible: Boolean,
        installerType: PatchInstallerType,
        availabilityEnabled: Boolean,
        removeGmsCore: Boolean,
    ): PatchSelection

    @Parcelize
    data class Customized(
        val patchSelection: PatchSelection,
        val fromRecord: Boolean = false,
        val unsavedRecommendation: Boolean = false,
        val recommendationBundleUid: Int? = null,
    ) : SelectionState {
        val canUsePackageDefaults get() = !fromRecord && recommendationBundleUid == null

        override fun patches(
            bundles: List<PatchBundleInfo.Scoped>,
            allowIncompatible: Boolean,
            installerType: PatchInstallerType,
            availabilityEnabled: Boolean,
            removeGmsCore: Boolean,
        ): PatchSelection {
            val resolved = bundles.mapNotNull { bundle ->
                val saved = patchSelection[bundle.uid] ?: if (bundle.uid == recommendationBundleUid) {
                    bundle.recommendationDefaults(allowIncompatible, installerType, availabilityEnabled)
                } else return@mapNotNull null
                val ids = bundle.resolveStoredSelection(saved)
                if (ids.isEmpty() && saved.any { it in bundle.otherBuildPatches || it in bundle.ambiguousMorpheNames }) return@mapNotNull null
                bundle.uid to ids
            }.toMap()
            return bundles.filter { it.uid in resolved }.toPatchSelection(allowIncompatible) { uid, patch ->
                patch.name in resolved.getValue(uid)
            }
            .applyAvailability(
                installerType,
                bundles.associate { bundle ->
                    bundle.uid to bundle.patchSequence(allowIncompatible)
                        .associateBy(PatchInfo::name)
                },
                availabilityEnabled
            )
            .removeGmsCoreSupport(removeGmsCore)
        }
    }

    @Parcelize
    data object Default : SelectionState {
        override fun patches(
            bundles: List<PatchBundleInfo.Scoped>,
            allowIncompatible: Boolean,
            installerType: PatchInstallerType,
            availabilityEnabled: Boolean,
            removeGmsCore: Boolean,
        ) = bundles.toPatchSelection(allowIncompatible) { _, patch ->
            patch.defaultSelected(installerType, availabilityEnabled)
        }.removeGmsCoreSupport(removeGmsCore)
    }
}

data class BundleRecommendationDetail(
    val bundleUid: Int,
    val name: String,
    val recommendedVersion: String?,
    val recommendedVersionCodes: Set<Long>,
    val recommendedVersionExperimental: Boolean,
    val otherSupportedVersions: List<SupportedVersionInfo>,
    val supportsAllVersions: Boolean
)

internal suspend fun PatchProfilePayload.manualRepatchConfiguration(
    packageName: String, applied: PatchSelection, scopedBundles: Map<Int, PatchBundleInfo.Scoped>,
    sources: Map<Int, PatchBundleSource>, allowUniversal: Boolean, allowIncompatible: Boolean,
    roomOptions: suspend () -> PatchProfilePayload,
): PatchProfileConfiguration {
    val saved = bundles.filterNot { it.repatchOnly || it.appliedOnly }
    if (saved.size == bundles.size) return toConfiguration(scopedBundles, sources, forPicker = true)

    // A marker alone cannot make an otherwise unusable saved request override Room.
    if (saved.isNotEmpty()) {
        val recorded = copy(bundles = saved).toConfiguration(scopedBundles, sources)
        val request = BatchConfiguration(recorded.selection, recorded.options, recorded.pendingOptions)
        val visible = scopedBundles.values.filter { it.enabled }.visiblePickerBundles(allowUniversal)
        val mismatch = visible.none { it.compatible.isNotEmpty() || it.universal.isNotEmpty() }
        val selectable = visible.associate { bundle ->
            bundle.uid to bundle.patchSequence(allowIncompatible || mismatch).mapTo(mutableSetOf()) { it.name }
        }
        if (request.appliesTo(packageName, scopedBundles, selectable)) {
            return copy(bundles = bundles.filterNot { it.appliedOnly }).toConfiguration(scopedBundles, sources, forPicker = true)
        }
    }
    val picker = toConfiguration(scopedBundles, sources, forPicker = true)
    val stored = roomOptions()
    val restored = stored.restoreVisibleOptions(scopedBundles)
    return picker.copy(
        selection = applied.mergeWith(picker.selection), options = restored.options,
        pendingOptions = restored.pendingOptions, storedOptions = stored.takeIf { it.bundles.isNotEmpty() },
    )
}

internal fun Collection<PatchBundleInfo.Scoped>.visiblePickerBundles(allowUniversal: Boolean) =
    map { if (allowUniversal) it else it.withoutUniversalPatches() }

private fun PatchBundleInfo.Scoped.withoutUniversalPatches(): PatchBundleInfo.Scoped {
    if (universal.isEmpty()) return this

    val filteredPatches = patches.filter { it.compatiblePackages != null }
    return copy(
        patches = filteredPatches,
        universal = emptyList()
    )
}
