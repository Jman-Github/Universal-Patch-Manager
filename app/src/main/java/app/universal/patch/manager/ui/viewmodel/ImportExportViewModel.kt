package app.universal.patch.manager.ui.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.universal.patch.manager.R
import app.universal.patch.manager.util.bundleImportLabel
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.manager.AutoClearCacheInterval
import app.universal.patch.manager.domain.manager.KeystoreManager
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.manager.parsePatchSectionKey
import app.universal.patch.manager.domain.manager.patchSectionKey
import app.universal.patch.manager.domain.bundles.BundleDiscoveryStateStore
import app.universal.patch.manager.domain.manager.SearchForUpdatesBackgroundInterval
import app.universal.patch.manager.domain.manager.BundleUpdateDeliveryMode
import app.universal.patch.manager.domain.repository.DownloaderPluginRepository
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.PatchOptionsRepository
import app.universal.patch.manager.domain.repository.PatchProfileExportEntry
import app.universal.patch.manager.domain.repository.PatchProfileRepository
import app.universal.patch.manager.domain.repository.PatcherRuntimePluginRepository
import app.universal.patch.manager.domain.repository.PatchSelectionRepository
import app.universal.patch.manager.domain.repository.SerializedOptions
import app.universal.patch.manager.domain.repository.SerializedSelection
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.bundles.RepositoryBundleSettings
import app.universal.patch.manager.domain.bundles.RepositoryReleaseSource
import app.universal.patch.manager.domain.bundles.bundleManifestSource
import app.universal.patch.manager.domain.bundles.checkedReleasePage
import app.universal.patch.manager.domain.bundles.gitLabProjectForPin
import app.universal.patch.manager.domain.bundles.gitLabUrlKey
import app.universal.patch.manager.domain.bundles.isDurableFileUrl
import app.universal.patch.manager.domain.bundles.PatchBundleSource.Extensions.asRemoteOrNull
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.repository.bindImportedBundleAliases
import app.universal.patch.manager.domain.repository.remapLocalBundles
import app.universal.patch.manager.domain.repository.toSignatureMap
import app.universal.patch.manager.domain.worker.WorkerRepository
import app.universal.patch.manager.network.service.bundleEndpointForExport
import app.universal.patch.manager.network.service.conflictingBundleExportKeys
import app.universal.patch.manager.network.service.withBundleExportAliases
import app.universal.patch.manager.worker.AutoBackupRetention
import app.universal.patch.manager.worker.AutoBackupWorker
import app.universal.patch.manager.patcher.worker.AutoPatchWorker
import app.universal.patch.manager.domain.bundles.bundleEndpointIdentity
import app.universal.patch.manager.domain.bundles.toLegacyAwareBundleIndex
import app.universal.patch.manager.domain.bundles.legacyBundleEndpointsMatch
import app.universal.patch.manager.util.tag
import app.universal.patch.manager.util.toast
import app.universal.patch.manager.util.uiSafe
import app.universal.patch.manager.util.withRepeatingToast
import app.universal.patch.manager.util.permission.hasNotificationPermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.util.concurrent.atomic.AtomicBoolean
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.deleteExisting
import kotlin.io.path.inputStream

sealed class ResetDialogState(
    @StringRes val titleResId: Int,
    @StringRes val descriptionResId: Int,
    val onConfirm: () -> Unit,
    val dialogOptionName: String? = null
) {
    class Keystore(onConfirm: () -> Unit) : ResetDialogState(
        titleResId = R.string.regenerate_keystore,
        descriptionResId = R.string.regenerate_keystore_dialog_description,
        onConfirm = onConfirm
    )

    class PatchSelectionAll(onConfirm: () -> Unit) : ResetDialogState(
        titleResId = R.string.patch_selection_reset_all,
        descriptionResId = R.string.patch_selection_reset_all_dialog_description,
        onConfirm = onConfirm
    )

    class PatchSelectionPackage(dialogOptionName:String, onConfirm: () -> Unit) : ResetDialogState(
        titleResId = R.string.patch_selection_reset_package,
        descriptionResId = R.string.patch_selection_reset_package_dialog_description,
        onConfirm = onConfirm,
        dialogOptionName = dialogOptionName
    )

    class PatchSelectionBundle(dialogOptionName: String, onConfirm: () -> Unit) : ResetDialogState(
        titleResId = R.string.patch_selection_reset_patches,
        descriptionResId = R.string.patch_selection_reset_patches_dialog_description,
        onConfirm = onConfirm,
        dialogOptionName = dialogOptionName
    )

    class PatchOptionsAll(onConfirm: () -> Unit) : ResetDialogState(
        titleResId = R.string.patch_options_reset_all,
        descriptionResId = R.string.patch_options_reset_all_dialog_description,
        onConfirm = onConfirm
    )

    class PatchOptionPackage(dialogOptionName:String, onConfirm: () -> Unit) : ResetDialogState(
        titleResId = R.string.patch_options_reset_package,
        descriptionResId = R.string.patch_options_reset_package_dialog_description,
        onConfirm = onConfirm,
        dialogOptionName = dialogOptionName
    )

    class PatchOptionBundle(dialogOptionName: String, onConfirm: () -> Unit) : ResetDialogState(
        titleResId = R.string.patch_options_reset_patches,
        descriptionResId = R.string.patch_options_reset_patches_dialog_description,
        onConfirm = onConfirm,
        dialogOptionName = dialogOptionName
    )
}

@Serializable
data class PatchBundleExportFile(
    val bundles: List<PatchBundleSnapshot>
)

@Serializable
data class PatchBundleSnapshot(
    val endpoint: String,
    val name: String,
    val displayName: String? = null,
    val autoUpdate: Boolean = false,
    val searchUpdate: Boolean = true,
    val usePrereleases: Boolean? = null,
    val useLatest: Boolean? = null,
    val useSpecificVersion: Boolean? = null,
    val selectedVersion: app.universal.patch.manager.network.dto.ReVancedAsset? = null,
    val enabled: Boolean = true,
    val officialState: OfficialBundleState? = null,
    val position: Int? = null,
    val officialAutoUpdate: Boolean? = null,
    val officialUsePrereleases: Boolean? = null,
    val createdAt: Long? = null,
    val updatedAt: Long? = null,
    val changelogHistory: List<PatchBundleChangelogEntry> = emptyList()
)

@Serializable
enum class OfficialBundleState {
    PRESENT,
    ABSENT
}

private data class PatchBundleImportSummary(
    val created: Int,
    val updated: Int,
    val skipped: Int,
    val conflicts: Set<String>
)

internal data class PatchBundleExportResult(
    val exportFile: PatchBundleExportFile,
    val exportedCount: Int,
    val hasLocalSources: Boolean
)

private enum class EverythingImportToast {
    PATCH_SELECTION,
    PATCH_BUNDLES,
    PATCH_PROFILES,
}

@Serializable
data class PatchProfileExportFile(
    val profiles: List<PatchProfileExportEntry>
)

@Serializable
data class ManagerSettingsExportFile(
    val version: Int = 1,
    val settings: PreferencesManager.SettingsSnapshot,
    /** Patch selection sections opened or closed by hand; null in backups made before they were saved. */
    val patchSectionStates: List<PatchSectionStateExport>? = null,
    /** How often each kind is auto-backed up, by kind; null in backups made before they were saved. */
    val autoBackup: Map<String, String>? = null,
    /**
     * The auto-backup folder: a path, or a document tree URI from the system picker. Access to a
     * tree stays with the install that chose it, so an import restores only one it can still write
     * to and offers the rest as where to choose again. Null when none was chosen.
     */
    val autoBackupFolder: String? = null,
    val autoBackupRetention: AutoBackupRetention? = null
)

/**
 * A patch selection section opened or closed by hand. It names its bundle by source address (or
 * name, for a local bundle) because bundle ids differ between installs.
 */
@Serializable
data class PatchSectionStateExport(
    val packageName: String,
    val sectionId: String,
    val bundleName: String,
    val bundleDisplayName: String? = null,
    val bundleSource: String? = null
)

@Serializable
data class EverythingExportFile(
    val version: Int = 1,
    val patchBundles: PatchBundleExportFile,
    val patchProfiles: PatchProfileExportFile,
    val managerSettings: ManagerSettingsExportFile,
    val patchSelection: PatchSelectionExportFile
)

@Serializable
data class PatchSelectionExportFile(
    val version: Int = 2,
    val bundles: List<PatchSelectionBundleExport>
)

@Serializable
data class PatchSelectionBundleExport(
    val bundleUid: Int,
    val name: String,
    val displayName: String?,
    val source: String?,
    val selection: SerializedSelection,
    val options: SerializedOptions? = null,
    val editedBuilds: Map<String, Set<String>>? = null
)

private data class DecodedPatchSelectionBundleImport(
    val export: PatchSelectionBundleExport,
    val isLegacySelectionOnly: Boolean
)

internal fun importedPermissionsDeferAutoPatchWork(
    needsNotificationPermission: Boolean,
    needsShizukuPermission: Boolean
): Boolean = needsNotificationPermission || needsShizukuPermission

internal fun importedBackgroundWorkNeedsNotifications(
    bundleInterval: SearchForUpdatesBackgroundInterval,
    managerInterval: SearchForUpdatesBackgroundInterval,
    announcementInterval: SearchForUpdatesBackgroundInterval,
    autoClearCacheInterval: AutoClearCacheInterval,
    deliveryMode: BundleUpdateDeliveryMode,
    autoPatchEnabled: Boolean,
    runtimeInterval: SearchForUpdatesBackgroundInterval = SearchForUpdatesBackgroundInterval.NEVER
): Boolean = autoPatchEnabled ||
    runtimeInterval != SearchForUpdatesBackgroundInterval.NEVER ||
    bundleInterval != SearchForUpdatesBackgroundInterval.NEVER ||
    managerInterval != SearchForUpdatesBackgroundInterval.NEVER ||
    announcementInterval != SearchForUpdatesBackgroundInterval.NEVER ||
    autoClearCacheInterval != AutoClearCacheInterval.NEVER ||
    (
        deliveryMode == BundleUpdateDeliveryMode.WEBSOCKET_PREFERRED &&
            (
                bundleInterval != SearchForUpdatesBackgroundInterval.NEVER ||
                    managerInterval != SearchForUpdatesBackgroundInterval.NEVER
                )
        )

@OptIn(ExperimentalSerializationApi::class)
class ImportExportViewModel(
    private val app: Application,
    private val keystoreManager: KeystoreManager,
    private val selectionRepository: PatchSelectionRepository,
    private val optionsRepository: PatchOptionsRepository,
    private val patchBundleRepository: PatchBundleRepository,
    private val patchProfileRepository: PatchProfileRepository,
    private val patcherRuntimePluginRepository: PatcherRuntimePluginRepository,
    private val downloaderPluginRepository: DownloaderPluginRepository,
    private val preferencesManager: PreferencesManager,
    private val workerRepository: WorkerRepository,
    private val installerManager: InstallerManager,
    private val discoveryStateStore: BundleDiscoveryStateStore
) : ViewModel() {
    data class ImportedNotificationRollback(
        val runtimeInterval: SearchForUpdatesBackgroundInterval,
        val bundleInterval: SearchForUpdatesBackgroundInterval,
        val managerInterval: SearchForUpdatesBackgroundInterval,
        val announcementInterval: SearchForUpdatesBackgroundInterval,
        val autoClearCacheInterval: AutoClearCacheInterval,
        val deliveryMode: BundleUpdateDeliveryMode,
        val autoPatchEnabled: Boolean,
        val autoPatchInstallWithShizuku: Boolean,
        val autoPatchUninstallOnConflictWithShizuku: Boolean,
        val autoPatchInterval: SearchForUpdatesBackgroundInterval,
        val autoPatchRequiresCharging: Boolean
    )

    data class ImportedPermissionRequest(
        val needsStoragePermission: Boolean = false,
        val needsNotificationPermission: Boolean = false,
        val needsShizukuPermission: Boolean = false,
        val notificationRollback: ImportedNotificationRollback? = null,
        val shizukuAutoInstallRollback: Boolean? = null,
        val shizukuAutoUninstallRollback: Boolean? = null,
        val shizukuAutoPatchInstallRollback: Boolean? = null,
        val shizukuAutoPatchConflictUninstallRollback: Boolean? = null
    ) {
        val isEmpty: Boolean
            get() = !needsStoragePermission &&
                !needsNotificationPermission &&
                !needsShizukuPermission
    }

    enum class SelectionAction {
        ImportBundle,
        ImportAllBundles,
        ExportBundle,
        ExportAllBundles
    }

    enum class ExportType(@StringRes val failureMessage: Int) {
        PatchBundles(R.string.export_patch_bundles_fail),
        PatchProfiles(R.string.export_patch_profiles_fail),
        SelectionBundle(R.string.export_patch_selection_fail),
        SelectionAllBundles(R.string.export_patch_selection_fail)
    }

    private var preparedPatchBundles: PatchBundleExportResult? = null
    private var preparedPatchProfiles: List<PatchProfileExportEntry>? = null
    private var preparedSelectionBundle: PatchSelectionBundleExport? = null
    private var preparedSelectionAllBundles: PatchSelectionExportFile? = null

    private val contentResolver = app.contentResolver
    private val tolerantJson = Json { ignoreUnknownKeys = true }
    private val settingsImportMutex = Mutex()
    private val importedPermissionResultMutex = Mutex()
    private var deferredImportedAutoPatchSettings: PreferencesManager.SettingsSnapshot? = null
    private var restartAfterSettingsImport by mutableStateOf(false)
    var isImportingManagerSettings by mutableStateOf(false)
        private set
    val settingsImportPending by derivedStateOf {
        isImportingManagerSettings || restartAfterSettingsImport ||
            importedPermissionRequest != null || importedSettingsRestartLanguage != null
    }
    var importedSettingsRestartLanguage by mutableStateOf<String?>(null)
        private set

    fun consumeImportedSettingsRestart() {
        importedSettingsRestartLanguage = null
    }

    private suspend fun completeImportedSettingsRestart() {
        if (restartAfterSettingsImport && importedPermissionRequest == null) {
            val language = preferencesManager.appLanguage.get()
            restartAfterSettingsImport = false
            importedSettingsRestartLanguage = language
        }
    }
    val patchBundles = patchBundleRepository.sources
    val bundleImportProgress = patchBundleRepository.bundleImportProgress
    var selectedBundle by mutableStateOf<PatchBundleSource?>(null)
        private set
    var selectionAction by mutableStateOf<SelectionAction?>(null)
        private set
    private var keystoreImportPath by mutableStateOf<Path?>(null)
    val showCredentialsDialog by derivedStateOf { keystoreImportPath != null }
    var keystoreDiagnostics by mutableStateOf<KeystoreManager.KeystoreDiagnostics?>(null)
        private set

    var resetDialogState by mutableStateOf<ResetDialogState?>(null)
    var importedPermissionRequest by mutableStateOf<ImportedPermissionRequest?>(null)
        private set

    val packagesWithOptions = optionsRepository.getPackagesWithSavedOptions()
    val packagesWithSelection = selectionRepository.getPackagesWithSavedSelection()

    init {
        refreshKeystoreDiagnostics()
    }

    fun refreshKeystoreDiagnostics() = viewModelScope.launch {
        keystoreDiagnostics = keystoreManager.getDiagnostics()
    }

    fun resetOptionsForPackage(packageName: String) = viewModelScope.launch {
        optionsRepository.resetOptionsForPackage(packageName)
        app.toast(app.getString(R.string.patch_options_reset_toast))
    }

    fun resetOptionsForBundle(patchBundle: PatchBundleSource) = viewModelScope.launch {
        optionsRepository.resetOptionsForPatchBundle(patchBundle.uid)
        app.toast(app.getString(R.string.patch_options_reset_toast))
    }

    fun resetOptions() = viewModelScope.launch {
        optionsRepository.reset()
        app.toast(app.getString(R.string.patch_options_reset_toast))
    }

    private fun handleImportedPermissionResult(
        needsPermission: (ImportedPermissionRequest) -> Boolean,
        onResult: suspend (ImportedPermissionRequest) -> ImportedPermissionRequest
    ) = viewModelScope.launch {
        importedPermissionResultMutex.withLock {
            withContext(NonCancellable) {
                val request = importedPermissionRequest?.takeIf(needsPermission)
                    ?: return@withContext
                importedPermissionRequest = onResult(request)
                    .takeUnless(ImportedPermissionRequest::isEmpty)
                completeImportedSettingsRestart()
            }
        }
    }

    fun onImportedStoragePermissionResult(granted: Boolean) = handleImportedPermissionResult(
        needsPermission = { it.needsStoragePermission }
    ) { request ->
        if (!granted) preferencesManager.useCustomFilePicker.update(false)
        request.copy(needsStoragePermission = false)
    }

    fun onImportedNotificationPermissionResult(granted: Boolean) = handleImportedPermissionResult(
        needsPermission = { it.needsNotificationPermission }
    ) { request ->
        val notificationsGranted = granted && app.hasNotificationPermission()
        if (!notificationsGranted) {
            rollbackImportedNotificationSettings(request.notificationRollback)
        } else if (deferredImportedAutoPatchSettings != null) {
            preferencesManager.updateAutoPatchEnabled(true)
        }
        deferredImportedAutoPatchSettings = null
        syncImportedPeriodicWork()
        if (!request.needsShizukuPermission) {
            syncImportedAutoPatchWork()
        }
        request.copy(needsNotificationPermission = false)
    }

    fun onImportedShizukuPermissionResult(granted: Boolean) = handleImportedPermissionResult(
        needsPermission = { it.needsShizukuPermission }
    ) { request ->
        if (!granted) {
            preferencesManager.autoInstallWithShizuku.update(
                request.shizukuAutoInstallRollback ?: false
            )
            preferencesManager.autoUninstallWithShizuku.update(
                request.shizukuAutoUninstallRollback ?: false
            )
            preferencesManager.restoreAutoPatchShizukuSettings(
                installWithShizuku =
                    request.shizukuAutoPatchInstallRollback ?: false,
                uninstallOnConflictWithShizuku =
                    request.shizukuAutoPatchConflictUninstallRollback ?: false
            )
        }
        syncImportedAutoPatchWork()
        request.copy(needsShizukuPermission = false)
    }

    fun startKeystoreImport(content: Uri) = viewModelScope.launch {
        uiSafe(app, R.string.failed_to_import_keystore, "Failed to import keystore") {
            val path = withContext(Dispatchers.IO) {
                File.createTempFile("signing", "ks", app.cacheDir).toPath().also {
                    Files.copy(
                        contentResolver.openInputStream(content)!!,
                        it,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            }

            aliases.forEach { alias ->
                knownPasswords.forEach { pass ->
                    if (tryKeystoreImport(alias, pass, pass, path)) {
                        return@launch
                    }
                }
            }

            keystoreImportPath = path
        }
    }

    fun startKeystoreImport(content: Path) = viewModelScope.launch {
        uiSafe(app, R.string.failed_to_import_keystore, "Failed to import keystore") {
            val path = withContext(Dispatchers.IO) {
                File.createTempFile("signing", "ks", app.cacheDir).toPath().also { target ->
                    content.inputStream().use { input ->
                        Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }

            aliases.forEach { alias ->
                knownPasswords.forEach { pass ->
                    if (tryKeystoreImport(alias, pass, pass, path)) {
                        return@launch
                    }
                }
            }

            keystoreImportPath = path
        }
    }

    fun cancelKeystoreImport() {
        keystoreImportPath?.deleteExisting()
        keystoreImportPath = null
    }

    suspend fun tryKeystoreImport(alias: String, storePass: String, keyPass: String) =
        tryKeystoreImport(alias, storePass, keyPass, keystoreImportPath!!)

    private suspend fun tryKeystoreImport(
        alias: String,
        storePass: String,
        keyPass: String,
        path: Path
    ): Boolean {
        path.inputStream().use { stream ->
            if (keystoreManager.import(alias, storePass, keyPass, stream)) {
                app.toast(app.getString(R.string.import_keystore_success))
                cancelKeystoreImport()
                refreshKeystoreDiagnostics()
                return true
            }
        }

        return false
    }

    override fun onCleared() {
        super.onCleared()

        cancelKeystoreImport()
    }

    fun canExport() = keystoreManager.hasKeystore()

    fun exportKeystore(target: Uri) = viewModelScope.launch {
        contentResolver.openOutputStream(target)!!.use { output ->
            keystoreManager.export(output)
        }
        app.toast(app.getString(R.string.export_keystore_success))
    }

    fun exportKeystore(target: Path) = viewModelScope.launch {
        withContext(Dispatchers.IO) {
            target.parent?.let { Files.createDirectories(it) }
            Files.newOutputStream(target).use { output ->
                keystoreManager.export(output)
            }
        }
        app.toast(app.getString(R.string.export_keystore_success))
    }

    fun regenerateKeystore() = viewModelScope.launch {
        keystoreManager.regenerate()
        app.toast(app.getString(R.string.regenerate_keystore_success))
        refreshKeystoreDiagnostics()
    }

    fun resetSelection() = viewModelScope.launch {
        withContext(Dispatchers.Default) { selectionRepository.reset() }
        app.toast(app.getString(R.string.reset_patch_selection_success))
    }

    fun resetSelectionForPackage(packageName: String) = viewModelScope.launch {
        selectionRepository.resetSelectionForPackage(packageName)
        app.toast(app.getString(R.string.reset_patch_selection_success))
    }

    fun resetSelectionForPatchBundle(patchBundle: PatchBundleSource) = viewModelScope.launch {
        selectionRepository.resetSelectionForPatchBundle(patchBundle.uid)
        app.toast(app.getString(R.string.reset_patch_selection_success))
    }

    fun executeSelectionImport(target: Path) = viewModelScope.launch {
        val source = selectedBundle ?: return@launch
        clearSelectionAction()

        uiSafe(app, R.string.import_patch_selection_fail, "Failed to restore patch selections and options") {
            val decodedImport = withContext(Dispatchers.IO) {
                target.inputStream().bufferedReader().use { reader ->
                    decodeSelectionBundleImport(
                        reader.readText(),
                        source
                    )
                }
            }

            validateSelectionBundleImportTarget(decodedImport, source)
            restoreSelectionBundle(source.uid, decodedImport.export)
            app.toast(app.getString(R.string.import_patch_selection_success))
        }
    }

    fun executeSelectionImport(target: Uri) = viewModelScope.launch {
        val source = selectedBundle ?: return@launch
        clearSelectionAction()

        uiSafe(app, R.string.import_patch_selection_fail, "Failed to restore patch selections and options") {
            val decodedImport = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(target)!!.bufferedReader().use { reader ->
                    decodeSelectionBundleImport(
                        reader.readText(),
                        source
                    )
                }
            }

            validateSelectionBundleImportTarget(decodedImport, source)
            restoreSelectionBundle(source.uid, decodedImport.export)
            app.toast(app.getString(R.string.import_patch_selection_success))
        }
    }

    fun executeSelectionImportAllBundles(
        target: Path,
        onToast: (String) -> Unit = { app.toast(it) }
    ) = viewModelScope.launch {
        clearSelectionAction()

        uiSafe(app, R.string.import_patch_selection_fail, "Failed to restore patch selections and options") {
            val exportFile = withContext(Dispatchers.IO) {
                target.inputStream().bufferedReader().use { reader ->
                    tolerantJson.decodeFromString<PatchSelectionExportFile>(reader.readText())
                }
            }

            importPatchSelectionExportFile(exportFile, onToast)
        }
    }

    fun executeSelectionImportAllBundles(
        target: Uri,
        onToast: (String) -> Unit = { app.toast(it) }
    ) = viewModelScope.launch {
        clearSelectionAction()

        uiSafe(app, R.string.import_patch_selection_fail, "Failed to restore patch selections and options") {
            val exportFile = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(target)!!.bufferedReader().use { reader ->
                    tolerantJson.decodeFromString<PatchSelectionExportFile>(reader.readText())
                }
            }

            importPatchSelectionExportFile(exportFile, onToast)
        }
    }

    // Prepare before opening either file picker: CreateDocument already creates the file.
    suspend fun prepareExport(type: ExportType): Boolean {
        clearPreparedExport()
        var ready = false
        uiSafe(app, type.failureMessage, "Failed to prepare settings export") {
            ready = when (type) {
                ExportType.PatchBundles -> {
                    preparedPatchBundles = patchBundlesForExport()
                    preparedPatchBundles != null
                }
                ExportType.PatchProfiles -> {
                    preparedPatchProfiles = profilesForExport()
                    preparedPatchProfiles != null
                }
                ExportType.SelectionBundle -> {
                    preparedSelectionBundle = selectionBundleForExport()
                    preparedSelectionBundle != null
                }
                ExportType.SelectionAllBundles -> {
                    preparedSelectionAllBundles = selectionsForExport()
                    preparedSelectionAllBundles != null
                }
            }
        }
        return ready
    }

    fun clearPreparedExport() {
        preparedPatchBundles = null
        preparedPatchProfiles = null
        preparedSelectionBundle = null
        preparedSelectionAllBundles = null
    }

    private suspend fun patchBundlesForExport(): PatchBundleExportResult? {
        val result = preparedPatchBundles ?: buildPatchBundleExportResult()
        preparedPatchBundles = null
        if (result.exportedCount == 0) {
            app.toast(app.getString(R.string.export_patch_bundles_empty))
            return null
        }
        return result
    }

    private suspend fun profilesForExport(): List<PatchProfileExportEntry>? {
        val profiles = preparedPatchProfiles ?: patchProfileRepository.exportProfiles(
            patchBundleRepository.sourcesForBackup()
        )
        preparedPatchProfiles = null
        if (profiles.isEmpty()) {
            app.toast(app.getString(R.string.export_patch_profiles_empty))
            return null
        }
        return profiles
    }

    private suspend fun selectionBundleForExport(): PatchSelectionBundleExport? {
        val source = selectedBundle ?: return null
        val prepared = preparedSelectionBundle
        preparedSelectionBundle = null
        if (!source.canExportSelection(patchBundleRepository.sourcesForBackup()) ||
            (prepared != null && prepared.bundleUid != source.uid)) {
            app.toast(app.getString(R.string.export_patch_selection_conflict))
            return null
        }
        val export = prepared ?: buildPatchSelectionBundleExport(source)
        if (export.selection.isEmpty() && export.options.isNullOrEmpty()) {
            app.toast(app.getString(R.string.export_patch_bundles_empty))
            return null
        }
        return export
    }

    private suspend fun selectionsForExport(): PatchSelectionExportFile? {
        val export = preparedSelectionAllBundles ?: buildPatchSelectionExportFile()
        preparedSelectionAllBundles = null
        if (export.bundles.isEmpty()) {
            app.toast(app.getString(R.string.export_patch_bundles_empty))
            return null
        }
        return export
    }

    fun executeSelectionExport(target: Uri) = viewModelScope.launch {
        uiSafe(app, R.string.export_patch_selection_fail, "Failed to backup patch selections and options") {
            val selectionExport = selectionBundleForExport()
            clearSelectionAction()
            if (selectionExport == null) return@uiSafe

            withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(target, "wt")!!.use {
                    Json.Default.encodeToStream(selectionExport, it)
                }
            }
            app.toast(app.getString(R.string.export_patch_selection_success))
        }
    }

    fun executeSelectionExport(target: Path) = viewModelScope.launch {
        uiSafe(app, R.string.export_patch_selection_fail, "Failed to backup patch selections and options") {
            val selectionExport = selectionBundleForExport()
            clearSelectionAction()
            if (selectionExport == null) return@uiSafe

            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.newOutputStream(target).use {
                    Json.Default.encodeToStream(selectionExport, it)
                }
            }
            app.toast(app.getString(R.string.export_patch_selection_success))
        }
    }

    fun executeSelectionExportAllBundles(target: Uri) = viewModelScope.launch {
        uiSafe(app, R.string.export_patch_selection_fail, "Failed to backup patch selections and options") {
            val exportFile = selectionsForExport()
            clearSelectionAction()
            if (exportFile == null) return@uiSafe

            withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(target, "wt")!!.use {
                    Json.Default.encodeToStream(exportFile, it)
                }
            }
            app.toast(app.getString(R.string.export_patch_selection_success))
        }
    }

    fun executeSelectionExportAllBundles(target: Path) = viewModelScope.launch {
        uiSafe(app, R.string.export_patch_selection_fail, "Failed to backup patch selections and options") {
            val exportFile = selectionsForExport()
            clearSelectionAction()
            if (exportFile == null) return@uiSafe

            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.newOutputStream(target).use {
                    Json.Default.encodeToStream(exportFile, it)
                }
            }
            app.toast(app.getString(R.string.export_patch_selection_success))
        }
    }

    private suspend fun restoreSelectionBundle(bundleUid: Int, backup: PatchSelectionBundleExport) {
        selectionRepository.import(bundleUid, backup.selection, backup.editedBuilds.orEmpty())
        backup.options?.let { optionsRepository.import(bundleUid, it) }
    }

    private suspend fun importPatchSelectionExportFile(
        exportFile: PatchSelectionExportFile,
        onToast: (String) -> Unit = { app.toast(it) },
        conflicts: Set<String> = emptySet()
    ) {
        require(exportFile.version in 1..2) { "Unsupported patch selection backup version" }
        val bundles = patchBundleRepository.sources.first()
        val byEndpoint = bundles.remoteBundleIndex().forRecordRestore(exportFile.bundles.mapNotNull { it.source })

        val targets = exportFile.selectionRestoreTargets(conflicts) { bundleExport ->
            findImportedBundle(
                bundleExport.source, bundleExport.name, bundleExport.displayName, bundles, byEndpoint
            )?.uid
        }
        val skipped = exportFile.bundles.size - targets.size
        for ((uid, bundleExport) in targets) restoreSelectionBundle(uid, bundleExport)

        val message = app.getString(R.string.import_patch_selection_success)
        onToast(
            if (skipped == 0) message
            else "$message, ${app.getString(R.string.import_result_with_skipped, skipped)}"
        )
    }

    private fun List<PatchBundleSource>.remoteBundleIndex(): Map<String, PatchBundleSource> =
        mapNotNull { bundle ->
            bundle.asRemoteOrNull?.endpoint?.let(::bundleEndpointIdentity)?.takeIf(String::isNotBlank)
                ?.let { endpoint -> endpoint to bundle }
        }.toLegacyAwareBundleIndex()

    /**
     * The installed bundle a backup entry belongs to: by source address when it has one, otherwise
     * the single local bundle with a matching name.
     */
    private fun findImportedBundle(
        source: String?,
        name: String,
        displayName: String?,
        bundles: List<PatchBundleSource>,
        byEndpoint: Map<String, PatchBundleSource?>
    ): PatchBundleSource? {
        val endpoint = source?.let(::bundleEndpointIdentity)?.takeIf(String::isNotBlank)
        return if (endpoint != null) {
            byEndpoint[endpoint]
        } else {
            bundles.singleOrNull { it.asRemoteOrNull == null && bundleNamesMatch(name, displayName, it) }
        }
    }

    private suspend fun buildManagerSettingsExportFile() =
        managerSettingsBackup(app, preferencesManager, patchBundleRepository)

    /**
     * Restores backed-up section states onto the bundles installed here. Bundles the backup doesn't
     * cover keep their current states, as does everything when a backup predates section states.
     * They're only display state, so a failure is logged and the rest of the import carries on.
     */
    private suspend fun importPatchSectionStates(
        states: List<PatchSectionStateExport>?,
        settings: PreferencesManager.SettingsSnapshot
    ) {
        if (states == null) return
        try {
            val bundles = patchBundleRepository.sources.first()
            val byEndpoint = bundles.remoteBundleIndex().forRecordRestore(states.mapNotNull { it.bundleSource })
            val restored = states.mapNotNull { state ->
                val bundle = findImportedBundle(
                    state.bundleSource, state.bundleName, state.bundleDisplayName, bundles, byEndpoint
                ) ?: return@mapNotNull null
                bundle.uid to patchSectionKey(state.packageName, bundle.uid, state.sectionId)
            }
            preferencesManager.importPatchSectionOverrides(
                overrides = restored.mapTo(mutableSetOf()) { it.second },
                restoredBundleUids = restored.mapTo(mutableSetOf()) { it.first },
                backupExpandsCategories = settings.patchSelectionExpandCategories
                    ?: preferencesManager.patchSelectionExpandCategories.default
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(tag, "Failed to restore patch section states", error)
        }
    }

    private suspend fun buildPatchSelectionBundleExport(
        bundle: PatchBundleSource
    ): PatchSelectionBundleExport = patchSelectionBundleBackup(bundle, selectionRepository, optionsRepository)

    private suspend fun buildPatchSelectionExportFile(): PatchSelectionExportFile =
        patchSelectionBackup(patchBundleRepository, selectionRepository, optionsRepository)

    private fun decodeSelectionBundleImport(
        rawJson: String,
        source: PatchBundleSource
    ): DecodedPatchSelectionBundleImport {
        return runCatching {
            DecodedPatchSelectionBundleImport(
                export = tolerantJson.decodeFromString<PatchSelectionBundleExport>(rawJson),
                isLegacySelectionOnly = false
            )
        }.getOrElse { bundleDecodeError ->
            val selection = runCatching {
                tolerantJson.decodeFromString<SerializedSelection>(rawJson)
            }.getOrElse {
                throw bundleDecodeError
            }

            DecodedPatchSelectionBundleImport(
                export = PatchSelectionBundleExport(
                    bundleUid = source.uid,
                    name = source.name,
                    displayName = source.displayName,
                    source = source.asRemoteOrNull?.endpoint,
                    selection = selection,
                    options = null
                ),
                isLegacySelectionOnly = true
            )
        }
    }

    private suspend fun validateSelectionBundleImportTarget(
        decodedImport: DecodedPatchSelectionBundleImport,
        source: PatchBundleSource
    ) {
        if (decodedImport.isLegacySelectionOnly) return
        if (decodedImport.export.matchesSelectedBundle(source)) return

        throw IllegalArgumentException("Backup file belongs to a different patch bundle")
    }

    private suspend fun PatchSelectionBundleExport.matchesSelectedBundle(
        source: PatchBundleSource
    ): Boolean {
        val exportEndpoint = this.source?.let(::bundleEndpointIdentity)?.takeIf(String::isNotBlank)
        val selectedEndpoint = source.asRemoteOrNull?.endpoint?.let(::bundleEndpointIdentity)?.takeIf(String::isNotBlank)
        if (exportEndpoint != null || selectedEndpoint != null) {
            if (exportEndpoint == null || selectedEndpoint == null) return false
            val installed = patchBundleRepository.sources.first().remoteBundleIndex().forBackupRestore()
            return matchesRemoteSelection(selectedEndpoint, installed[exportEndpoint]?.uid == source.uid)
        }

        return bundleNamesMatch(name, displayName, source)
    }

    /** Whether a backup entry called [name] or [displayName] names the local bundle [source]. */
    private fun bundleNamesMatch(
        name: String,
        displayName: String?,
        source: PatchBundleSource
    ): Boolean {
        val exportNames = setOfNotNull(name, displayName)
            .map { it.normalizedBundleIdentifier() }
            .filter(String::isNotBlank)
            .toSet()
        val selectedNames = buildSet {
            add(source.name.normalizedBundleIdentifier())
            add(source.displayTitle.normalizedBundleIdentifier())
            source.patchBundle?.manifestAttributes?.name
                ?.trim()
                ?.takeIf(String::isNotBlank)
                ?.let { add(it.normalizedBundleIdentifier()) }
        }

        return exportNames.isNotEmpty() && exportNames.any(selectedNames::contains)
    }

    private fun String.normalizedBundleIdentifier() = trim().lowercase()

    fun selectBundle(bundle: PatchBundleSource) {
        selectedBundle = bundle
    }

    fun clearSelectionAction() {
        selectionAction = null
        selectedBundle = null
        clearPreparedExport()
    }

    fun importSelectionForBundle() = clearSelectionAction().also {
        selectionAction = SelectionAction.ImportBundle
    }

    fun importSelectionAllBundles() = clearSelectionAction().also {
        selectionAction = SelectionAction.ImportAllBundles
    }

    fun exportSelectionForBundle() = viewModelScope.launch {
        clearSelectionAction()
        uiSafe(app, R.string.export_patch_selection_fail, "Failed to prepare bundle selection export") {
            if (patchBundleRepository.sources.first().isEmpty()) {
                app.toast(app.getString(R.string.export_patch_bundles_empty))
                return@uiSafe
            }
            selectionAction = SelectionAction.ExportBundle
        }
    }

    fun exportSelectionAllBundles() = clearSelectionAction().also {
        selectionAction = SelectionAction.ExportAllBundles
    }

    private fun buildPatchBundleImportMessage(
        imported: Int,
        updated: Int,
        skipped: Int
    ) = buildImportResultMessage(
        imported = imported,
        updated = updated,
        skipped = skipped,
        importedQuantity = R.plurals.import_patch_bundles_success_quantity,
        importedPartialQuantity = R.plurals.import_patch_bundles_partial_quantity,
        updatedQuantity = R.plurals.import_patch_bundles_updated_quantity,
        updatedPartialQuantity = R.plurals.import_patch_bundles_updated_partial_quantity,
        skippedQuantity = R.plurals.import_patch_bundles_skipped_quantity,
        none = R.string.import_patch_bundles_none
    )

    private fun buildPatchProfileImportMessage(
        imported: Int,
        updated: Int,
        skipped: Int
    ) = buildImportResultMessage(
        imported = imported,
        updated = updated,
        skipped = skipped,
        importedQuantity = R.plurals.import_patch_profiles_success_quantity,
        importedPartialQuantity = R.plurals.import_patch_profiles_partial_quantity,
        updatedQuantity = R.plurals.import_patch_profiles_updated_quantity,
        updatedPartialQuantity = R.plurals.import_patch_profiles_updated_partial_quantity,
        skippedQuantity = R.plurals.import_patch_profiles_skipped_quantity,
        none = R.string.import_patch_profiles_none
    )

    private fun buildImportResultMessage(
        imported: Int,
        updated: Int,
        skipped: Int,
        importedQuantity: Int,
        importedPartialQuantity: Int,
        updatedQuantity: Int,
        updatedPartialQuantity: Int,
        skippedQuantity: Int,
        none: Int
    ): String {
        val resources = app.resources
        val importedText = {
            resources.getQuantityString(importedQuantity, imported, imported)
        }
        val updatedText = {
            resources.getQuantityString(updatedQuantity, updated, updated)
        }
        val skippedText = {
            app.getString(R.string.import_result_with_skipped, skipped)
        }
        return when {
            imported > 0 && updated > 0 && skipped > 0 ->
                "${importedText()}, ${updatedText().replaceFirstChar { it.lowercase() }}, ${skippedText()}"
            imported > 0 && updated > 0 ->
                "${importedText()}, ${updatedText().replaceFirstChar { it.lowercase() }}"
            imported > 0 && skipped > 0 -> resources.getQuantityString(
                importedPartialQuantity,
                imported,
                imported,
                skipped
            )
            imported > 0 -> importedText()
            updated > 0 && skipped > 0 -> resources.getQuantityString(
                updatedPartialQuantity,
                updated,
                updated,
                skipped
            )
            updated > 0 -> updatedText()
            skipped > 0 -> resources.getQuantityString(skippedQuantity, skipped, skipped)
            else -> app.getString(none)
        }
    }

    fun importPatchBundles(
        source: Uri,
        onToast: (String) -> Unit = { app.toast(it) }
    ) = viewModelScope.launch {
        withContext(NonCancellable) {
            uiSafe(app, R.string.import_patch_bundles_fail, "Failed to import patch bundles") {
                val exportFile = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(source)!!.use {
                        tolerantJson.decodeFromStream<PatchBundleExportFile>(it)
                    }
                }
                importPatchBundleExportFile(exportFile, onToast)
            }
        }
    }

    private suspend fun importPatchBundleExportFile(
        exportFile: PatchBundleExportFile,
        onToast: (String) -> Unit
    ): Set<String> {
        // Only an explicit legacy bundle entry is imported; settings never add sources.
        val candidates = exportFile.bundles.mapNotNull { it.asUserManagedBundle()?.withPortableHistory() }
        val summary = app.withRepeatingToast(
            R.string.import_patch_bundles_in_progress,
            repeatIntervalMillis = 1_750L
        ) {
            val importActive = AtomicBoolean(true)
            try {
                withContext(Dispatchers.Default) {
                    val initialSources = patchBundleRepository.sources.first()
                        .mapNotNull { it.asRemoteOrNull }
                    val savedSources = candidates.mapTo(mutableSetOf()) { it.endpoint.trim() }
                    val endpointToSource = initialSources.associateBy { it.endpoint }
                        .forBackupRestore(savedSources).toMutableMap()
                    val conflicts = candidates.conflictingBundleEndpoints { endpointToSource[it]?.endpoint }
                    val importedBundles = candidates.filterNot { it.endpoint.trim() in conflicts }
                    val importedEndpoints = importedBundles
                        .map { it.endpoint.trim() }
                        .filter { it.isNotBlank() }
                        .toSet()

                    var createdCount = 0
                    var updatedCount = 0
                    var skippedCount = candidates.size - importedBundles.size
                    val pendingEnabledUpdates = LinkedHashMap<Int, Boolean>()
                    val pendingReleaseSettings =
                        LinkedHashMap<Int, RepositoryBundleSettings>()
                    val total = importedBundles.size.coerceAtLeast(1)
                    var processed = 0

                    for (snapshot in importedBundles) {
                        val endpoint = snapshot.endpoint.trim()
                        val snapshotEnabled = snapshot.enabled
                        val displayName = snapshot.displayName?.trim().takeUnless { it.isNullOrBlank() }
                        val snapshotName = snapshot.name.trim().takeUnless { it.isBlank() }
                        val bundleLabel = bundleImportLabel(
                            endpoint,
                            (displayName ?: snapshotName)?.takeUnless {
                                it == app.getString(R.string.patches_name_fallback)
                            }
                        )

                        fun setImportProgress(
                            phase: PatchBundleRepository.BundleImportPhase,
                            bytesRead: Long = 0L,
                            bytesTotal: Long? = null,
                        ) {
                            if (!importActive.get()) return
                            patchBundleRepository.setBundleImportProgress(
                                PatchBundleRepository.ImportProgress(
                                    processed = processed,
                                    total = total,
                                    currentBundleName = bundleLabel.takeIf { it.isNotBlank() },
                                    phase = phase,
                                    bytesRead = bytesRead,
                                    bytesTotal = bytesTotal,
                                )
                            )
                        }

                        fun finishImportItem() {
                            if (!importActive.get()) return
                            processed += 1
                            patchBundleRepository.setBundleImportProgress(
                                PatchBundleRepository.ImportProgress(processed, total)
                            )
                        }

                        setImportProgress(PatchBundleRepository.BundleImportPhase.Processing)
                        if (endpoint.isBlank() || (endpoint in endpointToSource && endpointToSource[endpoint] == null)) {
                            skippedCount += 1
                            finishImportItem()
                            continue
                        }

                        val targetDisplayName =
                            snapshot.displayName?.takeUnless { it.isBlank() }
                        val current = endpointToSource[endpoint]
                        if (current != null) {
                            var changed = false
                            var effectiveCurrent = current
                            val normalizedDisplayName =
                                current.displayName?.takeUnless { it.isBlank() }
                            if (normalizedDisplayName != targetDisplayName) {
                                val result =
                                    patchBundleRepository.setDisplayName(current.uid, targetDisplayName)
                                if (result == PatchBundleRepository.DisplayNameUpdateResult.SUCCESS) {
                                    changed = true
                                }
                            }
                            if (current.autoUpdate != snapshot.autoUpdate) {
                                with(patchBundleRepository) {
                                    current.setAutoUpdate(snapshot.autoUpdate)
                                }
                                changed = true
                            }
                            if (current.searchUpdate != snapshot.searchUpdate) {
                                with(patchBundleRepository) {
                                    current.setSearchUpdate(snapshot.searchUpdate)
                                }
                                changed = true
                            }
                            val repositoryBundle = current as? JsonPatchBundle
                            if (repositoryBundle != null) {
                                val previousSettings = repositoryBundle.repositorySettings
                                val restoredSettings = snapshot.restoredReleaseSettings(previousSettings)
                                if (restoredSettings != previousSettings) {
                                    pendingReleaseSettings[current.uid] = previousSettings
                                    effectiveCurrent = with(patchBundleRepository) {
                                        repositoryBundle.restoreRepositorySettings(restoredSettings)
                                    }
                                    changed = true
                                }
                            }
                            if (current.enabled != snapshotEnabled) {
                                pendingEnabledUpdates[current.uid] = snapshotEnabled
                                changed = true
                            }
                            val needsCreatedAtUpdate = snapshot.createdAt != null && snapshot.createdAt != current.createdAt
                            val needsUpdatedAtUpdate = snapshot.updatedAt != null && snapshot.updatedAt != current.updatedAt
                            if (needsCreatedAtUpdate || needsUpdatedAtUpdate) {
                                patchBundleRepository.updateTimestamps(
                                    current,
                                    snapshot.createdAt,
                                    snapshot.updatedAt
                                )
                                changed = true
                            }
                            if (snapshot.changelogHistory.isNotEmpty()) {
                                val restored = patchBundleRepository.restoreChangelogHistory(
                                    effectiveCurrent, snapshot.changelogHistory
                                )
                                if (restored) changed = true
                            }
                            if (changed) {
                                updatedCount += 1
                            } else {
                                skippedCount += 1
                            }
                            finishImportItem()
                            continue
                        }

                        try {
                            setImportProgress(PatchBundleRepository.BundleImportPhase.Downloading)
                            patchBundleRepository.createRemote(
                                endpoint,
                                snapshot.searchUpdate,
                                snapshot.autoUpdate,
                                usePrereleases = snapshot.usePrereleases == true,
                                useLatest = snapshot.useLatest == true,
                                useSpecificVersion = snapshot.useSpecificVersion == true,
                                selectedVersion = snapshot.selectedVersion,
                                createdAt = snapshot.createdAt,
                                updatedAt = snapshot.updatedAt,
                                importLabel = bundleLabel,
                                onProgress = { bytesRead, bytesTotal ->
                                    setImportProgress(
                                        phase = PatchBundleRepository.BundleImportPhase.Downloading,
                                        bytesRead = bytesRead,
                                        bytesTotal = bytesTotal,
                                    )
                                },
                            )
                        } catch (error: Exception) {
                            Log.e(tag, "Failed to import patch bundle $endpoint", error)
                            skippedCount += 1
                            finishImportItem()
                            continue
                        }

                        setImportProgress(PatchBundleRepository.BundleImportPhase.Finalizing)
                        val created = withTimeoutOrNull(15_000) {
                            patchBundleRepository.sources
                                .map { sources -> sources.mapNotNull { it.asRemoteOrNull } }
                                .first { sources -> sources.any { it.endpoint == endpoint } }
                                .first { it.endpoint == endpoint }
                        }
                        if (created == null) {
                            skippedCount += 1
                            finishImportItem()
                            continue
                        }

                        createdCount += 1
                        endpointToSource[endpoint] = created

                        if (created.displayName != targetDisplayName) {
                            patchBundleRepository.setDisplayName(created.uid, targetDisplayName)
                        }
                        if (created.autoUpdate != snapshot.autoUpdate) {
                            with(patchBundleRepository) {
                                created.setAutoUpdate(snapshot.autoUpdate)
                            }
                        }
                        if (created.enabled != snapshotEnabled) {
                            pendingEnabledUpdates[created.uid] = snapshotEnabled
                        }
                        if (snapshot.changelogHistory.isNotEmpty()) {
                            patchBundleRepository.restoreChangelogHistory(
                                created,
                                snapshot.changelogHistory
                            )
                        }

                        finishImportItem()
                    }

                    if (pendingEnabledUpdates.isNotEmpty()) {
                        patchBundleRepository.setEnabledStates(pendingEnabledUpdates)
                    }

                    val orderedSnapshots = importedBundles
                        .mapIndexed { index, snapshot -> snapshot to index }
                        .sortedWith(
                            compareBy<Pair<PatchBundleSnapshot, Int>> { pair ->
                                pair.first.position ?: Int.MAX_VALUE
                            }.thenBy { pair -> pair.second }
                        )

                    if (orderedSnapshots.isNotEmpty()) {
                        val latestSources = patchBundleRepository.sources.first()
                        val endpointToUid = latestSources
                            .mapNotNull { source ->
                                source.asRemoteOrNull?.let { remote -> remote.endpoint to remote.uid }
                            }
                            .toMap().forBackupRestore(savedSources)
                        val desiredOrder = orderedSnapshots.mapNotNull { (snapshot, _) ->
                            endpointToUid[snapshot.endpoint.trim()]
                        }
                        if (desiredOrder.isNotEmpty()) {
                            patchBundleRepository.reorderBundles(desiredOrder)
                        }
                    }

                    val changedReleaseUids = pendingReleaseSettings.keys
                    val downloadableReleaseUids = patchBundleRepository.sources.first()
                        .filterIsInstance<JsonPatchBundle>()
                        .filter { it.uid in changedReleaseUids &&
                            (!it.useSpecificVersion || it.selectedVersion != null) }
                        .map { it.uid }.toSet()
                    if (downloadableReleaseUids.isNotEmpty()) {
                        val updatedChannels = mutableSetOf<Int>()
                        try {
                            val updated = patchBundleRepository.updateNow(
                                force = true,
                                onBundleUpdated = { bundle, _, _ -> updatedChannels += bundle.uid },
                                predicate = { it.uid in downloadableReleaseUids }
                            )
                            check(updated && updatedChannels.containsAll(downloadableReleaseUids)) {
                                "Could not download the imported patch bundle release channels"
                            }
                        } finally {
                            // Restore all release preferences together so a failed import can be retried.
                            val sources = patchBundleRepository.sources.first().associateBy { it.uid }
                            downloadableReleaseUids.forEach { uid ->
                                if (uid in updatedChannels) return@forEach
                                val source = sources[uid] as? JsonPatchBundle ?: return@forEach
                                val previous = pendingReleaseSettings[uid] ?: return@forEach
                                with(patchBundleRepository) {
                                    source.restoreRepositorySettings(previous)
                                }
                            }
                        }
                    }

                    val importedUids = importedEndpoints.mapNotNullTo(mutableSetOf()) { endpointToSource[it]?.uid }
                    val missingRemotes = patchBundleRepository.sources.first()
                        .mapNotNull { it.asRemoteOrNull }
                        .filter { remote ->
                            remote.uid in importedUids &&
                                remote.state is PatchBundleSource.State.Missing
                        }
                    if (missingRemotes.isNotEmpty()) {
                        patchBundleRepository.update(*missingRemotes.toTypedArray())
                    }

                    PatchBundleImportSummary(createdCount, updatedCount, skippedCount, conflicts)
                }
            } finally {
                importActive.set(false)
                patchBundleRepository.setBundleImportProgress(null)
            }
        }

        onToast(
            buildPatchBundleImportMessage(
                imported = summary.created,
                updated = summary.updated,
                skipped = summary.skipped
            )
        )
        return summary.conflicts
    }

    private suspend fun buildPatchBundleExportResult(): PatchBundleExportResult =
        patchBundlesBackup(patchBundleRepository)

    fun exportPatchBundles(target: Uri) = viewModelScope.launch {
        uiSafe(app, R.string.export_patch_bundles_fail, "Failed to export patch bundles") {
            val result = patchBundlesForExport() ?: return@uiSafe

            withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(target, "wt")!!.use {
                    Json.Default.encodeToStream(result.exportFile, it)
                }
            }

            val message = if (result.hasLocalSources) {
                R.plurals.export_patch_bundles_partial_quantity
            } else {
                R.plurals.export_patch_bundles_success_quantity
            }

            app.toast(app.resources.getQuantityString(message, result.exportedCount, result.exportedCount))
        }
    }

    fun exportPatchBundles(target: Path) = viewModelScope.launch {
        uiSafe(app, R.string.export_patch_bundles_fail, "Failed to export patch bundles") {
            val result = patchBundlesForExport() ?: return@uiSafe

            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.newOutputStream(target).use {
                    Json.Default.encodeToStream(result.exportFile, it)
                }
            }

            val message = if (result.hasLocalSources) {
                R.plurals.export_patch_bundles_partial_quantity
            } else {
                R.plurals.export_patch_bundles_success_quantity
            }

            app.toast(app.resources.getQuantityString(message, result.exportedCount, result.exportedCount))
        }
    }

    fun importPatchBundles(
        source: Path,
        onToast: (String) -> Unit = { app.toast(it) }
    ) = importPatchBundles(Uri.fromFile(source.toFile()), onToast)

    fun importPatchProfiles(
        source: Uri,
        onToast: (String) -> Unit = { app.toast(it) }
    ) = viewModelScope.launch {
        withContext(NonCancellable) {
            uiSafe(app, R.string.import_patch_profiles_fail, "Failed to import patch profiles") {
                val exportFile = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(source)!!.use {
                        tolerantJson.decodeFromStream<PatchProfileExportFile>(it)
                    }
                }
                importPatchProfileExportFile(exportFile, onToast)
            }
        }
    }

    private suspend fun importPatchProfileExportFile(
        exportFile: PatchProfileExportFile,
        onToast: (String) -> Unit,
        conflicts: Set<String> = emptySet()
    ) {
        val entries = exportFile.profiles.filter { it.name.isNotBlank() && it.packageName.isNotBlank() }
        if (entries.isEmpty()) {
            onToast(app.getString(R.string.import_patch_profiles_none))
            return
        }

        val sourcesSnapshot = patchBundleRepository.sources.first()
        val signatureSnapshot = patchBundleRepository.allBundlesInfoFlow.first().toSignatureMap()
        val sources = sourcesSnapshot.remoteBundleIndex()
        val installed = sources.mapValues { it.value.uid }
        val aliases = sources.withBundleExportAliases()
        val remappedEntries = entries.restorableProfiles(installed, conflicts).map { entry ->
            val remappedPayload = entry.payload.bindImportedBundleAliases(aliases)
                .remapLocalBundles(sourcesSnapshot, signatureSnapshot)
            if (remappedPayload === entry.payload) entry else entry.copy(payload = remappedPayload)
        }

        val result = patchProfileRepository.importProfiles(remappedEntries)
        onToast(
            buildPatchProfileImportMessage(
                imported = result.imported,
                updated = result.updated,
                skipped = result.skipped + (entries.size - remappedEntries.size)
            )
        )
    }

    fun importPatchProfiles(
        source: Path,
        onToast: (String) -> Unit = { app.toast(it) }
    ) = importPatchProfiles(Uri.fromFile(source.toFile()), onToast)

    fun exportPatchProfiles(target: Uri) = viewModelScope.launch {
        uiSafe(app, R.string.export_patch_profiles_fail, "Failed to export patch profiles") {
            val profiles = profilesForExport() ?: return@uiSafe

            withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(target, "wt")!!.use {
                    Json.Default.encodeToStream(PatchProfileExportFile(profiles), it)
                }
            }

            app.toast(
                app.resources.getQuantityString(
                    R.plurals.export_patch_profiles_success_quantity,
                    profiles.size,
                    profiles.size
                )
            )
        }
    }

    fun exportPatchProfiles(target: Path) = viewModelScope.launch {
        uiSafe(app, R.string.export_patch_profiles_fail, "Failed to export patch profiles") {
            val profiles = profilesForExport() ?: return@uiSafe

            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.newOutputStream(target).use {
                    Json.Default.encodeToStream(PatchProfileExportFile(profiles), it)
                }
            }

            app.toast(
                app.resources.getQuantityString(
                    R.plurals.export_patch_profiles_success_quantity,
                    profiles.size,
                    profiles.size
                )
            )
        }
    }

    fun importManagerSettings(
        source: Uri,
        onToast: (String) -> Unit = { app.toast(it) }
    ) = viewModelScope.launch {
        if (settingsImportPending || !settingsImportMutex.tryLock()) return@launch
        isImportingManagerSettings = true
        try {
            withContext(NonCancellable) {
                uiSafe(app, R.string.import_manager_settings_fail, "Failed to import manager settings") {
                    val exportFile = withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(source)!!.use {
                            tolerantJson.decodeFromStream<ManagerSettingsExportFile>(it)
                        }
                    }
                    require(exportFile.version == 1) { "Unsupported manager settings backup version" }
                    val previousSettings = preferencesManager.exportSettings()
                    applyImportedManagerSettings(exportFile.settings, previousSettings)
                    try {
                        AutoBackupWorker.importSettings(
                            app, exportFile.autoBackup, exportFile.autoBackupFolder, exportFile.autoBackupRetention
                        )
                        importPatchSectionStates(exportFile.patchSectionStates, exportFile.settings)
                        refreshImportedRepositories(exportFile.settings, previousSettings)
                    } finally {
                        // Settings are already saved even if a later import step fails.
                        finishManagerSettingsImport(previousSettings)
                    }
                    onToast(app.getString(R.string.import_manager_settings_success))
                }
            }
        } finally {
            isImportingManagerSettings = false
            settingsImportMutex.unlock()
        }
    }

    private suspend fun applyImportedManagerSettings(
        settings: PreferencesManager.SettingsSnapshot,
        previousSettings: PreferencesManager.SettingsSnapshot
    ) {
        val autoPatchEnabled = settings.autoPatchEnabled ?: previousSettings.autoPatchEnabled ?: false
        val deferred = if (autoPatchEnabled && !app.hasNotificationPermission()) {
            PreferencesManager.SettingsSnapshot(
                autoPatchEnabled = true,
                autoPatchInstallWithShizuku = settings.autoPatchInstallWithShizuku
                    ?: previousSettings.autoPatchInstallWithShizuku ?: false,
                autoPatchUninstallOnConflictWithShizuku = settings.autoPatchUninstallOnConflictWithShizuku
                    ?: previousSettings.autoPatchUninstallOnConflictWithShizuku ?: false
            )
        } else null
        // Activity resume checks disable automatic patching without notification permission.
        // Save the intended Shizuku settings, but enable automatic patching only after permission.
        val importedSettings = deferred?.let {
            settings.copy(
                autoPatchEnabled = false,
                autoPatchInstallWithShizuku = it.autoPatchInstallWithShizuku,
                autoPatchUninstallOnConflictWithShizuku = it.autoPatchUninstallOnConflictWithShizuku
            )
        } ?: settings
        patcherRuntimePluginRepository.importSettingsWithRuntimeRestore(importedSettings) { prepared, restore ->
            preferencesManager.importSettings(prepared, restoreRuntimes = restore)
        }
        // Discover keeps its browsing state in memory and an import only recreates the activity, so
        // apply the imported flag there too. The store then saves its whole current state.
        settings.patchBundleDiscoveryFiltersExpanded?.let { expanded ->
            discoveryStateStore.update { it.copy(filtersExpanded = expanded) }
        }
        deferredImportedAutoPatchSettings = deferred
    }

    private suspend fun finishManagerSettingsImport(
        previousSettings: PreferencesManager.SettingsSnapshot
    ) {
        val permissionRequest = buildImportedPermissionRequest(previousSettings)
        val notificationPermissionPending =
            permissionRequest?.needsNotificationPermission == true
        val autoPatchPermissionPending = importedPermissionsDeferAutoPatchWork(
            needsNotificationPermission = notificationPermissionPending,
            needsShizukuPermission = permissionRequest?.needsShizukuPermission == true
        )
        if (notificationPermissionPending) {
            suspendImportedPeriodicWork()
        } else {
            syncImportedPeriodicWork()
        }
        if (autoPatchPermissionPending) {
            AutoPatchWorker.cancel(app)
        } else {
            syncImportedAutoPatchWork()
        }
        restartAfterSettingsImport = true
        importedPermissionRequest = permissionRequest
        completeImportedSettingsRestart()
    }

    fun importManagerSettings(
        source: Path,
        onToast: (String) -> Unit = { app.toast(it) }
    ) = importManagerSettings(Uri.fromFile(source.toFile()), onToast)

    fun exportManagerSettings(target: Uri) = viewModelScope.launch {
        uiSafe(app, R.string.export_manager_settings_fail, "Failed to export manager settings") {
            val exportFile = buildManagerSettingsExportFile()

            withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(target, "wt")!!.use { output ->
                    Json.Default.encodeToStream(exportFile, output)
                }
            }

            app.toast(app.getString(R.string.export_manager_settings_success))
        }
    }

    fun exportManagerSettings(target: Path) = viewModelScope.launch {
        uiSafe(app, R.string.export_manager_settings_fail, "Failed to export manager settings") {
            val exportFile = buildManagerSettingsExportFile()

            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.newOutputStream(target).use { output ->
                    Json.Default.encodeToStream(exportFile, output)
                }
            }

            app.toast(app.getString(R.string.export_manager_settings_success))
        }
    }

    fun exportEverything(target: Path) = viewModelScope.launch {
        uiSafe(app, R.string.export_everything_fail, "Failed to export all data") {
            val exportFile = buildEverythingExportFile()

            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.newOutputStream(target).use { output ->
                    Json.Default.encodeToStream(exportFile, output)
                }
            }

            app.toast(app.getString(R.string.export_everything_success))
        }
    }

    private suspend fun buildEverythingExportFile(): EverythingExportFile = everythingBackup(
        app, preferencesManager, patchBundleRepository, patchProfileRepository, selectionRepository, optionsRepository
    )

    private suspend fun rollbackImportedNotificationSettings(
        rollback: ImportedNotificationRollback?
    ) {
        if (rollback == null) return

        preferencesManager.importSettings(
            PreferencesManager.SettingsSnapshot(
                announcementPushNotificationInterval = rollback.announcementInterval,
                backgroundRuntimeUpdateInterval = rollback.runtimeInterval,
                autoClearCacheInterval = rollback.autoClearCacheInterval,
                searchForUpdatesBackgroundInterval = rollback.bundleInterval,
                searchForManagerUpdatesBackgroundInterval = rollback.managerInterval,
                bundleUpdateDeliveryMode = rollback.deliveryMode,
                autoPatchEnabled = rollback.autoPatchEnabled,
                autoPatchInstallWithShizuku = rollback.autoPatchInstallWithShizuku,
                autoPatchUninstallOnConflictWithShizuku = rollback.autoPatchUninstallOnConflictWithShizuku,
                autoPatchInterval = rollback.autoPatchInterval,
                autoPatchRequiresCharging = rollback.autoPatchRequiresCharging
            )
        )
    }

    private suspend fun syncImportedPeriodicWork() {
        workerRepository.scheduleRuntimeUpdateWork(preferencesManager.backgroundRuntimeUpdateInterval.get())
        workerRepository.scheduleBundleUpdateNotificationWork(
            preferencesManager.searchForUpdatesBackgroundInterval.get()
        )
        workerRepository.scheduleManagerUpdateNotificationWork(
            preferencesManager.searchForManagerUpdatesBackgroundInterval.get()
        )
        workerRepository.scheduleAnnouncementNotificationWork(
            if (preferencesManager.announcementSystemEnabled.get()) {
                preferencesManager.announcementPushNotificationInterval.get()
            } else {
                SearchForUpdatesBackgroundInterval.NEVER
            }
        )
        workerRepository.scheduleAutoClearCacheWork(
            preferencesManager.autoClearCacheInterval.get()
        )
    }

    private fun suspendImportedPeriodicWork() {
        workerRepository.scheduleRuntimeUpdateWork(SearchForUpdatesBackgroundInterval.NEVER)
        workerRepository.scheduleBundleUpdateNotificationWork(
            SearchForUpdatesBackgroundInterval.NEVER
        )
        workerRepository.scheduleManagerUpdateNotificationWork(
            SearchForUpdatesBackgroundInterval.NEVER
        )
        workerRepository.scheduleAnnouncementNotificationWork(
            SearchForUpdatesBackgroundInterval.NEVER
        )
        workerRepository.scheduleAutoClearCacheWork(AutoClearCacheInterval.NEVER)
    }

    private suspend fun syncImportedAutoPatchWork() {
        if (preferencesManager.autoPatchEnabled.get()) {
            AutoPatchWorker.schedule(
                app,
                preferencesManager,
                preferencesManager.autoPatchInterval.get(),
                preferencesManager.autoPatchRequiresCharging.get()
            )
        } else {
            AutoPatchWorker.cancel(app)
        }
    }

    private suspend fun refreshImportedRepositories(
        settings: PreferencesManager.SettingsSnapshot,
        previousSettings: PreferencesManager.SettingsSnapshot
    ) {
        if (settings.acknowledgedDownloaderPlugins != null ||
            settings.downloaderPluginSourcesJson != null ||
            settings.trustedApkDownloadHelpersJson != null
        ) {
            downloaderPluginRepository.reload()
            try {
                downloaderPluginRepository.updateCheck()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(tag, "Failed to update imported downloader plugins", error)
            }
        }
        if (settings.patcherRuntimePluginSourcesJson == null &&
            (settings.acknowledgedPatcherRuntimePlugins != null || settings.trustedPatcherRuntimePluginsJson != null)
        ) {
            patcherRuntimePluginRepository.reload()
        }
        patchBundleRepository.reload()
    }


    private suspend fun buildImportedPermissionRequest(
        previousSettings: PreferencesManager.SettingsSnapshot
    ): ImportedPermissionRequest? {
        val needsStoragePermission = preferencesManager.useCustomFilePicker.get()
        val bundleInterval = preferencesManager.searchForUpdatesBackgroundInterval.get()
        val managerInterval = preferencesManager.searchForManagerUpdatesBackgroundInterval.get()
        val announcementInterval = if (preferencesManager.announcementSystemEnabled.get()) {
            preferencesManager.announcementPushNotificationInterval.get()
        } else {
            SearchForUpdatesBackgroundInterval.NEVER
        }
        val autoClearCacheInterval = preferencesManager.autoClearCacheInterval.get()
        val deliveryMode = preferencesManager.bundleUpdateDeliveryMode.get()
        val deferred = deferredImportedAutoPatchSettings
        val autoPatchEnabled = deferred?.autoPatchEnabled ?: preferencesManager.autoPatchEnabled.get()
        val shizukuAutoInstallEnabled =
            preferencesManager.autoInstallWithShizuku.get()
        val shizukuAutoPatchInstallEnabled = deferred?.autoPatchInstallWithShizuku
            ?: preferencesManager.autoPatchInstallWithShizuku.get()
        val shizukuAutoPatchConflictUninstallEnabled = deferred?.autoPatchUninstallOnConflictWithShizuku
            ?: preferencesManager.autoPatchUninstallOnConflictWithShizuku.get()
        val needsShizukuPermission =
            (shizukuAutoInstallEnabled || shizukuAutoPatchInstallEnabled ||
                preferencesManager.autoUninstallWithShizuku.get() ||
                shizukuAutoPatchConflictUninstallEnabled) &&
            !installerManager.shizukuStatus(
                InstallerManager.InstallTarget.PATCHER
            ).permissionGranted

        val backgroundNotificationsEnabled = importedBackgroundWorkNeedsNotifications(
            runtimeInterval = preferencesManager.backgroundRuntimeUpdateInterval.get(),
            bundleInterval = bundleInterval,
            managerInterval = managerInterval,
            announcementInterval = announcementInterval,
            autoClearCacheInterval = autoClearCacheInterval,
            deliveryMode = deliveryMode,
            autoPatchEnabled = autoPatchEnabled
        )

        return ImportedPermissionRequest(
            needsStoragePermission = needsStoragePermission,
            needsNotificationPermission = backgroundNotificationsEnabled,
            needsShizukuPermission = needsShizukuPermission,
            notificationRollback = if (backgroundNotificationsEnabled) {
                ImportedNotificationRollback(
                    runtimeInterval = previousSettings.backgroundRuntimeUpdateInterval
                        ?: SearchForUpdatesBackgroundInterval.NEVER,
                    bundleInterval = previousSettings.searchForUpdatesBackgroundInterval
                        ?: SearchForUpdatesBackgroundInterval.NEVER,
                    managerInterval = previousSettings.searchForManagerUpdatesBackgroundInterval
                        ?: SearchForUpdatesBackgroundInterval.NEVER,
                    announcementInterval = previousSettings.announcementPushNotificationInterval
                        ?: SearchForUpdatesBackgroundInterval.NEVER,
                    autoClearCacheInterval = previousSettings.autoClearCacheInterval
                        ?: AutoClearCacheInterval.NEVER,
                    deliveryMode = previousSettings.bundleUpdateDeliveryMode
                        ?: BundleUpdateDeliveryMode.AUTO,
                    autoPatchEnabled = previousSettings.autoPatchEnabled ?: false,
                    autoPatchInstallWithShizuku = previousSettings.autoPatchInstallWithShizuku ?: false,
                    autoPatchUninstallOnConflictWithShizuku =
                        previousSettings.autoPatchUninstallOnConflictWithShizuku ?: false,
                    autoPatchInterval = previousSettings.autoPatchInterval
                        ?: SearchForUpdatesBackgroundInterval.DAY,
                    autoPatchRequiresCharging =
                        previousSettings.autoPatchRequiresCharging ?: true
                )
            } else {
                null
            },
            shizukuAutoInstallRollback = if (needsShizukuPermission) {
                previousSettings.autoInstallWithShizuku ?: false
            } else {
                null
            },
            shizukuAutoUninstallRollback = if (needsShizukuPermission) {
                previousSettings.autoUninstallWithShizuku ?: false
            } else {
                null
            },
            shizukuAutoPatchInstallRollback = if (needsShizukuPermission) {
                previousSettings.autoPatchInstallWithShizuku ?: false
            } else {
                null
            },
            shizukuAutoPatchConflictUninstallRollback = if (needsShizukuPermission) {
                previousSettings.autoPatchUninstallOnConflictWithShizuku ?: false
            } else {
                null
            }
        ).takeUnless(ImportedPermissionRequest::isEmpty)
    }

    fun exportEverything(target: Uri) = viewModelScope.launch {
        uiSafe(app, R.string.export_everything_fail, "Failed to export all data") {
            val exportFile = buildEverythingExportFile()

            withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(target, "wt")!!.use { output ->
                    Json.Default.encodeToStream(exportFile, output)
                }
            }

            app.toast(app.getString(R.string.export_everything_success))
        }
    }

    fun importEverything(source: Path) = importEverything(Uri.fromFile(source.toFile()))

    fun importEverything(source: Uri) = viewModelScope.launch {
        if (settingsImportPending || !settingsImportMutex.tryLock()) return@launch
        isImportingManagerSettings = true
        try {
            withContext(NonCancellable) {
                uiSafe(app, R.string.import_everything_fail, "Failed to import all data") {
                    val exportFile = withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(source)!!.use {
                            tolerantJson.decodeFromStream<EverythingExportFile>(it)
                        }
                    }
                    require(exportFile.version == 1) { "Unsupported backup version" }
                    require(exportFile.managerSettings.version == 1) {
                        "Unsupported manager settings backup version"
                    }
                    require(exportFile.patchSelection.version in 1..2) {
                        "Unsupported patch selection backup version"
                    }
                    val previousSettings = preferencesManager.exportSettings()
                    val settings = exportFile.managerSettings.settings
                    // Bundles must see imported API and prerelease preferences on the first pass.
                    applyImportedManagerSettings(settings, previousSettings)
                    val importToasts = mutableMapOf<EverythingImportToast, String>()
                    try {
                        AutoBackupWorker.importSettings(
                            app,
                            exportFile.managerSettings.autoBackup,
                            exportFile.managerSettings.autoBackupFolder,
                            exportFile.managerSettings.autoBackupRetention
                        )
                        refreshImportedRepositories(settings, previousSettings)
                        val conflicts = importPatchBundleExportFile(exportFile.patchBundles) {
                            importToasts[EverythingImportToast.PATCH_BUNDLES] = it
                        }
                        importPatchProfileExportFile(exportFile.patchProfiles, {
                            importToasts[EverythingImportToast.PATCH_PROFILES] = it
                        }, conflicts)
                        importPatchSelectionExportFile(exportFile.patchSelection, {
                            importToasts[EverythingImportToast.PATCH_SELECTION] = it
                        }, conflicts)
                        // Older backups can contain only one populated row for two conflicting sources.
                        val sections = exportFile.managerSettings.patchSectionStates
                            ?.filterNot { it.bundleSource?.trim() in conflicts }
                        importPatchSectionStates(sections, settings)
                    } finally {
                        // Settings are already saved even if a later import step fails.
                        finishManagerSettingsImport(previousSettings)
                    }
                    importToasts.values.forEach(app::toast)
                    app.toast(app.getString(R.string.import_manager_settings_success))
                }
            }
        } finally {
            isImportingManagerSettings = false
            settingsImportMutex.unlock()
        }
    }

    private companion object {
        val knownPasswords = arrayOf(KeystoreManager.DEFAULT_PASSWORD, KeystoreManager.LEGACY_DEFAULT_ALIAS, KeystoreManager.LEGACY_DEFAULT_PASSWORD)
        val aliases = arrayOf(KeystoreManager.DEFAULT_ALIAS, KeystoreManager.LEGACY_DEFAULT_ALIAS, "ReVanced Key")
    }
}

/** The manager settings as "Export manager settings" writes them. */
internal suspend fun managerSettingsBackup(
    context: Context,
    preferencesManager: PreferencesManager,
    patchBundleRepository: PatchBundleRepository
): ManagerSettingsExportFile {
    val sections = sectionStatesForBackup(
        patchBundleRepository.sources.first(), preferencesManager.patchSelectionSectionOverrides.get()
    )
    return ManagerSettingsExportFile(
        settings = preferencesManager.exportSettings(),
        patchSectionStates = sections,
        autoBackup = AutoBackupWorker.exportFrequencies(context),
        autoBackupFolder = AutoBackupWorker.folder(context),
        autoBackupRetention = AutoBackupWorker.retention(context)
    )
}

internal fun PatchBundleSource.canExportSelection(installed: List<PatchBundleSource>): Boolean {
    val endpoint = asRemoteOrNull?.endpoint
    if (installed.none { it.uid == uid && it.asRemoteOrNull?.endpoint == endpoint }) return false
    if (endpoint == null) return true
    val conflicts = installed.mapNotNull { it.asRemoteOrNull?.endpoint }.conflictingBundleExportKeys()
    return endpoint.bundleEndpointForExport() !in conflicts
}

internal fun sectionStatesForBackup(
    bundles: List<PatchBundleSource>,
    overrides: Set<String>
): List<PatchSectionStateExport> {
    val bundlesByUid = bundles.associateBy { it.uid }
    // Even a sibling without overrides makes the exported address ambiguous.
    val conflicts = bundles.mapNotNull { it.asRemoteOrNull?.endpoint }.conflictingBundleExportKeys()
    return overrides.mapNotNull { key ->
        val parts = parsePatchSectionKey(key) ?: return@mapNotNull null
        // Keys of bundles removed since stay behind in storage; there's nothing to restore them to.
        val bundle = bundlesByUid[parts.bundleUid] ?: return@mapNotNull null
        val endpoint = bundle.asRemoteOrNull?.endpoint?.bundleEndpointForExport()
        if (endpoint in conflicts) return@mapNotNull null
        PatchSectionStateExport(
            packageName = parts.packageName,
            sectionId = parts.sectionId,
            bundleName = bundle.name,
            bundleDisplayName = bundle.displayName,
            bundleSource = endpoint
        )
    }.sortedWith(compareBy({ it.packageName }, { it.bundleName }, { it.sectionId }))
}

// A clean address in a backup can belong to a signed sibling. Older files that name
// both addresses literally still distinguish them. Never break a tie with a saved UID.
internal fun <T : Any> Map<String, T>.forBackupRestore(
    savedSources: Set<String> = emptySet()
): Map<String, T?> = withBundleExportAliases { it in savedSources }

internal fun PatchSelectionBundleExport.matchesRemoteSelection(selected: String, resolvesToSelected: Boolean): Boolean {
    val saved = source ?: return false
    if (saved.trim().equals("api", ignoreCase = true)) return legacyBundleEndpointsMatch(saved, selected)
    return resolvesToSelected && (legacyBundleEndpointsMatch(saved, selected) ||
        selected.bundleEndpointForExport() == bundleEndpointIdentity(saved))
}

// Repeated rows for one address are valid. Two different saved addresses must not
// resolve to the same destination, even when one is a literal match.
internal fun <T : Any> Map<String, T>.forRecordRestore(savedSources: List<String>): Map<String, T?> {
    val keys = savedSources.mapTo(mutableSetOf(), ::bundleEndpointIdentity)
    val resolved = forBackupRestore(keys)
    val collisions = keys.mapNotNull { resolved[it] }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    if (collisions.isEmpty()) return resolved
    return resolved.mapValues { (_, target) -> target?.takeUnless { it in collisions } }
}

internal fun List<PatchProfileExportEntry>.restorableProfiles(
    installed: Map<String, Int>,
    conflicts: Set<String>
): List<PatchProfileExportEntry> {
    // Legacy files can name distinct sources in separate profiles that now resolve to one UID.
    // A sibling can reveal a collision, but cannot disambiguate an individual profile.
    val sources = flatMap { entry -> entry.payload.bundles.mapNotNull { it.sourceEndpoint } }
    val blocked = installed.forRecordRestore(sources).filterValues { it == null }.keys
    val excluded = conflicts + blocked
    return filter { it.canRestoreProfile(installed, excluded) }
}

// Importing a partial profile would replace the existing selections and options.
internal fun PatchProfileExportEntry.canRestoreProfile(installed: Map<String, Int>, conflicts: Set<String>): Boolean {
    if (hasConflictingSources == true) return false
    val sources = payload.bundles.mapNotNull { it.sourceEndpoint?.trim() }
    val targets = installed.forRecordRestore(sources)
    return sources.none { source ->
        val key = bundleEndpointIdentity(source)
        source in conflicts || key in conflicts || (key in targets && targets[key] == null)
    }
}

// A signed address and its clean sibling can have the same exported address. Neither
// backup order nor a UID saved on a different installation can identify the right one.
internal fun List<PatchBundleSnapshot>.conflictingBundleEndpoints(
    installedEndpoint: (String) -> String?
): Set<String> = map { it.endpoint.trim() }
    .groupBy { installedEndpoint(it) ?: it }.values
    .filter { it.size > 1 }.flatten().toSet()

// The caller already matched the endpoint. A redacted export of the same pin is not a
// channel change and must not replace its working URL or force an offline download.
internal fun PatchBundleSnapshot.restoredReleaseSettings(previous: RepositoryBundleSettings): RepositoryBundleSettings {
    val restored = previous.withImportedSelection(usePrereleases, useLatest, useSpecificVersion, selectedVersion)
    if (restored == previous) return previous
    val live = previous.selectedVersion ?: return restored
    val exported = restored.selectedVersion ?: return restored
    // A re-exported legacy pin can lack both its asset key and its notes. Fill those gaps
    // only for comparison. A redacted download still needs its own key to identify the file.
    val pin = if (exported.gitLabNotesGeneration == null &&
        (live.gitLabNotesGeneration != null || live.gitLabAssetKey != null || gitLabProject(null) != null)) {
        exported.copy(
            description = exported.description.ifEmpty { live.description },
            gitLabNotesGeneration = live.gitLabNotesGeneration,
            gitLabAssetKey = exported.gitLabAssetKey ?: live.gitLabAssetKey?.takeIf { exported.downloadUrl.isNotBlank() }
        )
    } else exported
    if (restored.copy(selectedVersion = pin) == previous) return previous
    val liveManifest = live.pageUrl == endpoint || live.pageUrl?.bundleEndpointForExport() == endpoint
    // A signed manifest page may be the only difference, even for a public download.
    if (liveManifest && pin.pageUrl == endpoint &&
        restored.copy(selectedVersion = pin.copy(pageUrl = live.pageUrl)) == previous) return previous
    val key = pin.gitLabAssetKey ?: return restored
    if (pin.downloadUrl.isNotEmpty() || live.downloadUrl.isBlank() || pin.version != live.version ||
        pin.fileHash != live.fileHash || pin.reseamPublicKey != live.reseamPublicKey ||
        (pin.pageUrl == endpoint) != liveManifest ||
        restored.copy(selectedVersion = live) != previous) return restored
    // A legacy export identifies the URL even if the picker now knows the release link name.
    val liveKey = if (key.startsWith("url:")) gitLabUrlKey(live.downloadUrl) else live.gitLabAssetKey
    return if (key == liveKey) previous else restored
}

// Old snapshots may contain notes without a pin. Identify the source before filtering the history.
private fun PatchBundleSnapshot.gitLabProject(configuredSource: RepositoryReleaseSource?): RepositoryReleaseSource.GitLab? =
    bundleManifestSource(endpoint.trim().bundleEndpointForExport(), configuredSource)
        .gitLabProjectForPin(selectedVersion, changelogHistory)

internal fun PatchBundleSnapshot.withPortableHistory(
    project: RepositoryReleaseSource.GitLab? = gitLabProject(null)
): PatchBundleSnapshot {
    val portable = changelogHistory.filter { entry ->
        entry.gitLabNotesPublic ?: (project == null)
    }
    return if (portable.size == changelogHistory.size) this else copy(changelogHistory = portable)
}

// An older backup or an existing changelog can predate release-page validation.
internal fun PatchBundleSnapshot.withoutSignedGitLabLinks(
    configuredSource: RepositoryReleaseSource? = null
): PatchBundleSnapshot {
    val exportedEndpoint = endpoint.bundleEndpointForExport()
    val project = gitLabProject(configuredSource)
    val portable = withPortableHistory(project)
    if (project == null) return if (exportedEndpoint == endpoint) portable else portable.copy(endpoint = exportedEndpoint)
    fun temporary(url: String) = '?' in url || '#' in url || '@' in url.substringAfter("://").substringBefore('/')
    fun clean(page: String?, version: String): String? {
        if (page == endpoint || page == exportedEndpoint) return exportedEndpoint
        if (page == null || !temporary(page)) return page
        return project.checkedReleasePage(page, version)
    }
    return copy(
        endpoint = exportedEndpoint,
        selectedVersion = selectedVersion?.let { saved ->
            val pin = if (saved.gitLabNotesGeneration == "") saved
                else saved.copy(description = "", gitLabNotesGeneration = null)
            val page = clean(pin.pageUrl, pin.version)
            val signed = listOfNotNull(pin.downloadUrl, pin.signatureDownloadUrl).any {
                temporary(it) && !project.isDurableFileUrl(it)
            }
            if (!signed) pin.copy(pageUrl = page) else pin.copy(
                downloadUrl = "", signatureDownloadUrl = null, pageUrl = page,
                gitLabAssetKey = pin.gitLabAssetKey ?: gitLabUrlKey(pin.downloadUrl)
            )
        },
        changelogHistory = portable.changelogHistory.map { it.copy(pageUrl = clean(it.pageUrl, it.version)) }
    )
}

/** The remote patch sources as "Export patch bundles" writes them. Local bundles have no address to restore from. */
internal suspend fun patchBundlesBackup(
    patchBundleRepository: PatchBundleRepository,
    snapshot: List<PatchBundleSource>? = null
): PatchBundleExportResult {
    val sources = snapshot ?: patchBundleRepository.sourcesForBackup()
    val localSources = sources.filter { it.asRemoteOrNull == null }
    val remoteSources = sources.mapNotNull { it.asRemoteOrNull }
    val positionLookup = sources.withIndex().associate { it.value.uid to it.index }

    val bundles = remoteSources.map {
        PatchBundleSnapshot(
            endpoint = it.endpoint,
            name = it.name,
            displayName = it.displayName,
            autoUpdate = it.autoUpdate,
            searchUpdate = it.searchUpdate,
            usePrereleases = (it as? JsonPatchBundle)?.usePrereleases ?: false,
            useLatest = (it as? JsonPatchBundle)?.useLatest ?: false,
            useSpecificVersion = (it as? JsonPatchBundle)?.useSpecificVersion,
            selectedVersion = (it as? JsonPatchBundle)?.selectedVersion,
            enabled = it.enabled,
            position = positionLookup[it.uid],
            createdAt = it.createdAt,
            updatedAt = it.updatedAt,
            changelogHistory = patchBundleRepository.getChangelogHistory(it)
        ).withoutSignedGitLabLinks((it as? JsonPatchBundle)?.configuredReleaseSource())
    }

    return PatchBundleExportResult(
        exportFile = PatchBundleExportFile(bundles),
        exportedCount = remoteSources.size,
        hasLocalSources = localSources.isNotEmpty()
    )
}

// Import replaces the target's selections and options. Resolve every row before the first reset.
internal fun PatchSelectionExportFile.selectionRestoreTargets(
    conflicts: Set<String> = emptySet(),
    resolveUid: (PatchSelectionBundleExport) -> Int?
): List<Pair<Int, PatchSelectionBundleExport>> = bundles.mapNotNull { entry ->
    if (entry.source?.trim() in conflicts) return@mapNotNull null
    resolveUid(entry)?.let { it to entry }
}.groupBy { it.first }.values.mapNotNull { it.singleOrNull() }

/** The patch selection and options saved for [bundle], as "Export patch selection" writes them. */
internal suspend fun patchSelectionBundleBackup(
    bundle: PatchBundleSource,
    selectionRepository: PatchSelectionRepository,
    optionsRepository: PatchOptionsRepository
): PatchSelectionBundleExport {
    val (selection, editedBuilds) = selectionRepository.export(bundle.uid)
    return PatchSelectionBundleExport(
        bundleUid = bundle.uid,
        name = bundle.name,
        displayName = bundle.displayName,
        source = bundle.asRemoteOrNull?.endpoint?.bundleEndpointForExport(),
        selection = selection,
        options = optionsRepository.export(bundle.uid),
        editedBuilds = editedBuilds.takeIf { it.isNotEmpty() }
    )
}

/** The patch selections and options of every bundle that has any. */
internal suspend fun patchSelectionBackup(
    patchBundleRepository: PatchBundleRepository,
    selectionRepository: PatchSelectionRepository,
    optionsRepository: PatchOptionsRepository
): PatchSelectionExportFile = PatchSelectionExportFile(
    bundles = patchBundleRepository.sources.first().map { bundle ->
        patchSelectionBundleBackup(bundle, selectionRepository, optionsRepository)
    }.savedSelectionRows()
)

internal fun List<PatchSelectionBundleExport>.savedSelectionRows(): List<PatchSelectionBundleExport> {
    fun PatchSelectionBundleExport.hasData() = selection.isNotEmpty() || !options.isNullOrEmpty()
    // Keep an empty sibling only if hiding it would make another row look unambiguous.
    val activeSources = filter { it.hasData() }.mapNotNullTo(mutableSetOf()) { it.source }
    return filter { it.hasData() || it.source in activeSources }
}

/** Everything "Export everything" writes: bundles, profiles, manager settings and patch selections. */
internal suspend fun everythingBackup(
    context: Context,
    preferencesManager: PreferencesManager,
    patchBundleRepository: PatchBundleRepository,
    patchProfileRepository: PatchProfileRepository,
    selectionRepository: PatchSelectionRepository,
    optionsRepository: PatchOptionsRepository
): EverythingExportFile {
    val sources = patchBundleRepository.sourcesForBackup()
    return EverythingExportFile(
        patchBundles = patchBundlesBackup(patchBundleRepository, sources).exportFile,
        patchProfiles = PatchProfileExportFile(patchProfileRepository.exportProfiles(sources)),
        managerSettings = managerSettingsBackup(context, preferencesManager, patchBundleRepository),
        patchSelection = patchSelectionBackup(patchBundleRepository, selectionRepository, optionsRepository)
    )
}
