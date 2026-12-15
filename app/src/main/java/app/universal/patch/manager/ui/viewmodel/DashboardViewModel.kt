package app.universal.patch.manager.ui.viewmodel

import android.app.Activity
import android.annotation.SuppressLint
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageInstaller as AndroidPackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Parcelable
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.universal.patch.manager.BuildConfig
import app.universal.patch.manager.R
import app.universal.patch.manager.data.platform.NetworkInfo
import app.universal.patch.manager.domain.bundles.PatchBundleSource.Extensions.asRemoteOrNull
import app.universal.patch.manager.domain.installer.InstallCancelledException
import app.universal.patch.manager.domain.installer.InstallResult
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.installer.RootInstaller
import app.universal.patch.manager.domain.installer.SessionDeadException
import app.universal.patch.manager.domain.installer.SessionInstaller
import app.universal.patch.manager.domain.installer.ShizukuInstaller
import app.universal.patch.manager.domain.installer.root.RootMountSuspension
import app.universal.patch.manager.domain.installer.root.RootMountTransactionCoordinator
import app.universal.patch.manager.domain.installer.root.installAsPlayStoreWithMountRollback
import app.universal.patch.manager.domain.installer.root.launchExternalInstallerWithMountFinalization
import app.universal.patch.manager.domain.installer.root.restore
import app.universal.patch.manager.domain.installer.root.retire
import app.universal.patch.manager.domain.installer.root.suspendRootMountForPackageInstall
import app.universal.patch.manager.domain.manager.KeystoreManager
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.repository.AnnouncementRepository
import app.universal.patch.manager.domain.repository.DownloadedAppFiles
import app.universal.patch.manager.domain.repository.DownloaderPluginRepository
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.PatcherRuntimePluginRepository
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.network.downloader.LoadedDownloaderPlugin
import app.universal.patch.manager.network.api.UpmAPI
import app.universal.patch.manager.network.dto.ReVancedAnnouncement
import app.universal.patch.manager.patcher.patch.ReseamBundleFormat
import app.universal.patch.manager.network.dto.ReVancedAsset
import app.universal.patch.manager.patcher.split.InstalledSplitArchiveBuilder
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.patcher.split.SplitArchiveDisplayResolver
import app.universal.patch.manager.patcher.split.SplitMergeRuntime
import app.universal.patch.manager.patcher.split.SplitMergeSessionInfo
import com.reandroid.arsc.ARSCLib
import app.universal.patch.manager.patcher.worker.PatcherMemoryUsage
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.announcementTagKey
import app.universal.patch.manager.util.SplitMergeNotification
import app.universal.patch.manager.service.SplitMergeTaskMonitorService
import app.universal.patch.manager.util.toast
import app.universal.patch.manager.util.showInstallProgressToast
import app.universal.patch.manager.util.uiSafe
import app.universal.patch.manager.util.withRepeatingToast
import app.universal.patch.manager.plugin.downloader.GetScope
import app.universal.patch.manager.plugin.downloader.OutputDownloadScope
import app.universal.patch.manager.plugin.downloader.PluginHostApi
import app.universal.patch.manager.plugin.downloader.UserInteractionException
import app.universal.patch.manager.util.ExportNameFormatter
import app.universal.patch.manager.util.PatchBundleFileIntent
import app.universal.patch.manager.util.PatchBundleFileIntentParser
import app.universal.patch.manager.util.PatchBundleFileManifest
import app.universal.patch.manager.util.PatchBundleExportData
import app.universal.patch.manager.util.PatchedAppExportData
import app.universal.patch.manager.util.simpleMessage
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Date
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import kotlin.coroutines.coroutineContext

private const val SPLIT_MERGE_NOTIFICATION_PROGRESS_MAX = 1000
private const val SPLIT_MERGE_EXTERNAL_INSTALL_TIMEOUT_MS = 120_000L
private const val SPLIT_MERGE_INSTALL_POLL_INTERVAL_MS = 1_000L
private const val SPLIT_MERGE_INSTALL_TOAST_INTERVAL_MS = 2_500L
internal const val SPLIT_MERGE_PRESET_UNSELECTED = "unselected"

internal enum class NewPluginNotification {
    DOWNLOADER,
    PATCHER_RUNTIME
}

private data class NewPluginNotificationOrder(
    val notification: NewPluginNotification,
    val firstInstallTime: Long
)

data class PatchBundleFileImportState(
    val fileIntent: PatchBundleFileIntent,
    val manifest: PatchBundleFileManifest? = null
)

@OptIn(PluginHostApi::class)
class DashboardViewModel(
    private val app: Application,
    private val patchBundleRepository: PatchBundleRepository,
    private val downloaderPluginRepository: DownloaderPluginRepository,
    private val patcherRuntimePluginRepository: PatcherRuntimePluginRepository,
    private val announcementRepository: AnnouncementRepository,
    private val reVancedAPI: UpmAPI,
    private val networkInfo: NetworkInfo,
    val prefs: PreferencesManager,
    private val keystoreManager: KeystoreManager,
    private val installerManager: InstallerManager,
    private val rootInstaller: RootInstaller,
    private val rootMountCoordinator: RootMountTransactionCoordinator,
    private val shizukuInstaller: ShizukuInstaller,
    private val sessionInstaller: SessionInstaller,
    private val pm: PM,
) : ViewModel() {
    val availablePatches =
        patchBundleRepository.enabledBundlesInfoFlow.map { it.values.sumOf { bundle -> bundle.patches.size } }
    val patchBundlesLoading = patchBundleRepository.reloadInProgress
    val bundleUpdateProgress = patchBundleRepository.bundleUpdateProgress
    val bundleImportProgress = patchBundleRepository.bundleImportProgress
    private val contentResolver: ContentResolver = app.contentResolver
    private val powerManager = app.getSystemService<PowerManager>()!!

    internal val newPluginNotifications = combine(
        downloaderPluginRepository.newPluginPackageNames,
        patcherRuntimePluginRepository.newPluginPackageNames
    ) { downloaderPackageNames, patcherRuntimePackageNames ->
        listOfNotNull(
            newPluginNotificationOrder(
                notification = NewPluginNotification.DOWNLOADER,
                packageNames = downloaderPackageNames
            ),
            newPluginNotificationOrder(
                notification = NewPluginNotification.PATCHER_RUNTIME,
                packageNames = patcherRuntimePackageNames
            )
        )
            .sortedWith(
                compareBy<NewPluginNotificationOrder> { it.firstInstallTime }
                    .thenBy { it.notification.ordinal }
            )
            .map { it.notification }
    }.flowOn(Dispatchers.IO)
    val loadedDownloaderPlugins = downloaderPluginRepository.loadedPluginsFlow

    /**
     * Android 11 kills the app process after granting the "install apps" permission, which is a problem for the patcher screen.
     * This value is true when the conditions that trigger the bug are met.
     *
     * See: https://github.com/ReVanced/revanced-manager/issues/2138
     */
    val android11BugActive get() = Build.VERSION.SDK_INT == Build.VERSION_CODES.R && !pm.canInstallPackages()

    var updatedManagerRelease: ReVancedAsset? by mutableStateOf(null)
        private set
    val updatedManagerVersion: String?
        get() = updatedManagerRelease?.version
    var unreadAnnouncement: ReVancedAnnouncement? by mutableStateOf(null)
        private set
    var showBatteryOptimizationsWarning by mutableStateOf(false)
        private set
    var pendingPatchBundleFileImport: PatchBundleFileImportState? by mutableStateOf(null)
        private set
    private var patchBundleFileManifestJob: Job? = null

    private val bundleListEventsChannel = Channel<BundleListViewModel.Event>()
    val bundleListEventsFlow = bundleListEventsChannel.receiveAsFlow()
    private val splitMergeStateFlow = MutableStateFlow(SplitMergeState())
    val splitMergeState = splitMergeStateFlow.asStateFlow()
    private val launchActivityChannel = Channel<Intent>()
    val launchActivityFlow = launchActivityChannel.receiveAsFlow()
    private val openSplitMergeScreenChannel = Channel<Unit>()
    val openSplitMergeScreenFlow = openSplitMergeScreenChannel.receiveAsFlow()
    private val splitMergeWorkspace = app.cacheDir.resolve("split-merge-tools").apply { mkdirs() }
    private val splitMergeRuntime = SplitMergeRuntime(app)
    private val onSplitMergeTaskClosed: () -> Unit = { cancelSplitMerge() }
    private val splitMergeNotificationLock = Any()
    private var cachedMergedApk: File? = null
    private var activeSplitMergeRunWorkspace: File? = null
    private var splitMergeJob: Job? = null
    private var splitMergePluginJob: Job? = null
    private var splitMergeCancellationJob: Job? = null
    private var splitMergeInstallJob: Job? = null
    private var splitMergeExternalInstall: InstallerManager.InstallPlan.External? = null
    private var splitMergePlugin: LoadedDownloaderPlugin? = null
    private var pendingSplitMergeSource: PendingSplitMergeSource? = null
    private var lastSplitMergeNotificationSubStepIndex = -1
    private var lastSplitMergeNotificationProgress = 0
    private var launchedActivity by mutableStateOf<CompletableDeferred<ActivityResult>?>(null)
    val activeSplitMergePluginId: String? get() = splitMergePlugin?.id

    init {
        SplitMergeTaskMonitorService.register(onSplitMergeTaskClosed)
        viewModelScope.launch { observeManagerUpdates() }
        viewModelScope.launch { updateBatteryOptimizationsWarning() }
        viewModelScope.launch {
            prefs.announcementSystemEnabled.flow.collect { enabled ->
                if (!enabled) {
                    unreadAnnouncement = null
                }
            }
        }
        viewModelScope.launch {
            prefs.showBatteryOptimizationBanner.flow.collect { bannerEnabled ->
                showBatteryOptimizationsWarning = bannerEnabled &&
                    !powerManager.isIgnoringBatteryOptimizations(app.packageName)
            }
        }
    }

    private fun newPluginNotificationOrder(
        notification: NewPluginNotification,
        packageNames: Set<String>
    ): NewPluginNotificationOrder? {
        if (packageNames.isEmpty()) return null

        val firstInstallTime = packageNames
            .mapNotNull { packageName ->
                pm.getPackageInfo(packageName)
                    ?.firstInstallTime
                    ?.takeIf { it > 0L }
            }
            .minOrNull()
            ?: Long.MAX_VALUE
        return NewPluginNotificationOrder(notification, firstInstallTime)
    }

    fun ignoreNewDownloaderPlugins() = viewModelScope.launch {
        downloaderPluginRepository.acknowledgeAllNewPlugins()
    }

    fun ignoreNewPatcherRuntimePlugins() = viewModelScope.launch {
        patcherRuntimePluginRepository.acknowledgeAllNewPlugins()
    }

    private suspend fun observeManagerUpdates() {
        prefs.enableManagerPrereleasesForVersion(BuildConfig.VERSION_NAME)
        observeManagerUpdateChannel(
            prefs.useManagerPrereleases.flow, prefs.managerAutoUpdates.flow,
            invalidate = { updatedManagerRelease = null },
            check = { channel ->
                if (networkInfo.isConnected()) runCatching { reVancedAPI.getAppUpdate(channel) } else null
            },
            publish = { result ->
                if (result != null) uiSafe(app, R.string.failed_to_check_updates, "Failed to check for updates") {
                    updatedManagerRelease = result.getOrThrow()
                    if (updatedManagerRelease == null && prefs.viewedManagerUpdateVersion.get().isNotEmpty()) {
                        prefs.viewedManagerUpdateVersion.update("")
                    }
                }
            }
        )
    }

    fun refreshAnnouncements(forceRefresh: Boolean = false) {
        viewModelScope.launch {
            checkForAnnouncements(forceRefresh)
        }
    }

    private suspend fun checkForAnnouncements(forceRefresh: Boolean = false) {
        if (!prefs.announcementSystemEnabled.get() || !networkInfo.isConnected()) {
            unreadAnnouncement = null
            return
        }

        uiSafe(app, R.string.failed_to_check_announcements, "Failed to check for announcements") {
            val announcements = withContext(Dispatchers.IO) {
                announcementRepository.getAnnouncements(forceRefresh = forceRefresh)
            } ?: return@uiSafe

            if (!prefs.announcementSystemEnabled.get()) {
                unreadAnnouncement = null
                return@uiSafe
            }

            val readAnnouncements = prefs.readAnnouncements.get()
            if (readAnnouncements.isEmpty()) {
                prefs.readAnnouncements.update(announcements.mapTo(mutableSetOf()) { it.id.toString() })
                return@uiSafe
            }

            unreadAnnouncement = announcements.firstOrNull { announcement ->
                val notArchived = announcement.archivedAt
                    ?.toEpochMilliseconds()
                    ?.let { it > System.currentTimeMillis() }
                    ?: true
                val relevantTag = announcement.tags.any { tag ->
                    val normalized = announcementTagKey(tag)
                    normalized.contains("revanced") || normalized.contains("manager")
                }
                val unread = announcement.id.toString() !in readAnnouncements
                notArchived && relevantTag && unread
            }
        }
    }

    fun markUnreadAnnouncementRead() {
        viewModelScope.launch {
            unreadAnnouncement?.let { announcement ->
                prefs.edit {
                    prefs.readAnnouncements += announcement.id.toString()
                }
            }
            unreadAnnouncement = null
        }
    }

    fun markAnnouncementRead(id: Long) {
        viewModelScope.launch {
            prefs.edit {
                prefs.readAnnouncements += id.toString()
            }
            if (unreadAnnouncement?.id == id) {
                unreadAnnouncement = null
            }
        }
    }

    fun updateBatteryOptimizationsWarning() {
        viewModelScope.launch {
            val bannerEnabled = prefs.showBatteryOptimizationBanner.get()
            showBatteryOptimizationsWarning =
                bannerEnabled && !powerManager.isIgnoringBatteryOptimizations(app.packageName)
        }
    }

    fun setShowManagerUpdateDialogOnLaunch(value: Boolean) {
        viewModelScope.launch {
            prefs.showManagerUpdateDialogOnLaunch.update(value)
        }
    }

    fun applyAutoUpdatePrefs(manager: Boolean) = viewModelScope.launch {
        prefs.firstLaunch.update(false)

        prefs.managerAutoUpdates.update(manager)

    }

    private fun sendEvent(event: BundleListViewModel.Event) {
        viewModelScope.launch { bundleListEventsChannel.send(event) }
    }

    fun cancelSourceSelection() = sendEvent(BundleListViewModel.Event.CANCEL)
    fun updateSources() = sendEvent(BundleListViewModel.Event.UPDATE_SELECTED)
    fun deleteSources() = sendEvent(BundleListViewModel.Event.DELETE_SELECTED)
    fun disableSources() = sendEvent(BundleListViewModel.Event.DISABLE_SELECTED)

    private suspend fun <T> withPersistentImportToast(block: suspend () -> T): T =
        app.withRepeatingToast(R.string.import_patch_bundles_in_progress, repeatIntervalMillis = 1_750L, block = block)

    // Code adapted from Morphe, see third-party/NOTICE for more information
    // https://github.com/MorpheApp/morphe-manager/blob/6688aa17ea35b5ab398a3c1922be13626290cbf1/app/src/main/java/app/morphe/manager/ui/viewmodel/HomeViewModel.kt#L201-L226
    fun preparePatchBundleFileImport(fileIntent: PatchBundleFileIntent) {
        patchBundleFileManifestJob?.cancel()
        pendingPatchBundleFileImport = PatchBundleFileImportState(fileIntent)
        patchBundleFileManifestJob = viewModelScope.launch {
            val manifest = withContext(Dispatchers.IO) {
                PatchBundleFileIntentParser.readManifest(contentResolver, fileIntent.uri)
            }
            if (pendingPatchBundleFileImport?.fileIntent == fileIntent) {
                pendingPatchBundleFileImport = PatchBundleFileImportState(fileIntent, manifest)
            }
        }
    }

    fun confirmPatchBundleFileImport() {
        val fileIntent = pendingPatchBundleFileImport?.fileIntent ?: return
        dismissPatchBundleFileImport()
        createLocalSource(fileIntent.uri)
    }

    fun dismissPatchBundleFileImport() {
        patchBundleFileManifestJob?.cancel()
        patchBundleFileManifestJob = null
        pendingPatchBundleFileImport = null
    }

    @SuppressLint("Recycle")
    fun createLocalSource(patchBundle: Uri) = viewModelScope.launch {
        withContext(NonCancellable) {
            withPersistentImportToast {
                val permissionFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                var persistedPermission = false
                val size = runCatching {
                    contentResolver.openFileDescriptor(patchBundle, "r")?.use { it.statSize.takeIf { sz -> sz > 0 } }
                        ?: contentResolver.query(patchBundle, arrayOf(OpenableColumns.SIZE), null, null, null)
                            ?.use { cursor ->
                                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                                if (index != -1 && cursor.moveToFirst()) cursor.getLong(index) else null
                            }
                }.getOrNull()?.takeIf { it > 0L }
                try {
                    contentResolver.takePersistableUriPermission(patchBundle, permissionFlags)
                    persistedPermission = true
                } catch (_: SecurityException) {
                    // Provider may not support persistable permissions; fall back to transient grant.
                }

                try {
                    val displayName = runCatching {
                        contentResolver.query(patchBundle, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { cursor ->
                                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (index != -1 && cursor.moveToFirst()) cursor.getString(index) else null
                            }
                    }.getOrNull() ?: patchBundle.lastPathSegment
                    val sourceNameHint = if (runCatching { contentResolver.getType(patchBundle) }.getOrNull() ==
                        ReseamBundleFormat.MIME_TYPE
                    ) "bundle.reseam" else displayName
                    patchBundleRepository.createLocal(size, sourceNameHint) {
                        contentResolver.openInputStream(patchBundle)
                            ?: throw FileNotFoundException("Unable to open $patchBundle")
                    }
                } finally {
                    if (persistedPermission) {
                        try {
                            contentResolver.releasePersistableUriPermission(patchBundle, permissionFlags)
                        } catch (_: SecurityException) {
                            // Ignore if provider revoked or already released.
                        }
                    }
                }
            }
        }
    }

    fun createRemoteSource(apiUrl: String, autoUpdate: Boolean, searchUpdate: Boolean) = viewModelScope.launch {
        withContext(NonCancellable) {
            patchBundleRepository.createRemote(
                apiUrl,
                searchUpdate,
                autoUpdate,
                showInAppProgress = true,
            )
        }
    }

    fun setPatchBundleImportAutoUpdate(value: Boolean) =
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                prefs.patchBundleImportAutoUpdate.update(value)
            }
        }

    fun setPatchBundleImportSearchUpdate(value: Boolean) =
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                prefs.patchBundleImportSearchUpdate.update(value)
            }
        }

    fun createLocalSourceFromFile(path: String) = viewModelScope.launch {
        withContext(NonCancellable) {
            withPersistentImportToast {
                val file = File(path)
                val length = file.length().takeIf { it > 0L }
                patchBundleRepository.createLocal(length, file.name) {
                    FileInputStream(file)
                }
            }
        }
    }

    fun startSplitMergeFromPath(inputPath: String) {
        splitMergeCancellationJob?.cancel()
        splitMergeCancellationJob = null
        splitMergePluginJob?.cancel()
        splitMergePluginJob = null
        splitMergePlugin = null
        splitMergeJob?.cancel()
        clearPendingSplitMergeSource()
        val inputFile = File(inputPath)
        setSplitMergeSelectionPreparing(inputFile.name)
        splitMergeJob = viewModelScope.launch {
            try {
                prepareSplitMergeSelection(
                    inputFile = inputFile,
                    inputDisplayName = inputFile.name,
                    openScreen = true
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (updateSplitMergeStateIfCurrent(coroutineContext[Job]) { SplitMergeState() }) {
                    app.toast(e.message ?: app.getString(R.string.merge_split_apk_failed))
                }
            } finally {
                if (splitMergeJob === coroutineContext[Job]) {
                    splitMergeJob = null
                }
            }
        }
    }

    fun startSplitMergeFromUri(
        inputUri: Uri,
        inputDisplayName: String? = null
    ) {
        splitMergeCancellationJob?.cancel()
        splitMergeCancellationJob = null
        splitMergePluginJob?.cancel()
        splitMergePluginJob = null
        splitMergePlugin = null
        splitMergeJob?.cancel()
        clearPendingSplitMergeSource()
        setSplitMergeSelectionPreparing(inputDisplayName)
        splitMergeJob = viewModelScope.launch {
            try {
                val tempInput = copyUriToTempFile(inputUri, inputDisplayName)
                prepareSplitMergeSelection(
                    inputFile = tempInput,
                    inputDisplayName = inputDisplayName ?: "split-input.apks",
                    cleanup = { runCatching { tempInput.delete() } },
                    moveStagedCopy = true,
                    openScreen = true
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (updateSplitMergeStateIfCurrent(coroutineContext[Job]) { SplitMergeState() }) {
                    app.toast(e.message ?: app.getString(R.string.merge_split_apk_failed))
                }
            } finally {
                if (splitMergeJob === coroutineContext[Job]) {
                    splitMergeJob = null
                }
            }
        }
    }

    fun startSplitMergeFromInstalledPackage(packageName: String) {
        splitMergeCancellationJob?.cancel()
        splitMergeCancellationJob = null
        splitMergePluginJob?.cancel()
        splitMergePluginJob = null
        splitMergePlugin = null
        splitMergeJob?.cancel()
        clearPendingSplitMergeSource()
        setSplitMergeSelectionPreparing(packageName)
        splitMergeJob = viewModelScope.launch {
            try {
                val (archiveFile, displayName, cleanup) = withContext(Dispatchers.IO) {
                    val packageInfo = pm.getPackageInfo(packageName)
                        ?: throw IllegalStateException("Installed package not found: $packageName")
                    if (!pm.hasSplitApks(packageInfo)) {
                        throw IOException(app.getString(R.string.merge_split_apk_installed_not_split))
                    }
                    val archiveDir = splitMergeWorkspace.resolve("installed-splits-${System.currentTimeMillis()}")
                        .apply { mkdirs() }
                    try {
                        val archiveFile = archiveDir.resolve("${packageName.replace('.', '_')}.apks")
                        InstalledSplitArchiveBuilder.buildArchive(
                            apkFiles = InstalledSplitArchiveBuilder.collectApkFiles(packageInfo),
                            output = archiveFile
                        )
                        val displayName = pm.run { packageInfo.label() }.ifBlank { packageName }
                        Triple(
                            archiveFile,
                            "$displayName.apks",
                            {
                                runCatching { archiveDir.deleteRecursively() }
                                Unit
                            }
                        )
                    } catch (error: Throwable) {
                        runCatching { archiveDir.deleteRecursively() }
                        throw error
                    }
                }
                prepareSplitMergeSelection(
                    inputFile = archiveFile,
                    inputDisplayName = displayName,
                    cleanup = cleanup,
                    openScreen = true
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (updateSplitMergeStateIfCurrent(coroutineContext[Job]) { SplitMergeState() }) {
                    app.toast(e.message ?: app.getString(R.string.merge_split_apk_failed))
                }
            } finally {
                if (splitMergeJob === coroutineContext[Job]) {
                    splitMergeJob = null
                }
            }
        }
    }

    fun startSplitMergeFromPlugin(
        plugin: LoadedDownloaderPlugin,
        packageName: String,
        version: String?
    ) {
        splitMergeCancellationJob?.cancel()
        splitMergeCancellationJob = null
        splitMergeJob?.cancel()
        splitMergePluginJob?.cancel()
        clearPendingSplitMergeSource()
        splitMergePlugin = plugin
        splitMergePluginJob = viewModelScope.launch {
            val ownerJob = coroutineContext[Job]
            var loadingShown = false
            try {
                val scope = object : GetScope {
                    override val hostPackageName = app.packageName
                    override val pluginPackageName = plugin.packageName
                    override suspend fun requestStartActivity(intent: Intent): Intent? =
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

                val (data, _) = withContext(Dispatchers.IO) {
                    plugin.get(
                        scope,
                        packageName.trim(),
                        version?.trim()?.takeUnless { it.isBlank() }
                    )
                } ?: run {
                    if (splitMergePluginJob === ownerJob) {
                        app.toast(app.getString(R.string.downloader_app_not_found))
                    }
                    return@launch
                }

                val downloadingMessage = app.getString(R.string.merge_split_apk_downloading)
                updateSplitMergeStateForCurrentOwner(ownerJob) {
                    SplitMergeState(
                        preparingSelection = true,
                        inputName = packageName.trim().takeIf { it.isNotBlank() },
                        currentMessage = downloadingMessage,
                        downloadStep = SplitMergeStepState(
                            status = SplitMergeStepStatus.RUNNING,
                            message = downloadingMessage,
                            progressCurrent = 0L,
                            progressTotal = null
                        ),
                        mergeStep = SplitMergeStepState(
                            status = SplitMergeStepStatus.WAITING,
                            message = downloadingMessage
                        )
                    )
                }
                appendSplitMergeLog(downloadingMessage)
                loadingShown = true
                CacheCleanupGuard.withCacheInUse {
                    val downloaded = downloadSplitInputFromPlugin(plugin, data, ownerJob)
                    prepareSplitMergeSelection(
                        inputFile = downloaded,
                        inputDisplayName = downloaded.name,
                        cleanup = { downloaded.delete() },
                        showDownloadStep = false,
                        openScreen = true
                    )
                }
            } catch (e: UserInteractionException.Activity) {
                val stillOwner = if (loadingShown) {
                    updateSplitMergeStateIfCurrent(ownerJob) { current ->
                        current.copy(
                            preparingSelection = false,
                            inProgress = false,
                            completed = false,
                            canSaveAgain = false,
                            showDownloadStep = false,
                            error = e.message ?: app.getString(R.string.merge_split_apk_cancelled),
                            currentMessage = e.message ?: app.getString(R.string.merge_split_apk_cancelled),
                            downloadStep = current.downloadStep.copy(
                                status = SplitMergeStepStatus.FAILED,
                                message = e.message ?: app.getString(R.string.merge_split_apk_cancelled)
                            )
                        )
                    }
                } else {
                    isCurrentSplitMergeOwner(ownerJob)
                }
                if (stillOwner) {
                    app.toast(e.message ?: app.getString(R.string.merge_split_apk_cancelled))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val stillOwner = if (loadingShown) {
                    updateSplitMergeStateIfCurrent(ownerJob) { current ->
                        current.copy(
                            preparingSelection = false,
                            inProgress = false,
                            completed = false,
                            canSaveAgain = false,
                            showDownloadStep = false,
                            error = e.message ?: app.getString(R.string.merge_split_apk_failed),
                            currentMessage = e.message ?: app.getString(R.string.merge_split_apk_failed),
                            downloadStep = current.downloadStep.copy(
                                status = SplitMergeStepStatus.FAILED,
                                message = e.message ?: app.getString(R.string.merge_split_apk_failed)
                            )
                        )
                    }
                } else {
                    isCurrentSplitMergeOwner(ownerJob)
                }
                if (stillOwner) {
                    app.toast(
                        app.getString(
                            R.string.downloader_error,
                            e.message ?: e::class.simpleName ?: "Unknown error"
                        )
                    )
                }
            } finally {
                if (splitMergePluginJob === ownerJob) {
                    if (!splitMergeStateFlow.value.inProgress) {
                        clearSplitMergeNotification()
                    }
                    splitMergePlugin = null
                    splitMergePluginJob = null
                }
            }
        }
    }

    fun handlePluginActivityResult(result: ActivityResult) {
        launchedActivity?.complete(result)
    }

    fun confirmSplitMergeSelection(
        includedModules: Set<String>,
        stripNativeLibs: Boolean
    ) {
        val pendingSource = pendingSplitMergeSource ?: return
        val excludedModules = splitMergeStateFlow.value.selection
            ?.modules
            ?.map { it.name }
            ?.filterNot { it in includedModules }
            ?.toSet()
            .orEmpty()
        pendingSplitMergeSource = null
        splitMergeJob?.cancel()
        val mergeJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            runSplitMerge(
                inputFile = pendingSource.inputFile,
                inputDisplayName = pendingSource.inputDisplayName,
                sourceCleanup = pendingSource.cleanup,
                showDownloadStep = pendingSource.showDownloadStep,
                includedModules = includedModules,
                stripNativeLibs = stripNativeLibs,
                excludedModules = excludedModules,
                pendingCacheUseToken = pendingSource.cacheUseToken
            )
        }
        splitMergeJob = mergeJob
        mergeJob.start()
    }

    private fun clearPendingSplitMergeSource() {
        val pendingSource = pendingSplitMergeSource ?: return
        pendingSplitMergeSource = null
        runCatching { pendingSource.cleanup() }
        runCatching { pendingSource.cacheUseToken?.close() }
    }

    private fun newSplitMergeRunWorkspace(): File =
        splitMergeWorkspace.resolve("run-${System.currentTimeMillis()}").apply { mkdirs() }

    private fun cleanupSplitMergeRunWorkspace(workspace: File?) {
        val target = workspace ?: return
        runCatching { target.deleteRecursively() }
    }

    private fun cleanupCachedMergedApk(file: File?) {
        val target = file ?: return
        runCatching { target.delete() }
        val parent = target.parentFile
        if (parent?.parentFile == splitMergeWorkspace && parent.name.startsWith("run-")) {
            runCatching { parent.deleteRecursively() }
        }
    }

    private fun invalidateCachedSplitMergeOutput() {
        splitMergeInstallJob?.cancel()
        splitMergeInstallJob = null
        splitMergeExternalInstall?.let(installerManager::cleanup)
        splitMergeExternalInstall = null
        cachedMergedApk?.let(::cleanupCachedMergedApk)
        cachedMergedApk = null
    }

    private fun splitMergeRunWorkspaceFor(file: File?): File? {
        val parent = file?.parentFile ?: return null
        return parent.takeIf { it.parentFile == splitMergeWorkspace && it.name.startsWith("run-") }
    }

    private fun cleanupLegacySplitMergeArtifacts(protectedFiles: Set<File> = emptySet()) {
        val protectedDirs = buildSet {
            activeSplitMergeRunWorkspace?.absoluteFile?.let(::add)
            splitMergeRunWorkspaceFor(cachedMergedApk)?.absoluteFile?.let(::add)
        }
        val protectedFilePaths = protectedFiles.mapTo(mutableSetOf()) { file ->
            runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }.toPath()
        }
        fun File.isProtectedFile(): Boolean {
            val path = runCatching { canonicalFile }.getOrElse { absoluteFile }.toPath()
            return path in protectedFilePaths
        }
        runCatching { splitMergeWorkspace.resolve("selected-modules.txt").delete() }
        runCatching { splitMergeWorkspace.resolve("last-merged-unsigned.apk").delete() }
        splitMergeWorkspace.listFiles()
            ?.forEach { entry ->
                when {
                    entry.isDirectory &&
                        (entry.name.startsWith("split-") || entry.name.startsWith("run-")) &&
                        entry.absoluteFile !in protectedDirs ->
                        runCatching { entry.deleteRecursively() }
                    entry.isFile && entry.name.startsWith("plugin-input-") && !entry.isProtectedFile() ->
                        runCatching { entry.delete() }
                }
            }
    }

    private fun isCurrentSplitMergeOwner(ownerJob: Job?): Boolean =
        ownerJob != null &&
            ownerJob.isActive &&
            !splitMergeStateFlow.value.cancellationInProgress &&
            (splitMergeJob === ownerJob || splitMergePluginJob === ownerJob)

    private fun ensureCurrentSplitMergeOwner(ownerJob: Job?) {
        ownerJob?.ensureActive()
        if (!isCurrentSplitMergeOwner(ownerJob)) {
            throw CancellationException(app.getString(R.string.merge_split_apk_cancelled))
        }
    }

    private inline fun updateSplitMergeStateAndNotification(
        update: (SplitMergeState) -> SplitMergeState
    ) = synchronized(splitMergeNotificationLock) {
        splitMergeStateFlow.update(update)
        updateSplitMergeNotificationLocked()
    }

    private inline fun updateSplitMergeStateIfCurrent(
        ownerJob: Job?,
        update: (SplitMergeState) -> SplitMergeState
    ): Boolean = synchronized(splitMergeNotificationLock) {
        if (!isCurrentSplitMergeOwner(ownerJob)) return@synchronized false
        splitMergeStateFlow.update(update)
        updateSplitMergeNotificationLocked()
        true
    }

    private inline fun updateSplitMergeStateForCurrentOwner(
        ownerJob: Job?,
        update: (SplitMergeState) -> SplitMergeState
    ) = synchronized(splitMergeNotificationLock) {
        ensureCurrentSplitMergeOwner(ownerJob)
        splitMergeStateFlow.update(update)
        updateSplitMergeNotificationLocked()
    }

    private fun setSplitMergeSelectionPreparing(inputName: String?) {
        val preparingMessage = app.getString(R.string.merge_split_apk_preparing)
        updateSplitMergeStateAndNotification {
            resetSplitMergeNotificationProgressTracking()
            SplitMergeState(
                preparingSelection = true,
                inputName = inputName,
                currentMessage = preparingMessage,
                mergeStep = SplitMergeStepState(
                    status = SplitMergeStepStatus.WAITING,
                    message = preparingMessage
                )
            )
        }
        appendSplitMergeLog(
            inputName?.takeIf { it.isNotBlank() }?.let { "Selected split archive: $it" }
                ?: "Selected split archive."
        )
        appendSplitMergeLog(preparingMessage)
    }

    private suspend fun prepareSplitMergeSelection(
        inputFile: File,
        inputDisplayName: String,
        cleanup: () -> Unit = {},
        moveStagedCopy: Boolean = false,
        showDownloadStep: Boolean = false,
        openScreen: Boolean
    ) {
        val cacheUseToken = if (inputFile.isInDirectory(app.cacheDir) || inputFile.extension.equals("apk", true)) {
            CacheCleanupGuard.begin()
        } else {
            null
        }
        var wrapperCopy: File? = null
        fun releaseSource() {
            runCatching { wrapperCopy?.delete() }
            cleanup()
        }
        val (source, inspection) = try {
            withContext(Dispatchers.IO) {
                if (!inputFile.exists()) {
                    throw IOException(app.getString(R.string.merge_split_apk_input_missing))
                }
                val input = SplitApkPreparer.prepareLocalInput(
                    source = inputFile,
                    workspace = splitMergeWorkspace,
                    checkCancelled = coroutineContext::ensureActive,
                    moveStagedCopy = moveStagedCopy,
                    readPackage = pm::getPatchInputInfo
                )
                if (input == null || input.standalonePackage != null) {
                    throw IOException(app.getString(R.string.merge_split_apk_input_invalid))
                }
                // Record ownership before cancellation can discard the IO result.
                if (input.file != inputFile) wrapperCopy = input.file
                input.file to SplitApkPreparer.inspect(input.file)
            }
        } catch (error: Throwable) {
            runCatching { releaseSource() }
            runCatching { cacheUseToken?.close() }
            throw error
        }
        val defaultSelection = try {
            ensureCurrentSplitMergeOwner(coroutineContext[Job])
            cleanupLegacySplitMergeArtifacts(protectedFiles = setOf(inputFile, source))
            resolveDefaultSplitSelection(inspection)
        } catch (error: Throwable) {
            runCatching { releaseSource() }
            runCatching { cacheUseToken?.close() }
            throw error
        }
        clearPendingSplitMergeSource()
        val pendingSource = PendingSplitMergeSource(
            inputFile = source,
            inputDisplayName = inputDisplayName,
            showDownloadStep = showDownloadStep,
            cleanup = ::releaseSource,
            cacheUseToken = cacheUseToken
        )
        pendingSplitMergeSource = pendingSource

        try {
            val appDisplay = try {
                SplitArchiveDisplayResolver.resolve(
                    source, splitMergeWorkspace, app, pm, includeIcon = false
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            updateSplitMergeStateForCurrentOwner(coroutineContext[Job]) { current ->
                SplitMergeState(
                    inProgress = false,
                    showDownloadStep = showDownloadStep,
                    downloadStep = if (showDownloadStep) {
                        current.downloadStep.copy(
                            status = SplitMergeStepStatus.COMPLETED,
                            message = app.getString(R.string.merge_split_apk_downloaded)
                        )
                    } else {
                        SplitMergeStepState()
                    },
                    mergeStep = SplitMergeStepState(
                        status = SplitMergeStepStatus.WAITING,
                        message = app.getString(R.string.merge_split_apk_selection_ready)
                    ),
                    writeStep = SplitMergeStepState(),
                    signStep = SplitMergeStepState(),
                    outputName = defaultMergedOutputName(inputDisplayName),
                    currentMessage = app.getString(R.string.merge_split_apk_selection_ready),
                    inputName = inputDisplayName,
                    selection = inspection,
                    selectionIncludedModules = defaultSelection.includedModules,
                    selectionStripNativeLibs = defaultSelection.excludeExtraNativeLibs,
                    selectionPresetKey = defaultSelection.presetKey,
                    sessionInfo = SplitMergeSessionInfo(
                        appName = appDisplay?.label?.takeIf(String::isNotBlank),
                        packageName = appDisplay?.packageInfo?.packageName?.takeIf(String::isNotBlank)
                    )
                )
            }
            appendSplitMergeLog(app.getString(R.string.merge_split_apk_selection_ready))
            if (openScreen) {
                ensureCurrentSplitMergeOwner(coroutineContext[Job])
                openSplitMergeScreenChannel.send(Unit)
            }
        } catch (error: Throwable) {
            if (pendingSplitMergeSource === pendingSource) {
                clearPendingSplitMergeSource()
            }
            throw error
        }
    }

    fun rememberSplitMergeFilterState(
        presetKey: String?,
        excludeUnusedLanguages: Boolean,
        excludeExtraDensities: Boolean,
        excludeExtraNativeLibs: Boolean
    ) {
        viewModelScope.launch {
            prefs.edit {
                prefs.splitMergeSelectionPreset.value = normalizeSplitMergePresetKey(presetKey)
                prefs.splitMergeExcludeUnusedLanguages.value = excludeUnusedLanguages
                prefs.splitMergeExcludeExtraDensities.value = excludeExtraDensities
                prefs.splitMergeExcludeExtraNativeLibs.value = excludeExtraNativeLibs
            }
        }
    }

    fun rememberSplitMergeSelectionPreset(
        presetKey: String,
        excludeUnusedLanguages: Boolean = false,
        excludeExtraDensities: Boolean = false,
        excludeExtraNativeLibs: Boolean = false
    ) = rememberSplitMergeFilterState(
        presetKey = presetKey,
        excludeUnusedLanguages = excludeUnusedLanguages,
        excludeExtraDensities = excludeExtraDensities,
        excludeExtraNativeLibs = excludeExtraNativeLibs
    )

    fun rememberSplitMergeCleanupFilters(
        excludeUnusedLanguages: Boolean,
        excludeExtraDensities: Boolean,
        excludeExtraNativeLibs: Boolean
    ) {
        viewModelScope.launch {
            prefs.edit {
                val storedPreset = normalizeSplitMergePresetKey(prefs.splitMergeSelectionPreset.value)
                prefs.splitMergeSelectionPreset.value = storedPreset
                prefs.splitMergeExcludeUnusedLanguages.value = excludeUnusedLanguages
                prefs.splitMergeExcludeExtraDensities.value = excludeExtraDensities
                prefs.splitMergeExcludeExtraNativeLibs.value = excludeExtraNativeLibs
            }
        }
    }

    private fun resolveDefaultSplitSelection(
        inspection: SplitApkPreparer.SplitArchiveInspection
    ): SplitMergeDefaultSelection {
        val storedPresetKey = prefs.splitMergeSelectionPreset.getBlocking()
        val presetKey = normalizeSplitMergePresetKey(storedPresetKey)
        val legacyLanguagesPreset = storedPresetKey == "languages"
        val legacyDensityPreset = storedPresetKey == "density"
        val allModules = inspection.modules.mapTo(linkedSetOf()) { it.name }
        val requiredModules = buildSet {
            inspection.baseModuleName?.let(::add)
            if (isEmpty()) {
                inspection.modules.firstOrNull()?.name?.let(::add)
            }
        }
        val languageModules = inspection.modules
            .filter { it.kind == SplitApkPreparer.SplitArchiveModuleKind.LANGUAGE }
            .mapTo(linkedSetOf()) { it.name }
        val densityModules = inspection.modules
            .filter { it.kind == SplitApkPreparer.SplitArchiveModuleKind.DENSITY }
            .mapTo(linkedSetOf()) { it.name }
        val abiModules = inspection.modules
            .filter { it.kind == SplitApkPreparer.SplitArchiveModuleKind.ABI }
            .mapTo(linkedSetOf()) { it.name }
        val optionalLanguageModules = languageModules - requiredModules
        val optionalDensityModules = densityModules - requiredModules
        val optionalAbiModules = abiModules - requiredModules
        val trimmedLanguageModules = inspection.languageTrimmedModules intersect optionalLanguageModules
        val trimmedDensityModules = inspection.densityTrimmedModules intersect optionalDensityModules
        val trimmedAbiModules = inspection.abiTrimmedModules intersect optionalAbiModules
        val storedExcludeUnusedLanguages = prefs.splitMergeExcludeUnusedLanguages.getBlocking()
        val storedExcludeExtraDensities = prefs.splitMergeExcludeExtraDensities.getBlocking()
        val excludeUnusedLanguages = storedExcludeUnusedLanguages || legacyLanguagesPreset
        val excludeExtraDensities = storedExcludeExtraDensities || legacyDensityPreset
        val excludeExtraNativeLibs = prefs.splitMergeExcludeExtraNativeLibs.getBlocking()
        if (
            storedPresetKey != presetKey ||
            legacyLanguagesPreset ||
            legacyDensityPreset
        ) {
            viewModelScope.launch {
                prefs.edit {
                    prefs.splitMergeSelectionPreset.value = presetKey
                    prefs.splitMergeExcludeUnusedLanguages.value = excludeUnusedLanguages
                    prefs.splitMergeExcludeExtraDensities.value = excludeExtraDensities
                    prefs.splitMergeExcludeExtraNativeLibs.value = excludeExtraNativeLibs
                }
            }
        }
        val baseModules = if (presetKey == "none") requiredModules else allModules
        var modules = baseModules
        if (excludeUnusedLanguages) {
            modules = (modules - optionalLanguageModules) + trimmedLanguageModules
        }
        if (excludeExtraDensities) {
            modules = (modules - optionalDensityModules) + trimmedDensityModules
        }
        if (excludeExtraNativeLibs) {
            modules = (modules - optionalAbiModules) + trimmedAbiModules
        }
        modules = (modules + requiredModules)
            .takeIf { it.isNotEmpty() }
            ?: requiredModules.ifEmpty { allModules }
        return SplitMergeDefaultSelection(
            includedModules = modules,
            excludeExtraNativeLibs = excludeExtraNativeLibs,
            presetKey = presetKey
        )
    }

    fun saveLastMergedToPath(outputPath: String) = viewModelScope.launch {
        val current = splitMergeStateFlow.value
        if (current.savingOutput || current.installing) return@launch
        val merged = cachedMergedApk
        if (merged == null || !merged.exists()) {
            reportMissingSplitMergeOutput()
            return@launch
        }
        val outputFile = File(outputPath)
        updateSplitMergeExporting(true)
        runCatching {
            withContext(Dispatchers.IO) {
                outputFile.parentFile?.mkdirs()
                merged.copyTo(outputFile, overwrite = true)
            }
        }.onSuccess {
            completeSplitMergeExport(outputFile.name)
        }.onFailure(::failSplitMergeExport)
    }

    fun saveLastMergedToUri(
        outputUri: Uri,
        outputDisplayName: String? = null
    ) = viewModelScope.launch {
        val current = splitMergeStateFlow.value
        if (current.savingOutput || current.installing) return@launch
        val merged = cachedMergedApk
        if (merged == null || !merged.exists()) {
            reportMissingSplitMergeOutput()
            return@launch
        }
        updateSplitMergeExporting(true)
        runCatching {
            saveFileToUri(merged, outputUri)
        }.onSuccess {
            completeSplitMergeExport(outputDisplayName ?: merged.name)
        }.onFailure(::failSplitMergeExport)
    }

    fun splitMergeInstallerOptions(): List<InstallerManager.Entry> {
        val output = cachedMergedApk
        val entries = if (output?.exists() == true) {
            installerManager.listEntriesForFile(
                target = InstallerManager.InstallTarget.PATCHER,
                includeNone = false,
                sourceFile = output
            )
        } else {
            installerManager.listEntries(
                InstallerManager.InstallTarget.PATCHER,
                includeNone = false
            )
        }
        return entries.filterNot { it.token == InstallerManager.Token.AutoSaved }
    }

    fun openSplitMergeShizukuApp(): Boolean = installerManager.openShizukuApp()

    fun installLastMerged(installerToken: InstallerManager.Token? = null) {
        val current = splitMergeStateFlow.value
        if (current.inProgress || current.savingOutput || current.installing) return
        val merged = cachedMergedApk
        if (merged == null || !merged.exists()) {
            reportMissingSplitMergeOutput()
            return
        }

        splitMergeInstallJob?.cancel()
        splitMergeExternalInstall?.let(installerManager::cleanup)
        splitMergeExternalInstall = null
        splitMergeInstallJob = viewModelScope.launch {
            val ownerJob = coroutineContext[Job]
            val cacheUseToken = CacheCleanupGuard.begin()
            var progressToast: Toast? = null
            var progressToastJob: Job? = null
            fun stopProgressToasts() {
                progressToastJob?.cancel()
                progressToastJob = null
                progressToast?.cancel()
                progressToast = null
            }
            try {
                val installingMessage = app.getString(R.string.installing_merged_app)
                splitMergeStateFlow.update {
                    it.copy(
                        installing = true,
                        installStatus = installingMessage,
                        installedPackageName = null,
                        error = null
                    )
                }
                appendSplitMergeLog(installingMessage)
                progressToastJob = launch {
                    try {
                        while (isActive) {
                            progressToast?.cancel()
                            progressToast = app.showInstallProgressToast(installingMessage)
                            delay(SPLIT_MERGE_INSTALL_TOAST_INTERVAL_MS)
                        }
                    } finally {
                        progressToast?.cancel()
                        progressToast = null
                    }
                }

                val packageInfo = withContext(Dispatchers.IO) { pm.getPackageInfo(merged) }
                    ?: throw IOException(app.getString(R.string.failed_to_load_apk))
                val packageName = packageInfo.packageName
                val label = with(pm) { packageInfo.label() }
                val plan = installerToken?.let { token ->
                    require(
                        token != InstallerManager.Token.AutoSaved
                    ) {
                        app.getString(R.string.installer_status_not_supported)
                    }
                    installerManager.resolvePlanForToken(
                        token = token,
                        target = InstallerManager.InstallTarget.PATCHER,
                        sourceFile = merged,
                        expectedPackage = packageName,
                        sourceLabel = label
                    ) ?: throw IOException(
                        app.getString(R.string.installer_status_not_supported)
                    )
                } ?: resolveConfiguredSplitMergeInstallerPlan(
                    output = merged,
                    packageName = packageName,
                    label = label
                )
                appendSplitMergeLog("Installer plan: ${plan::class.java.simpleName}")

                val installed = when (plan) {
                    is InstallerManager.InstallPlan.Internal ->
                        installMergedApkInternally(merged, packageName, label)
                    is InstallerManager.InstallPlan.Mount ->
                        throw IOException(app.getString(R.string.installer_status_not_supported))
                    // Code adapted from Morphe, see third-party/NOTICE for more information
                    // https://github.com/MorpheApp/morphe-manager/commit/7e24461c1454b712da4df21440db6f417c94ce58
                    is InstallerManager.InstallPlan.RootPlayStore -> {
                        installAsPlayStoreWithMountRollback(
                            rootInstaller = rootInstaller,
                            rootMountCoordinator = rootMountCoordinator,
                            apkFile = merged,
                            packageName = packageName,
                            userId = android.os.Process.myUid() / 100_000
                        )
                        true
                    }
                    is InstallerManager.InstallPlan.Shizuku -> {
                        val result = shizukuInstaller.install(
                            merged,
                            packageName,
                            plan.installerPackageNameOverride
                        )
                        if (result.status != AndroidPackageInstaller.STATUS_SUCCESS) {
                            throw IOException(
                                result.message ?: app.getString(R.string.split_installer_failed)
                            )
                        }
                        true
                    }
                    is InstallerManager.InstallPlan.External -> {
                        splitMergeExternalInstall = plan
                        launchAndMonitorSplitMergeExternalInstall(plan)
                    }
                }
                stopProgressToasts()
                if (installed) {
                    completeSplitMergeInstall(packageName)
                } else {
                    splitMergeStateFlow.update { it.copy(installStatus = null) }
                    appendSplitMergeLog(
                        app.getString(R.string.installation_cancelled_dialog_title)
                    )
                }
            } catch (_: CancellationException) {
                splitMergeStateFlow.update { it.copy(installStatus = null) }
                appendSplitMergeLog(app.getString(R.string.installation_cancelled_dialog_title))
            } catch (error: Throwable) {
                if (ownerJob?.isCancelled == true) {
                    splitMergeStateFlow.update { it.copy(installStatus = null) }
                } else {
                    stopProgressToasts()
                    failSplitMergeInstall(error)
                }
            } finally {
                stopProgressToasts()
                splitMergeExternalInstall?.let(installerManager::cleanup)
                splitMergeExternalInstall = null
                splitMergeStateFlow.update { it.copy(installing = false) }
                runCatching { cacheUseToken.close() }
                if (splitMergeInstallJob === ownerJob) {
                    splitMergeInstallJob = null
                }
            }
        }
    }

    fun cancelSplitMergeInstall() {
        splitMergeInstallJob?.cancel()
    }

    fun dismissSplitMergeInstallSuccess() {
        splitMergeStateFlow.update { it.copy(installedPackageName = null) }
    }

    fun clearSplitMergeState() {
        splitMergeCancellationJob?.cancel()
        splitMergeCancellationJob = null
        splitMergeJob?.cancel()
        splitMergeJob = null
        splitMergePluginJob?.cancel()
        splitMergePluginJob = null
        splitMergeInstallJob?.cancel()
        splitMergeInstallJob = null
        splitMergeExternalInstall?.let(installerManager::cleanup)
        splitMergeExternalInstall = null
        splitMergePlugin = null
        clearPendingSplitMergeSource()
        cleanupSplitMergeRunWorkspace(activeSplitMergeRunWorkspace)
        activeSplitMergeRunWorkspace = null
        invalidateCachedSplitMergeOutput()
        cleanupLegacySplitMergeArtifacts()
        resetSplitMergeStateAndNotification()
    }

    fun cancelSplitMerge() {
        if (splitMergeCancellationJob?.isActive == true) return

        val job = splitMergeJob
        val pluginJob = splitMergePluginJob
        if (job?.isActive != true && pluginJob?.isActive != true) {
            val cancellationAccepted = synchronized(splitMergeNotificationLock) {
                val current = splitMergeStateFlow.value
                if (!isSplitMergeCancellableState(current)) return@synchronized false
                splitMergeStateFlow.update(::cancelledSplitMergeState)
                updateSplitMergeNotificationLocked()
                true
            }
            if (!cancellationAccepted) return

            clearPendingSplitMergeSource()
            cleanupSplitMergeRunWorkspace(activeSplitMergeRunWorkspace)
            activeSplitMergeRunWorkspace = null
            cleanupLegacySplitMergeArtifacts()
            splitMergePlugin = null
            appendSplitMergeLog(app.getString(R.string.merge_split_apk_cancelled))
            return
        }
        val isPluginDownloadLoading = synchronized(splitMergeNotificationLock) {
            val current = splitMergeStateFlow.value
            pluginJob?.isActive == true &&
                job?.isActive != true &&
                current.preparingSelection &&
                current.downloadStep.status == SplitMergeStepStatus.RUNNING
        }
        if (isPluginDownloadLoading) {
            val cancelException = CancellationException(app.getString(R.string.merge_split_apk_cancelled))
            pluginJob?.cancel(cancelException)
            if (splitMergePluginJob === pluginJob) {
                splitMergePluginJob = null
            }
            splitMergePlugin = null
            clearPendingSplitMergeSource()
            cleanupLegacySplitMergeArtifacts()
            updateSplitMergeStateAndNotification(::cancelledSplitMergeState)
            appendSplitMergeLog(app.getString(R.string.merge_split_apk_cancelled))
            return
        }

        val stoppingMessage = app.getString(R.string.merge_split_apk_stopping)
        val cancellationAccepted = synchronized(splitMergeNotificationLock) {
            val current = splitMergeStateFlow.value
            if (!isSplitMergeCancellableState(current)) return@synchronized false
            splitMergeStateFlow.update {
                current.copy(
                    cancellationInProgress = true,
                    currentMessage = stoppingMessage,
                    error = null,
                    downloadStep = current.downloadStep.copy(
                        message = if (current.downloadStep.status == SplitMergeStepStatus.RUNNING) {
                            stoppingMessage
                        } else {
                            current.downloadStep.message
                        }
                    ),
                    mergeStep = current.mergeStep.copy(
                        message = if (current.mergeStep.status == SplitMergeStepStatus.RUNNING) {
                            stoppingMessage
                        } else {
                            current.mergeStep.message
                        }
                    ),
                    writeStep = current.writeStep.copy(
                        message = if (current.writeStep.status == SplitMergeStepStatus.RUNNING) {
                            stoppingMessage
                        } else {
                            current.writeStep.message
                        }
                    ),
                    signStep = current.signStep.copy(
                        message = if (current.signStep.status == SplitMergeStepStatus.RUNNING) {
                            stoppingMessage
                        } else {
                            current.signStep.message
                        }
                    )
                )
            }
            updateSplitMergeNotificationLocked()
            true
        }
        if (!cancellationAccepted) return

        splitMergeRuntime.cancelActiveExecution()
        val cancellationJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val ownerJob = coroutineContext[Job]
            try {
                val cancelException = CancellationException(app.getString(R.string.merge_split_apk_cancelled))
                if (job?.isActive == true) {
                    job.cancel(cancelException)
                    runCatching { job.join() }
                }
                if (pluginJob?.isActive == true) {
                    pluginJob.cancel(cancelException)
                    runCatching { pluginJob.join() }
                }
            } finally {
                if (splitMergeCancellationJob !== ownerJob) return@launch
                if (splitMergeJob === job) {
                    splitMergeJob = null
                }
                if (splitMergePluginJob === pluginJob) {
                    splitMergePluginJob = null
                }
                if (splitMergePluginJob == null) {
                    splitMergePlugin = null
                }
                clearPendingSplitMergeSource()
                cleanupSplitMergeRunWorkspace(activeSplitMergeRunWorkspace)
                activeSplitMergeRunWorkspace = null
                cleanupLegacySplitMergeArtifacts()
                updateSplitMergeStateAndNotification(::cancelledSplitMergeState)
                appendSplitMergeLog(app.getString(R.string.merge_split_apk_cancelled))
                splitMergeCancellationJob = null
            }
        }
        splitMergeCancellationJob = cancellationJob
        cancellationJob.start()
    }

    private fun isSplitMergeCancellableState(state: SplitMergeState): Boolean =
        state.inProgress ||
            state.preparingSelection ||
            state.downloadStep.status == SplitMergeStepStatus.RUNNING

    private fun cancelledSplitMergeState(previous: SplitMergeState): SplitMergeState {
        val cancelledMessage = app.getString(R.string.merge_split_apk_cancelled)
        return previous.copy(
            sessionInfo = previous.sessionInfo.finished(SystemClock.elapsedRealtime()),
            preparingSelection = false,
            inProgress = false,
            completed = false,
            canSaveAgain = false,
            outputName = null,
            currentMessage = cancelledMessage,
            error = cancelledMessage,
            selection = null,
            selectionIncludedModules = emptySet(),
            selectionStripNativeLibs = false,
            cancellationInProgress = false,
            savingOutput = false,
            installing = false,
            installStatus = null,
            downloadStep = previous.downloadStep.copy(
                status = if (previous.downloadStep.status == SplitMergeStepStatus.RUNNING) {
                    SplitMergeStepStatus.FAILED
                } else {
                    previous.downloadStep.status
                },
                message = if (previous.downloadStep.status == SplitMergeStepStatus.RUNNING) {
                    cancelledMessage
                } else {
                    previous.downloadStep.message
                }
            ),
            mergeStep = previous.mergeStep.copy(
                status = SplitMergeStepStatus.FAILED,
                message = cancelledMessage
            ),
            signStep = previous.signStep.copy(
                status = if (previous.signStep.status == SplitMergeStepStatus.RUNNING) {
                    SplitMergeStepStatus.FAILED
                } else {
                    previous.signStep.status
                },
                message = if (previous.signStep.status == SplitMergeStepStatus.RUNNING) {
                    cancelledMessage
                } else {
                    previous.signStep.message
                }
            ),
            writeStep = previous.writeStep.copy(
                status = if (previous.writeStep.status == SplitMergeStepStatus.RUNNING) {
                    SplitMergeStepStatus.FAILED
                } else {
                    previous.writeStep.status
                },
                message = if (previous.writeStep.status == SplitMergeStepStatus.RUNNING) {
                    cancelledMessage
                } else {
                    previous.writeStep.message
                }
            )
        )
    }

    private suspend fun runSplitMerge(
        inputFile: File,
        inputDisplayName: String,
        sourceCleanup: () -> Unit = {},
        showDownloadStep: Boolean = false,
        includedModules: Set<String>? = null,
        stripNativeLibs: Boolean = false,
        excludedModules: Set<String> = emptySet(),
        pendingCacheUseToken: AutoCloseable? = null
    ) {
        val ownerJob = coroutineContext[Job]
        val skipSigning = prefs.skipSplitMergeSigning.getBlocking()
        val runCacheUseToken = CacheCleanupGuard.begin()
        val runWorkspace = newSplitMergeRunWorkspace()
        var keepRunWorkspace = false
        // Code adapted from Morphe, see third-party/NOTICE for more information
        // https://github.com/MorpheApp/morphe-manager/blob/a2c3d31bd7ab42e6bc4b9dd528ed856fc72fb948/app/src/main/java/app/morphe/manager/patcher/runtime/ProcessRuntime.kt
        activeSplitMergeRunWorkspace = runWorkspace
        invalidateCachedSplitMergeOutput()
        runCatching {
            updateSplitMergeStateForCurrentOwner(ownerJob) { current ->
                resetSplitMergeNotificationProgressTracking()
                val currentDownloadStep = current.downloadStep
                SplitMergeState(
                    inProgress = true,
                    showDownloadStep = showDownloadStep,
                    downloadStep = if (showDownloadStep) {
                        currentDownloadStep.copy(
                            status = if (currentDownloadStep.status == SplitMergeStepStatus.COMPLETED) {
                                SplitMergeStepStatus.COMPLETED
                            } else {
                                SplitMergeStepStatus.WAITING
                            },
                            message = if (currentDownloadStep.status == SplitMergeStepStatus.COMPLETED) {
                                currentDownloadStep.message ?: app.getString(R.string.merge_split_apk_downloaded)
                            } else {
                                null
                            }
                        )
                    } else {
                        SplitMergeStepState()
                    },
                    mergeStep = SplitMergeStepState(
                        status = SplitMergeStepStatus.RUNNING,
                        message = app.getString(R.string.merge_split_apk_preparing)
                    ),
                    writeStep = SplitMergeStepState(
                        status = SplitMergeStepStatus.WAITING,
                        message = null
                    ),
                    signStep = SplitMergeStepState(
                        status = SplitMergeStepStatus.WAITING,
                        message = null
                    ),
                    outputName = defaultMergedOutputName(inputDisplayName),
                    currentMessage = app.getString(R.string.merge_split_apk_preparing),
                    inputName = inputDisplayName,
                    selection = null,
                    logEntries = current.logEntries,
                    selectionIncludedModules = includedModules.orEmpty(),
                    selectionStripNativeLibs = stripNativeLibs,
                    excludedModules = excludedModules,
                    memoryUsageSamples = emptyList(),
                    sessionInfo = SplitMergeSessionInfo(
                        inputApkSizeBytes = inputFile.length(),
                        arscLibVersion = runCatching { ARSCLib.getVersion() }
                            .getOrNull()?.takeIf(String::isNotBlank),
                        startedAtElapsedRealtimeMs = SystemClock.elapsedRealtime(),
                            includedSplitCount = current.selection?.modules?.count {
                            includedModules == null || it.name in includedModules
                        },
                        totalSplitCount = current.selection?.modules?.size,
                        appName = current.sessionInfo.appName,
                        packageName = current.sessionInfo.packageName
                    )
                )
            }
            appendSplitMergeLog("Starting split merge: $inputDisplayName")
            appendSplitMergeLog(app.getString(R.string.merge_split_apk_preparing))

            withContext(Dispatchers.IO) {
                if (!inputFile.exists()) {
                    throw IOException(app.getString(R.string.merge_split_apk_input_missing))
                }
                if (!SplitApkPreparer.isSplitArchive(inputFile)) {
                    throw IOException(app.getString(R.string.merge_split_apk_input_invalid))
                }

                val unsignedCopy = splitMergeRuntime.execute(
                    inputFile = inputFile,
                    workspace = runWorkspace,
                    stripNativeLibs = stripNativeLibs,
                    skipUnneededSplits = false,
                    includedModules = includedModules,
                    // Standalone APK installs can extract compressed libraries; patcher inputs keep their policy.
                    compressNativeLibraries = true,
                    onProgress = { message ->
                        appendSplitMergeLogIfCurrent(ownerJob, message)
                        updateSplitMergeStateIfCurrent(ownerJob) { current ->
                            if (isSplitMergeWriteProgressMessage(message)) {
                                current.copy(
                                    currentMessage = message,
                                    mergeStep = current.mergeStep.copy(
                                        status = SplitMergeStepStatus.COMPLETED,
                                        message = app.getString(R.string.merge_split_apk_merged)
                                    ),
                                    writeStep = current.writeStep.copy(
                                        status = SplitMergeStepStatus.RUNNING,
                                        message = message
                                    )
                                )
                            } else {
                                current.copy(
                                    currentMessage = message,
                                    mergeStep = current.mergeStep.copy(
                                        status = SplitMergeStepStatus.RUNNING,
                                        message = message
                                    )
                                )
                            }
                        }
                    },
                    onSubSteps = { subSteps ->
                        updateSplitMergeStateIfCurrent(ownerJob) { current ->
                            current.copy(mergeSubSteps = subSteps)
                        }
                    },
                    onLog = { message ->
                        appendSplitMergeLogIfCurrent(ownerJob, message)
                        if (message.startsWith("Runtime mode:")) {
                            val runtime = when {
                                message.contains("JVM") -> "JVM"
                                message.contains("ART") -> "ART"
                                else -> null
                            }
                            updateSplitMergeStateIfCurrent(ownerJob) { current ->
                                current.copy(sessionInfo = current.sessionInfo.copy(runtimeName = runtime))
                            }
                        }
                    },
                    onMemoryUsage = { sample ->
                        recordSplitMergeMemoryUsage(
                            ownerJob = ownerJob,
                            sample = sample
                        )
                    }
                )

                updateSplitMergeStateForCurrentOwner(ownerJob) { current ->
                    current.copy(
                        mergeStep = current.mergeStep.copy(
                            status = SplitMergeStepStatus.COMPLETED,
                            message = app.getString(R.string.merge_split_apk_merged)
                        ),
                        writeStep = current.writeStep.copy(
                            status = SplitMergeStepStatus.COMPLETED,
                            message = app.getString(R.string.merge_split_apk_written)
                        ),
                        currentMessage = app.getString(R.string.merge_split_apk_written)
                    )
                }
                appendSplitMergeLogIfCurrent(ownerJob, app.getString(R.string.merge_split_apk_merged))
                appendSplitMergeLogIfCurrent(ownerJob, app.getString(R.string.merge_split_apk_written))

                val mergedCopy = runWorkspace.resolve("last-merged.apk")
                mergedCopy.parentFile?.mkdirs()
                val signingCompletionMessage = app.getString(
                    if (skipSigning) {
                        R.string.merge_split_apk_signing_skipped
                    } else {
                        R.string.merge_split_apk_signed
                    }
                )

                ensureCurrentSplitMergeOwner(ownerJob)
                if (skipSigning) {
                    unsignedCopy.copyTo(mergedCopy, overwrite = true)
                } else {
                    updateSplitMergeStateForCurrentOwner(ownerJob) { current ->
                        current.copy(
                            currentMessage = app.getString(R.string.merge_split_apk_signing),
                            signStep = current.signStep.copy(
                                status = SplitMergeStepStatus.RUNNING,
                                message = app.getString(R.string.merge_split_apk_signing)
                            )
                        )
                    }
                    appendSplitMergeLogIfCurrent(ownerJob, app.getString(R.string.merge_split_apk_signing))
                    keystoreManager.sign(unsignedCopy, mergedCopy)
                }
                runCatching { unsignedCopy.delete() }

                val mergedOutputName = resolveMergedOutputName(
                    mergedApk = mergedCopy,
                    fallbackSourceName = inputDisplayName
                )

                synchronized(splitMergeNotificationLock) {
                    ensureCurrentSplitMergeOwner(ownerJob)
                    cachedMergedApk?.let(::cleanupCachedMergedApk)
                    cachedMergedApk = mergedCopy
                    keepRunWorkspace = true
                    splitMergeStateFlow.update { current ->
                        current.copy(
                            inProgress = false,
                            completed = true,
                            canSaveAgain = true,
                            error = null,
                            outputName = mergedOutputName,
                            sessionInfo = current.sessionInfo
                                .finished(SystemClock.elapsedRealtime())
                                .copy(outputApkSizeBytes = mergedCopy.length()),
                            mergeStep = current.mergeStep.copy(
                                status = SplitMergeStepStatus.COMPLETED,
                                message = app.getString(R.string.merge_split_apk_merged)
                            ),
                            signStep = current.signStep.copy(
                                status = SplitMergeStepStatus.COMPLETED,
                                message = signingCompletionMessage
                            ),
                            writeStep = current.writeStep.copy(
                                status = SplitMergeStepStatus.COMPLETED,
                                message = app.getString(R.string.merge_split_apk_written)
                            ),
                            currentMessage = signingCompletionMessage
                        )
                    }
                    updateSplitMergeNotificationLocked()
                }
                appendSplitMergeLogIfCurrent(ownerJob, signingCompletionMessage)
            }
        }.onFailure { error ->
            if (error is CancellationException) {
                return@onFailure
            }
            val resolvedErrorMessage = error.message ?: app.getString(R.string.merge_split_apk_failed)

            val failureRecorded = updateSplitMergeStateIfCurrent(ownerJob) { current ->
                current.copy(
                    inProgress = false,
                    completed = false,
                    canSaveAgain = cachedMergedApk?.exists() == true,
                    error = resolvedErrorMessage,
                    sessionInfo = current.sessionInfo.finished(SystemClock.elapsedRealtime()),
                    mergeStep = current.mergeStep.copy(
                        status = if (
                            current.writeStep.status != SplitMergeStepStatus.WAITING ||
                            current.signStep.status != SplitMergeStepStatus.WAITING
                        ) {
                            SplitMergeStepStatus.COMPLETED
                        } else {
                            SplitMergeStepStatus.FAILED
                        },
                        message = if (
                            current.writeStep.status != SplitMergeStepStatus.WAITING ||
                            current.signStep.status != SplitMergeStepStatus.WAITING
                        ) {
                            app.getString(R.string.merge_split_apk_merged)
                        } else {
                            resolvedErrorMessage
                        }
                    ),
                    signStep = current.signStep.copy(
                        status = if (current.signStep.status == SplitMergeStepStatus.RUNNING) {
                            SplitMergeStepStatus.FAILED
                        } else {
                            current.signStep.status
                        },
                        message = if (current.signStep.status == SplitMergeStepStatus.RUNNING) {
                            resolvedErrorMessage
                        } else {
                            current.signStep.message
                        }
                    ),
                    writeStep = current.writeStep.copy(
                        status = if (current.writeStep.status == SplitMergeStepStatus.RUNNING) {
                            SplitMergeStepStatus.FAILED
                        } else {
                            current.writeStep.status
                        },
                        message = if (current.writeStep.status == SplitMergeStepStatus.RUNNING) {
                            resolvedErrorMessage
                        } else {
                            current.writeStep.message
                        }
                    ),
                    downloadStep = current.downloadStep.copy(
                        status = if (current.downloadStep.status == SplitMergeStepStatus.RUNNING) {
                            SplitMergeStepStatus.FAILED
                        } else {
                            current.downloadStep.status
                        }
                    ),
                    currentMessage = resolvedErrorMessage
                )
            }
            if (failureRecorded) {
                appendSplitMergeLogIfCurrent(ownerJob, resolvedErrorMessage)
            }
        }
        runCatching { sourceCleanup() }
        runCatching { pendingCacheUseToken?.close() }
        runCatching { runCacheUseToken.close() }
        if (activeSplitMergeRunWorkspace == runWorkspace) {
            activeSplitMergeRunWorkspace = null
        }
        if (!keepRunWorkspace) {
            cleanupSplitMergeRunWorkspace(runWorkspace)
        }
        if (splitMergeJob === ownerJob) {
            splitMergeJob = null
        }
    }

    private fun recordSplitMergeMemoryUsage(ownerJob: Job?, sample: PatcherMemoryUsage) {
        val normalized = sample.copy(
            usedMb = sample.usedMb.coerceAtLeast(0L),
            maxMb = sample.maxMb.coerceAtLeast(1L),
            requestedMaxMb = sample.requestedMaxMb.coerceAtLeast(1L)
        )
        updateSplitMergeStateIfCurrent(ownerJob) { current ->
            current.copy(
                memoryUsageSamples = current.memoryUsageSamples + normalized,
                sessionInfo = current.sessionInfo.copy(
                    memoryLimitMb = normalized.maxMb.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                )
            )
        }
    }

    private data class SplitMergeNotificationSubStep(
        val title: String,
        val skipped: Boolean
    )

    private fun clearSplitMergeNotification() = synchronized(splitMergeNotificationLock) {
        SplitMergeNotification.clear(app)
    }

    private fun resetSplitMergeStateAndNotification() = synchronized(splitMergeNotificationLock) {
        resetSplitMergeNotificationProgressTracking()
        splitMergeStateFlow.value = SplitMergeState()
        SplitMergeNotification.clear(app)
    }

    private fun updateSplitMergeNotificationLocked() {
        val state = splitMergeStateFlow.value
        val shouldShow = !state.cancellationInProgress &&
            (state.inProgress || state.writeStep.status == SplitMergeStepStatus.RUNNING)
        if (!shouldShow) {
            SplitMergeNotification.clear(app)
            return
        }
        SplitMergeNotification.show(
            context = app,
            contentText = splitMergeNotificationContentText(state),
            progress = splitMergeNotificationProgress(state)
        )
    }

    private fun splitMergeNotificationContentText(state: SplitMergeState): String {
        val (stepText, detailText) = when {
            state.downloadStep.status == SplitMergeStepStatus.RUNNING ->
                app.getString(R.string.merge_split_apk_step_download) to
                    splitMergeNotificationDetail(state.downloadStep.message, state.currentMessage)
            state.mergeStep.status == SplitMergeStepStatus.RUNNING ->
                app.getString(R.string.merge_split_apk_step_merge) to
                    splitMergeNotificationDetail(state.mergeStep.message, state.currentMessage)
            state.writeStep.status == SplitMergeStepStatus.RUNNING ->
                app.getString(R.string.merge_split_apk_step_write) to
                    splitMergeNotificationDetail(state.writeStep.message, state.currentMessage)
            state.signStep.status == SplitMergeStepStatus.RUNNING ->
                app.getString(R.string.merge_split_apk_step_sign) to
                    splitMergeNotificationDetail(state.signStep.message, state.currentMessage)
            else -> null to splitMergeNotificationDetail(state.currentMessage, null)
        }
        return when {
            stepText != null && detailText != null -> "$stepText • $detailText"
            stepText != null -> stepText
            detailText != null -> detailText
            else -> app.getString(R.string.merge_split_notification_text)
        }
    }

    private fun splitMergeNotificationDetail(
        primary: String?,
        fallback: String?
    ): String? = primary
        ?.takeIf { it.isNotBlank() }
        ?: fallback?.takeIf { it.isNotBlank() }

    private fun splitMergeNotificationProgress(
        state: SplitMergeState
    ): SplitMergeNotification.Progress {
        val calculated = (splitMergeNotificationProgressFraction(state) *
            SPLIT_MERGE_NOTIFICATION_PROGRESS_MAX)
            .toInt()
            .coerceIn(0, SPLIT_MERGE_NOTIFICATION_PROGRESS_MAX)
        val current = if (state.inProgress) {
            maxOf(lastSplitMergeNotificationProgress, calculated).also {
                lastSplitMergeNotificationProgress = it
            }
        } else {
            calculated
        }
        return SplitMergeNotification.Progress(
            max = SPLIT_MERGE_NOTIFICATION_PROGRESS_MAX,
            current = current
        )
    }

    private fun splitMergeNotificationProgressFraction(state: SplitMergeState): Float {
        if (
            !state.showDownloadStep &&
            state.mergeStep.status == SplitMergeStepStatus.WAITING &&
            state.writeStep.status == SplitMergeStepStatus.WAITING &&
            state.signStep.status == SplitMergeStepStatus.WAITING
        ) {
            return 0f
        }

        var completedUnits = 0f
        var totalUnits = 0f

        if (state.showDownloadStep) {
            totalUnits += 1f
            completedUnits += state.downloadStep.notificationProgressFraction(
                defaultRunningFraction = 0.2f
            )
        }

        totalUnits += 1f
        completedUnits += splitMergeNotificationMergeFraction(state)

        totalUnits += 1f
        completedUnits += state.writeStep.notificationProgressFraction(defaultRunningFraction = 0.5f)

        totalUnits += 1f
        completedUnits += state.signStep.notificationProgressFraction(defaultRunningFraction = 0.5f)

        return if (totalUnits <= 0f) 0f else (completedUnits / totalUnits).coerceIn(0f, 1f)
    }

    private fun splitMergeNotificationMergeFraction(state: SplitMergeState): Float {
        return when (state.mergeStep.status) {
            SplitMergeStepStatus.WAITING -> 0f
            SplitMergeStepStatus.COMPLETED -> 1f
            SplitMergeStepStatus.RUNNING,
            SplitMergeStepStatus.FAILED -> {
                val entries = splitMergeNotificationSubSteps(state)
                if (entries.isEmpty()) {
                    resetSplitMergeNotificationSubStepIndex()
                    0f
                } else {
                    val matchedIndex = splitMergeNotificationCurrentSubStepIndex(
                        entries,
                        state.currentMessage
                    )
                    val currentIndex = when {
                        matchedIndex >= 0 -> {
                            lastSplitMergeNotificationSubStepIndex = matchedIndex
                            matchedIndex
                        }
                        lastSplitMergeNotificationSubStepIndex in entries.indices ->
                            lastSplitMergeNotificationSubStepIndex
                        else -> -1
                    }
                    val completedEntries = entries
                        .take(currentIndex.coerceAtLeast(0))
                        .count { !it.skipped }
                        .toFloat()
                    val currentEntryRunning = currentIndex in entries.indices &&
                        !entries[currentIndex].skipped &&
                        state.mergeStep.status == SplitMergeStepStatus.RUNNING
                    val totalEntries = entries.count { !it.skipped }.coerceAtLeast(1).toFloat()
                    ((completedEntries + if (currentEntryRunning) 0.5f else 0f) / totalEntries)
                        .coerceIn(0f, 1f)
                }
            }
        }
    }

    private fun isSplitMergeWriteProgressMessage(message: String): Boolean =
        when (message.trim().lowercase()) {
            "writing merged apk",
            "stripping native libraries",
            "finalizing merged apk" -> true
            else -> false
        }

    private fun splitMergeNotificationSubSteps(
        state: SplitMergeState
    ): List<SplitMergeNotificationSubStep> {
        val entries = state.mergeSubSteps
            .filterNot { raw ->
                isSplitMergeWriteProgressMessage(raw.removePrefix("[skipped]").trim())
            }
            .map { raw ->
                val skipped = raw.startsWith("[skipped]")
                SplitMergeNotificationSubStep(
                    title = raw.removePrefix("[skipped]").trim(),
                    skipped = skipped
                )
            }
        val extraction = entries.filter {
            it.title.equals("Extracting split APKs", ignoreCase = true)
        }
        val remaining = entries.filterNot {
            it.title.equals("Extracting split APKs", ignoreCase = true)
        }
        return extraction + remaining.filter { it.skipped } + remaining.filter { !it.skipped }
    }

    private fun splitMergeNotificationCurrentSubStepIndex(
        entries: List<SplitMergeNotificationSubStep>,
        currentMessage: String?
    ): Int {
        if (currentMessage.isNullOrBlank()) return -1
        return entries.indexOfFirst { step ->
            step.title.equals(currentMessage, ignoreCase = true)
        }
    }

    private fun SplitMergeStepState.notificationProgressFraction(
        defaultRunningFraction: Float
    ): Float = when (status) {
        SplitMergeStepStatus.WAITING -> 0f
        SplitMergeStepStatus.COMPLETED -> 1f
        SplitMergeStepStatus.RUNNING,
        SplitMergeStepStatus.FAILED -> {
            if (progressCurrent != null && progressTotal != null && progressTotal > 0L) {
                (progressCurrent.toFloat() / progressTotal.toFloat()).coerceIn(0f, 1f)
            } else if (status == SplitMergeStepStatus.RUNNING) {
                defaultRunningFraction
            } else {
                0f
            }
        }
    }

    private fun resetSplitMergeNotificationSubStepIndex() {
        lastSplitMergeNotificationSubStepIndex = -1
    }

    private fun resetSplitMergeNotificationProgressTracking() {
        resetSplitMergeNotificationSubStepIndex()
        lastSplitMergeNotificationProgress = 0
    }

    private suspend fun copyUriToTempFile(uri: Uri, displayName: String?): File =
        CacheCleanupGuard.withCacheInUse {
            var ownedInput: File? = null
            try {
                withContext(Dispatchers.IO) {
                    val extension = displayName?.substringAfterLast('.', "")
                        ?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,10}")) } ?: "apk"
                    splitMergeWorkspace.mkdirs()
                    val destination = File.createTempFile("input-", ".$extension", splitMergeWorkspace)
                    ownedInput = destination
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(destination).use { output -> input.copyTo(output) }
                    } ?: throw FileNotFoundException("Unable to open $uri")
                    destination
                }
            } catch (error: Throwable) {
                runCatching { ownedInput?.delete() }
                throw error
            }
        }

    private suspend fun saveFileToUri(source: File, uri: Uri) {
        withContext(Dispatchers.IO) {
            contentResolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input ->
                    input.copyTo(output)
                }
            } ?: throw IOException("Unable to open output destination.")
        }
    }

    private suspend fun downloadSplitInputFromPlugin(
        plugin: LoadedDownloaderPlugin,
        data: Parcelable,
        ownerJob: Job?
    ): File {
        // Cancellation can discard the result when IO hands the file back to the owner.
        var ownedInput: File? = null
        try {
            val downloaded = withContext(Dispatchers.IO) {
                splitMergeWorkspace.mkdirs()
                val tempInput = File.createTempFile("plugin-input-", ".apk", splitMergeWorkspace)
                ownedInput = tempInput
                val downloadJob = coroutineContext[Job]
                fun ensureDownloadActive() {
                    downloadJob?.ensureActive()
                }
                tempInput.outputStream().buffered().use { baseOutput ->
                    var downloadedBytes = 0L
                    var totalBytes: Long? = null
                    var lastUpdateAt = 0L
                    fun maybePublishProgress(force: Boolean = false) {
                        ensureDownloadActive()
                        val now = System.currentTimeMillis()
                        if (!force && now - lastUpdateAt < 120L) return
                        lastUpdateAt = now
                        updateDownloadStepRunning(ownerJob, downloadedBytes, totalBytes)
                    }
                    val progressOutput = object : java.io.OutputStream() {
                        override fun write(b: Int) {
                            ensureDownloadActive()
                            baseOutput.write(b)
                            downloadedBytes += 1L
                            maybePublishProgress()
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            ensureDownloadActive()
                            baseOutput.write(b, off, len)
                            downloadedBytes += len.toLong()
                            maybePublishProgress()
                        }

                        override fun flush() {
                            ensureDownloadActive()
                            baseOutput.flush()
                        }
                    }
                    val scope = object : OutputDownloadScope {
                        override val hostPackageName = app.packageName
                        override val pluginPackageName = plugin.packageName
                        override suspend fun reportSize(size: Long) {
                            ensureDownloadActive()
                            totalBytes = size
                            maybePublishProgress(force = true)
                        }
                    }
                    plugin.download(scope, data, progressOutput)
                    maybePublishProgress(force = true)
                }
                ensureDownloadActive()
                if (!tempInput.exists() || tempInput.length() <= 0L) {
                    throw IOException("Downloader plugin returned an empty file.")
                }
                DownloadedAppFiles.prepareSplitMergeInput(tempInput) { pm.getPackageInfo(it) }
                    .also { ownedInput = it }
            }
            ensureCurrentSplitMergeOwner(ownerJob)
            return downloaded
        } catch (error: Throwable) {
            runCatching { ownedInput?.delete() }
            throw error
        }
    }

    private fun File.isInDirectory(directory: File): Boolean {
        val basePath = runCatching { directory.canonicalFile.toPath() }
            .getOrElse { directory.absoluteFile.toPath() }
        val filePath = runCatching { canonicalFile.toPath() }
            .getOrElse { absoluteFile.toPath() }
        return filePath.startsWith(basePath)
    }

    private fun reportMissingSplitMergeOutput() {
        val message = app.getString(R.string.merge_split_apk_no_output)
        splitMergeStateFlow.update {
            it.copy(
                completed = false,
                canSaveAgain = false,
                outputName = null,
                installStatus = null,
                error = message
            )
        }
        appendSplitMergeLog(message)
        app.toast(message)
    }

    private fun updateSplitMergeExporting(exporting: Boolean) {
        splitMergeStateFlow.update {
            it.copy(
                savingOutput = exporting,
                error = if (exporting) null else it.error
            )
        }
    }

    private fun completeSplitMergeExport(outputName: String) {
        val message = app.getString(R.string.merge_split_apk_saved)
        splitMergeStateFlow.update {
            it.copy(
                savingOutput = false,
                outputName = outputName,
                error = null
            )
        }
        appendSplitMergeLog("$message ($outputName)")
        app.toast(message)
    }

    private fun failSplitMergeExport(error: Throwable) {
        val message = error.simpleMessage()
            ?: error.message
            ?: app.getString(R.string.merge_split_apk_failed)
        splitMergeStateFlow.update {
            it.copy(
                savingOutput = false,
                error = message
            )
        }
        appendSplitMergeLog(message)
        app.toast(message)
    }

    private suspend fun resolveConfiguredSplitMergeInstallerPlan(
        output: File,
        packageName: String,
        label: String?
    ): InstallerManager.InstallPlan {
        val target = InstallerManager.InstallTarget.PATCHER
        suspend fun resolve(token: InstallerManager.Token): InstallerManager.InstallPlan? {
            if (
                token == InstallerManager.Token.None ||
                installerManager.baseInstallerToken(token) == InstallerManager.Token.AutoSaved
            ) {
                return null
            }
            return installerManager.resolvePlanForToken(
                token = token,
                target = target,
                sourceFile = output,
                expectedPackage = packageName,
                sourceLabel = label
            )
        }

        val primary = withContext(Dispatchers.IO) { installerManager.getPrimaryToken() }
        resolve(primary)?.let { return it }
        val fallback = withContext(Dispatchers.IO) { installerManager.getFallbackToken() }
        if (fallback != primary) {
            resolve(fallback)?.let {
                appendSplitMergeLog(
                    "Primary installer is unavailable for merged APK output; using fallback"
                )
                return it
            }
        }
        appendSplitMergeLog(
            "Configured installers are unavailable for merged APK output; using system installer"
        )
        return InstallerManager.InstallPlan.Internal(target)
    }

    private suspend fun installMergedApkInternally(
        apk: File,
        packageName: String,
        label: String?
    ): Boolean {
        if (!pm.requestInstallPackagesPermission()) {
            throw IOException(
                app.getString(R.string.downloaded_app_install_permission_required)
            )
        }
        val result = try {
            sessionInstaller.install(apk, packageName)
        } catch (_: InstallCancelledException) {
            return false
        } catch (_: SessionDeadException) {
            val fallbackPlan = installerManager.createSystemFallbackPlan(
                target = InstallerManager.InstallTarget.PATCHER,
                sourceFile = apk,
                expectedPackage = packageName,
                sourceLabel = label
            )
            return launchAndMonitorSplitMergeExternalInstall(fallbackPlan)
        }
        return when (result) {
            InstallResult.Success -> true
            is InstallResult.Conflict -> throw IOException(
                installerManager.formatFailureHint(
                    AndroidPackageInstaller.STATUS_FAILURE_CONFLICT,
                    result.message
                ) ?: result.message ?: app.getString(R.string.installer_hint_generic)
            )
            is InstallResult.Failure -> throw IOException(
                installerManager.formatFailureHint(result.status, result.message)
                    ?: result.message
                    ?: app.getString(R.string.installer_hint_generic)
            )
        }
    }

    private suspend fun launchAndMonitorSplitMergeExternalInstall(
        plan: InstallerManager.InstallPlan.External
    ): Boolean {
        val baseline = withContext(Dispatchers.IO) {
            pm.getPackageInfo(plan.expectedPackage)?.let { info ->
                pm.getVersionCode(info) to info.lastUpdateTime
            }
        }
        var suspendedMount: RootMountSuspension? =
            if (plan.token == InstallerManager.Token.PlayStore) {
                suspendRootMountForPackageInstall(
                    rootInstaller = rootInstaller,
                    rootMountCoordinator = rootMountCoordinator,
                    packageName = plan.expectedPackage,
                    userId = android.os.Process.myUid() / 100_000,
                    recoveryContext = app
                )
            } else {
                null
            }
        suspendedMount?.let { mount ->
            suspendedMount = null
            val installed = launchExternalInstallerWithMountFinalization(
                context = app,
                targetIntent = plan.intent,
                suspendedMount = mount,
                installChanged = {
                    val current = pm.getPackageInfo(plan.expectedPackage)
                    if (baseline == null) {
                        current != null
                    } else {
                        current != null &&
                            (pm.getVersionCode(current) != baseline.first ||
                        current.lastUpdateTime != baseline.second)
                    }
                },
                activityTimeoutMs = SPLIT_MERGE_EXTERNAL_INSTALL_TIMEOUT_MS,
                onLaunched = {
                    val message = app.getString(
                        R.string.installer_external_launched,
                        plan.installerLabel
                    )
                    splitMergeStateFlow.update { it.copy(installStatus = message) }
                    appendSplitMergeLog(message)
                    app.toast(message)
                },
                onRecoveryOwnershipTransferred = {
                    if (splitMergeExternalInstall === plan) {
                        splitMergeExternalInstall = null
                    }
                },
                cleanupFile = plan.sharedFile,
                cleanup = { installerManager.cleanup(plan) }
            )
            if (installed) finalizePlayStoreAttribution(plan)
            return installed
        }
        try {
            ContextCompat.startActivity(app, plan.intent, null)
        } catch (error: ActivityNotFoundException) {
            val restoreError = withContext(NonCancellable) {
                suspendedMount?.let { runCatching { it.restore() }.exceptionOrNull() }
            }
            restoreError?.let(error::addSuppressed)
            throw IOException(error.simpleMessage(), error)
        }
        val launchedMessage = app.getString(
            R.string.installer_external_launched,
            plan.installerLabel
        )
        splitMergeStateFlow.update { it.copy(installStatus = launchedMessage) }
        appendSplitMergeLog(launchedMessage)
        app.toast(launchedMessage)

        try {
            val installed = withTimeoutOrNull(SPLIT_MERGE_EXTERNAL_INSTALL_TIMEOUT_MS) {
                do {
                    val current = withContext(Dispatchers.IO) {
                        pm.getPackageInfo(plan.expectedPackage)
                    }
                    val changed = if (baseline == null) {
                        current != null
                    } else {
                        current != null &&
                            (pm.getVersionCode(current) != baseline.first ||
                                current.lastUpdateTime != baseline.second)
                    }
                    if (!changed) {
                        delay(SPLIT_MERGE_INSTALL_POLL_INTERVAL_MS)
                    }
                } while (!changed)
                true
            } ?: throw IOException(
                app.getString(R.string.installer_external_timeout, plan.installerLabel)
            )
            val mount = suspendedMount
            suspendedMount = null
            mount?.retire()
            if (installed) finalizePlayStoreAttribution(plan)
            return installed
        } catch (error: Throwable) {
            val mount = suspendedMount
            if (mount != null) {
                val restoreError = withContext(NonCancellable) {
                    runCatching { mount.restore() }.exceptionOrNull()
                }
                restoreError?.let(error::addSuppressed)
            }
            throw error
        }
    }

    private suspend fun finalizePlayStoreAttribution(
        plan: InstallerManager.InstallPlan.External
    ) {
        val error = installerManager.tryFinalizePlayStoreAttribution(plan) ?: return
        val warning = app.getString(
            R.string.installer_play_store_attribution_failed,
            error.simpleMessage() ?: error.javaClass.simpleName.orEmpty()
        )
        appendSplitMergeLog(warning)
        app.toast(warning)
    }

    private fun completeSplitMergeInstall(packageName: String) {
        val message = app.getString(R.string.merged_app_install_success)
        splitMergeStateFlow.update {
            it.copy(
                installStatus = message,
                installedPackageName = packageName,
                error = null
            )
        }
        appendSplitMergeLog("$message ($packageName)")
        app.toast(message)
    }

    private fun failSplitMergeInstall(error: Throwable) {
        val reason = error.simpleMessage()
            ?: error.message
            ?: app.getString(R.string.installer_hint_generic)
        val message = app.getString(R.string.install_app_fail, reason)
        splitMergeStateFlow.update {
            it.copy(
                installStatus = null,
                error = message
            )
        }
        appendSplitMergeLog(message)
        app.toast(message)
    }

    private fun updateDownloadStepRunning(ownerJob: Job?, downloaded: Long, total: Long?) {
        var shouldLog = false
        val downloadingMessage = app.getString(R.string.merge_split_apk_downloading)
        updateSplitMergeStateIfCurrent(ownerJob) { current ->
            shouldLog = current.downloadStep.status != SplitMergeStepStatus.RUNNING
            current.copy(
                preparingSelection = true,
                inProgress = false,
                showDownloadStep = false,
                currentMessage = downloadingMessage,
                error = null,
                downloadStep = current.downloadStep.copy(
                    status = SplitMergeStepStatus.RUNNING,
                    message = downloadingMessage,
                    progressCurrent = downloaded,
                    progressTotal = total
                )
            )
        }
        if (shouldLog) {
            appendSplitMergeLogIfCurrent(ownerJob, downloadingMessage)
        }
    }

    private fun appendSplitMergeLogIfCurrent(ownerJob: Job?, message: String) =
        synchronized(splitMergeNotificationLock) {
            if (!isCurrentSplitMergeOwner(ownerJob)) return@synchronized
            appendSplitMergeLog(message)
        }

    private fun appendSplitMergeLog(message: String) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return
        splitMergeStateFlow.update { current ->
            val lastMessage = current.logEntries.lastOrNull()?.substringAfter("] ", "")
            if (lastMessage == trimmed) {
                current
            } else {
                val timestamp = "%1\$tH:%1\$tM:%1\$tS".format(Date())
                current.copy(logEntries = current.logEntries + "[$timestamp] $trimmed")
            }
        }
    }

    private fun buildSplitMergeLogContent(): String {
        val state = splitMergeStateFlow.value
        val excludedModulesLabel = state.excludedModules
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
            ?: "None"
        return buildString {
            appendLine("------------")
            appendLine(app.getString(R.string.merge_split_apk_log_header_title))
            appendLine("------------")
            appendLine("Generated at: ${Date()}")
            appendLine("Input: ${state.inputName ?: "n/a"}")
            appendLine("Output: ${state.outputName ?: "n/a"}")
            appendLine("Excluded splits: $excludedModulesLabel")
            appendLine()
            appendLine("------------")
            appendLine("Merge Log:")
            appendLine("------------")
            if (state.logEntries.isEmpty()) {
                appendLine("No log messages recorded.")
            } else {
                state.logEntries.forEach { appendLine(it) }
            }
        }
    }

    fun getSplitMergeLogContent(): String = buildSplitMergeLogContent()

    fun exportSplitMergeLogsToPath(
        target: Path,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        val exportSucceeded = runCatching {
            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.newBufferedWriter(
                    target,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING
                ).use { writer ->
                    writer.write(buildSplitMergeLogContent())
                }
            }
        }.isSuccess

        if (!exportSucceeded) {
            app.toast(app.getString(R.string.merge_split_apk_log_export_failed))
            onResult(false)
            return@launch
        }

        app.toast(app.getString(R.string.merge_split_apk_log_export_success))
        onResult(true)
    }

    fun exportSplitMergeLogsToUri(
        target: Uri?,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        if (target == null) {
            onResult(false)
            return@launch
        }

        val exportSucceeded = runCatching {
            withContext(Dispatchers.IO) {
                app.contentResolver.openOutputStream(target, "wt")
                    ?.bufferedWriter(StandardCharsets.UTF_8)
                    ?.use { writer ->
                        writer.write(buildSplitMergeLogContent())
                    }
                    ?: throw IOException("Could not open output stream for split merge log export")
            }
        }.isSuccess

        if (!exportSucceeded) {
            app.toast(app.getString(R.string.merge_split_apk_log_export_failed))
            onResult(false)
            return@launch
        }

        app.toast(app.getString(R.string.merge_split_apk_log_export_success))
        onResult(true)
    }

    private fun defaultMergedOutputName(sourceName: String?): String {
        val fileName = sourceName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
            ?: "split.apks"
        val base = fileName.substringBeforeLast('.', fileName)
        return "$base-merged.apk"
    }

    private suspend fun resolveMergedOutputName(
        mergedApk: File,
        fallbackSourceName: String?
    ): String {
        val packageInfo = pm.getPackageInfo(mergedApk) ?: return defaultMergedOutputName(fallbackSourceName)
        val packageName = packageInfo.packageName.takeIf { it.isNotBlank() }
            ?: return defaultMergedOutputName(fallbackSourceName)
        val appName = runCatching { pm.run { packageInfo.label() } }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        return ExportNameFormatter.format(
            prefs.mergedApkExportFormat.get(),
            PatchedAppExportData(
                appName = appName,
                packageName = packageName,
                appVersion = packageInfo.versionName,
                patchBundles = listOf(PatchBundleExportData(name = "Merged", version = null))
            ),
            ExportNameFormatter.DEFAULT_MERGED_APK_TEMPLATE
        )
    }

    override fun onCleared() {
        SplitMergeTaskMonitorService.unregister(app, onSplitMergeTaskClosed)
        splitMergeRuntime.cancelActiveExecution()
        splitMergeJob?.cancel()
        splitMergeJob = null
        splitMergePluginJob?.cancel()
        splitMergePluginJob = null
        splitMergeInstallJob?.cancel()
        splitMergeInstallJob = null
        splitMergeExternalInstall?.let(installerManager::cleanup)
        splitMergeExternalInstall = null
        splitMergePlugin = null
        clearPendingSplitMergeSource()
        cleanupSplitMergeRunWorkspace(activeSplitMergeRunWorkspace)
        activeSplitMergeRunWorkspace = null
        cachedMergedApk?.let(::cleanupCachedMergedApk)
        cachedMergedApk = null
        cleanupLegacySplitMergeArtifacts()
        resetSplitMergeStateAndNotification()
        super.onCleared()
    }
}


private fun normalizeSplitMergePresetKey(value: String?): String = when (value) {
    "none", "recommended", SPLIT_MERGE_PRESET_UNSELECTED -> value
    else -> "all"
}

private data class SplitMergeDefaultSelection(
    val includedModules: Set<String>,
    val excludeExtraNativeLibs: Boolean,
    val presetKey: String
)

data class SplitMergeState(
    val preparingSelection: Boolean = false,
    val cancellationInProgress: Boolean = false,
    val inProgress: Boolean = false,
    val completed: Boolean = false,
    val canSaveAgain: Boolean = false,
    val savingOutput: Boolean = false,
    val installing: Boolean = false,
    val installStatus: String? = null,
    val installedPackageName: String? = null,
    val showDownloadStep: Boolean = false,
    val inputName: String? = null,
    val outputName: String? = null,
    val currentMessage: String? = null,
    val error: String? = null,
    val mergeSubSteps: List<String> = emptyList(),
    val logEntries: List<String> = emptyList(),
    val excludedModules: Set<String> = emptySet(),
    val selection: SplitApkPreparer.SplitArchiveInspection? = null,
    val selectionIncludedModules: Set<String> = emptySet(),
    val selectionStripNativeLibs: Boolean = false,
    val selectionPresetKey: String = "all",
    val downloadStep: SplitMergeStepState = SplitMergeStepState(),
    val mergeStep: SplitMergeStepState = SplitMergeStepState(),
    val writeStep: SplitMergeStepState = SplitMergeStepState(),
    val signStep: SplitMergeStepState = SplitMergeStepState(),
    val memoryUsageSamples: List<PatcherMemoryUsage> = emptyList(),
    val sessionInfo: SplitMergeSessionInfo = SplitMergeSessionInfo()
)

private data class PendingSplitMergeSource(
    val inputFile: File,
    val inputDisplayName: String,
    val showDownloadStep: Boolean,
    val cleanup: () -> Unit = {},
    val cacheUseToken: AutoCloseable? = null
)

data class SplitMergeStepState(
    val status: SplitMergeStepStatus = SplitMergeStepStatus.WAITING,
    val message: String? = null,
    val progressCurrent: Long? = null,
    val progressTotal: Long? = null
)

enum class SplitMergeStepStatus {
    WAITING,
    RUNNING,
    COMPLETED,
    FAILED
}
