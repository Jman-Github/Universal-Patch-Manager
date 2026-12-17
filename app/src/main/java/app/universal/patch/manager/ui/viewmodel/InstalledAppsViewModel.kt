package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.domain.bundles.toLegacyAwareBundleIndex

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import app.universal.patch.manager.R
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.bundles.isBundleUpdateAvailable
import app.universal.patch.manager.domain.bundles.PatchBundleSource.Extensions.asRemoteOrNull
import app.universal.patch.manager.domain.installer.RootInstaller
import app.universal.patch.manager.domain.installer.usesPersistedPlayStoreMountMode
import app.universal.patch.manager.domain.installer.root.RootMountOperation
import app.universal.patch.manager.domain.installer.root.RootMountRequest
import app.universal.patch.manager.domain.installer.root.RootMountTransactionCoordinator
import app.universal.patch.manager.domain.installer.root.requireSuccess
import app.universal.patch.manager.domain.repository.InstalledAppRepository
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.mergeWithRemappedSelection
import app.universal.patch.manager.domain.repository.remapAndExtractSelection
import app.universal.patch.manager.domain.repository.remapLocalBundles
import app.universal.patch.manager.domain.repository.toSignatureMap
import app.universal.patch.manager.domain.repository.withSavedAppMutation
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.PatchSelection
import app.universal.patch.manager.util.mutableStateSetOf
import app.universal.patch.manager.util.PatchBundleExportData
import app.universal.patch.manager.util.PatchedAppExportData
import app.universal.patch.manager.util.ExportNameFormatter
import app.universal.patch.manager.util.buildSavedAppVariantIdentity
import app.universal.patch.manager.util.savedAppBasePackage
import app.universal.patch.manager.util.savedApkAbiLabel
import app.universal.patch.manager.util.simpleMessage
import app.universal.patch.manager.util.supportsRootMount
import app.universal.patch.manager.util.toast
import app.universal.patch.manager.util.versionCodeFor
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale

// Owned by the dashboard back stack entry, not by a particular details screen or composition.
class DashboardMountIndicators internal constructor(private val states: MutableMap<String, Boolean>) {
    private var sequence = 0L
    private val observedAt = mutableMapOf<String, Long>()
    private var mountRows: Set<String>? = null

    internal fun updateRows(rows: List<InstalledApp>) {
        val packages = rows.mapTo(mutableSetOf()) { it.currentPackageName }
        synchronized(states) { observedAt.keys.retainAll(packages) }
        mountRows = rows.filter { it.installType == InstallType.MOUNT && it.supportsRootMount(it.currentPackageName) }
            .mapTo(mutableSetOf()) { it.currentPackageName }
    }

    internal fun beginObservation(): Long = synchronized(states) { ++sequence }

    // Order successful observations by when the probe started, not when it resumed.
    internal fun record(
        pkg: String,
        mounted: Boolean,
        order: Long = beginObservation()
    ): Boolean = synchronized(states) {
        if (order > (observedAt[pkg] ?: 0L)) {
            observedAt[pkg] = order
            states[pkg] = mounted
        }
        states[pkg] ?: false
    }

    internal fun forget(pkg: String, order: Long = beginObservation()) {
        synchronized(states) {
            if (order > (observedAt[pkg] ?: 0L)) {
                // A probe already in flight cannot resurrect a cleared entry.
                observedAt[pkg] = order
                states.remove(pkg)
            }
        }
    }

    // Reading a fallback is not a new observation. A probe already in flight can still supersede it.
    internal fun lastKnownMount(app: InstalledApp): Boolean? = synchronized(states) {
        val pkg = app.currentPackageName
        if (app.installType != InstallType.MOUNT || !app.supportsRootMount(pkg) ||
            savedAppBasePackage(pkg) != pkg || mountRows?.contains(pkg) == false
        ) null else states[pkg]
    }

    internal fun recordQuickState(app: InstalledApp, mounted: Boolean, confirmedPackage: String?) {
        val pkg = app.currentPackageName
        if (app.installType == InstallType.MOUNT && app.supportsRootMount(pkg)) {
            if (confirmedPackage == pkg) record(pkg, mounted)
        } else if (mountRows?.contains(pkg) == false) {
            // A passive refresh of a cached saved row must not erase the replacement mount.
            forget(pkg)
        }
    }

    internal fun detailsResult(app: InstalledApp?, pkg: String, mounted: Boolean): ((String) -> Boolean)? {
        if (app == null || !app.supportsRootMount(pkg)) return null
        val order = beginObservation()
        if (app.installType == InstallType.MOUNT) {
            if (app.currentPackageName == pkg) record(pkg, mounted, order)
            return null
        }
        // A saved variant can roll back an existing mount, even when its first probe failed.
        if (app.installType == InstallType.SAVED && (mountRows?.contains(pkg) ?: (pkg in states))) {
            record(pkg, mounted, order)
        }
        // A new row is not a mount until persistence confirms this exact package. Retain the
        // activation order so a newer observation of stock wins while the write is suspended.
        if (!mounted) return null
        return { target -> target == pkg && record(pkg, true, order) }
    }
}

class InstalledAppsViewModel(
    private val installedAppsRepository: InstalledAppRepository,
    private val patchBundleRepository: PatchBundleRepository,
    private val pm: PM,
    private val rootInstaller: RootInstaller,
    private val rootMountCoordinator: RootMountTransactionCoordinator,
    private val filesystem: Filesystem,
    private val prefs: PreferencesManager
) : ViewModel() {
    val apps = combine(
        installedAppsRepository.getAll(),
        prefs.enableSavedApps.flow,
        prefs.disableSavedAppOverwrite.flow
    ) { entries, savedAppsEnabled, keepDuplicates ->
        visibleAppEntries(entries, savedAppsEnabled, keepDuplicates) { saved, installed ->
            savedApkFile(installed) != null &&
                savedEntryIdentity(saved) == savedEntryIdentity(installed) &&
                installedAppsRepository.savedApkMatchesPackage(saved, installed.currentPackageName)
        }
    }.flowOn(Dispatchers.IO)

    val packageInfoMap = mutableStateMapOf<String, PackageInfo?>()
    val installedOnDeviceMap = mutableStateMapOf<String, Boolean>()
    val mountedOnDeviceMap = mutableStateMapOf<String, Boolean>()
    internal val mountIndicators = DashboardMountIndicators(mountedOnDeviceMap)
    val playStoreInstallerSourceMap = mutableStateMapOf<String, Boolean>()
    val savedCopyMap = mutableStateMapOf<String, Boolean>()
    val savedApkAbiLabelMap = mutableStateMapOf<String, String>()
    val appLabelMap = mutableStateMapOf<String, String>()
    val customInstallerLabelMap = mutableStateMapOf<String, String>()
    private val devicePackageLookupMap = mutableStateMapOf<String, String>()
    private val selectedEntries = mutableStateMapOf<String, InstalledApp>()
    val selectedApps = selectedEntries.keys
    val missingPackages = mutableStateSetOf<String>()
    val bundleSummaries = mutableStateMapOf<String, List<AppBundleSummary>>()
    val bundleSummaryLoaded = mutableStateSetOf<String>()

    init {
        viewModelScope.launch {
            apps.collect { installedApps ->
                mountIndicators.updateRows(installedApps)
                val seenPackages = mutableSetOf<String>()
                val newMissing = mutableSetOf<String>()

                installedApps.forEach { installedApp ->
                    val packageName = installedApp.currentPackageName
                    seenPackages += packageName

                    val packageInfo = resolvePackageInfo(installedApp)
                    packageInfoMap[packageName] = packageInfo

                    if (installedApp.installType != InstallType.SAVED && packageInfo == null) {
                        newMissing += packageName
                    }
                }

                val stalePackages = packageInfoMap.keys.toSet() - seenPackages
                stalePackages.forEach { packageName ->
                    packageInfoMap.remove(packageName)
                    installedOnDeviceMap.remove(packageName)
                    mountIndicators.forget(packageName)
                    playStoreInstallerSourceMap.remove(packageName)
                    savedCopyMap.remove(packageName)
                    savedApkAbiLabelMap.remove(packageName)
                    appLabelMap.remove(packageName)
                    customInstallerLabelMap.remove(packageName)
                    devicePackageLookupMap.remove(packageName)
                    missingPackages.remove(packageName)
                    selectedApps.remove(packageName)
                }

                val missingToRemove = missingPackages.filterNot { it in newMissing }.toSet()
                missingPackages.removeAll(missingToRemove)
                val missingToAdd = newMissing.filterNot { it in missingPackages }.toSet()
                missingPackages.addAll(missingToAdd)

                val selectablePackages = installedApps
                    .map(InstalledApp::currentPackageName)
                    .toSet()
                selectedApps.retainAll(selectablePackages)
            }
        }

        viewModelScope.launch {
            combine(
                apps,
                patchBundleRepository.allBundlesInfoFlow,
                patchBundleRepository.sources
            ) { installedApps, bundleInfo, sources ->
                Triple(installedApps, bundleInfo, sources)
            }.collect { (installedApps, bundleInfo, sources) ->
                val sourceMap = sources.associateBy { it.uid }
                val signatures = bundleInfo.toSignatureMap().toMutableMap().apply {
                    sources
                        .filter { it.asRemoteOrNull == null }
                        .forEach { source -> putIfAbsent(source.uid, emptySet()) }
                }
                val packageNames = installedApps.map { it.currentPackageName }.toSet()

                installedApps.forEach { app ->
                    val selection = loadAppliedPatches(app.currentPackageName)
                    val remappedPayload = app.selectionPayload?.remapLocalBundles(
                        sources = sources,
                        signatures = signatures
                    )
                    val summaryApp = if (remappedPayload != null && remappedPayload != app.selectionPayload) {
                        app.copy(selectionPayload = remappedPayload)
                    } else {
                        app
                    }
                    val summaries = buildBundleSummaries(summaryApp, selection, bundleInfo, sourceMap)
                    if (summaries.isEmpty()) {
                        bundleSummaries.remove(app.currentPackageName)
                    } else {
                        bundleSummaries[app.currentPackageName] = summaries
                    }
                    bundleSummaryLoaded.add(app.currentPackageName)
                }

                val stale = bundleSummaries.keys - packageNames
                stale.forEach { bundleSummaries.remove(it) }
                val staleLoaded = bundleSummaryLoaded - packageNames
                bundleSummaryLoaded.removeAll(staleLoaded)
            }
        }
    }

    fun refreshDeviceAndMountState() = viewModelScope.launch {
        val installedApps = apps.first()
        val newMissing = mutableSetOf<String>()

        installedApps.forEach { installedApp ->
            val packageName = installedApp.currentPackageName
            val packageInfo = resolvePackageInfo(installedApp)
            packageInfoMap[packageName] = packageInfo

            if (installedApp.installType != InstallType.SAVED && packageInfo == null) {
                newMissing += packageName
            }
        }

        val missingToRemove = missingPackages.filterNot { it in newMissing }.toSet()
        missingPackages.removeAll(missingToRemove)
        val missingToAdd = newMissing.filterNot { it in missingPackages }.toSet()
        missingPackages.addAll(missingToAdd)
    }

    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_PACKAGE_REMOVED &&
                intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            ) {
                return
            }

            val packageName = intent.data?.schemeSpecificPart ?: return
            val matchingEntries = devicePackageLookupMap
                .filterValues { it == packageName }
                .keys
                .toSet()
            val targetEntries = if (matchingEntries.isNotEmpty()) {
                matchingEntries
            } else if (packageName in packageInfoMap || packageName in installedOnDeviceMap) {
                setOf(packageName)
            } else {
                emptySet()
            }
            if (targetEntries.isEmpty()) return

            viewModelScope.launch {
                apps.first().filter { it.currentPackageName in targetEntries }.forEach { entry ->
                    val info = resolvePackageInfo(entry, reconcileRecord = false)
                    val key = entry.currentPackageName
                    packageInfoMap[key] = info
                    if (info == null && entry.installType != InstallType.SAVED) {
                        missingPackages.add(key)
                    } else {
                        missingPackages.remove(key)
                    }
                }
            }
        }
    }.also {
        ContextCompat.registerReceiver(
            pm.application,
            it,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    data class AppBundleSummary(
        val title: String,
        val version: String?,
        val hasUpdate: Boolean
    )

    data class SavedAppsExportResult(
        val exported: Int,
        val failed: Int,
        val total: Int
    )

    fun removeSavedApp(app: InstalledApp) = viewModelScope.launch {
        if (app.installType != InstallType.SAVED) return@launch
        if (!clearSavedData(app, deleteRecord = true)) return@launch
        savedCopyMap[app.currentPackageName] = false
    }

    fun deleteSavedEntry(app: InstalledApp) = viewModelScope.launch {
        if (!clearSavedData(app, deleteRecord = true)) return@launch
        savedCopyMap[app.currentPackageName] = false
    }

    suspend fun getRepatchSelection(app: InstalledApp): PatchSelection? = withContext(Dispatchers.IO) {
        val storedSelection = loadAppliedPatches(app.currentPackageName)
        val payload = app.selectionPayload ?: return@withContext storedSelection.takeIf { it.isNotEmpty() }
        val sources = patchBundleRepository.sources.first()
        val sourceIds = sources.map { it.uid }.toSet()
        val signatures = patchBundleRepository.allBundlesInfoFlow.first().toSignatureMap()
        val (remappedPayload, remappedSelection) = payload.remapAndExtractSelection(sources, signatures)
        val mergedSelection = storedSelection.mergeWithRemappedSelection(
            originalPayload = payload,
            remappedPayload = remappedPayload,
            remappedSelection = remappedSelection,
            sources = sources
        )
        val persistableSelection = mergedSelection.filterKeys { it in sourceIds }
        if (persistableSelection.isNotEmpty() &&
            (persistableSelection != storedSelection || remappedPayload != payload)
        ) {
            app.persistSelectionRemap(
                installedAppsRepository,
                persistableSelection,
                remappedPayload,
                packageInfoMap[app.currentPackageName]?.versionCodeFor(app.version)
            ) ?: return@withContext null
        }
        mergedSelection.takeIf { it.isNotEmpty() }
    }

    override fun onCleared() {
        super.onCleared()
        pm.application.unregisterReceiver(packageChangeReceiver)
    }

    fun toggleSelection(installedApp: InstalledApp) = viewModelScope.launch {
        val packageName = installedApp.currentPackageName
        val shouldSelect = packageName !in selectedApps
        setSelectionInternal(installedApp, shouldSelect)
    }

    fun setSelection(installedApp: InstalledApp, shouldSelect: Boolean) =
        viewModelScope.launch { setSelectionInternal(installedApp, shouldSelect) }

    fun clearSelection() {
        selectedApps.clear()
    }

    fun reorderApps(orderedPackageNames: List<String>) = viewModelScope.launch(Dispatchers.IO) {
        installedAppsRepository.reorderApps(orderedPackageNames)
    }

    fun deleteSelectedApps() = viewModelScope.launch {
        if (selectedApps.isEmpty()) return@launch

        // Use the list for visibility, not to retarget a selection to a replacement build.
        val selection = selectedEntries.toMap()
        val toDelete = apps.first().mapNotNull { selection[it.currentPackageName] }
        if (toDelete.isEmpty()) {
            selectedApps.clear()
            return@launch
        }

        val removedPackages = mutableSetOf<String>()
        toDelete.forEach { app ->
            if (deleteAppEntry(app)) {
                removedPackages += app.currentPackageName
            }
        }

        selectedApps.removeAll(removedPackages)
        removedPackages.forEach { packageName ->
            packageInfoMap.remove(packageName)
            missingPackages.remove(packageName)
        }
    }

    fun exportSelectedSavedAppsToDirectory(
        context: Context,
        directory: Path,
        exportTemplate: String?,
        onResult: (SavedAppsExportResult) -> Unit = {}
    ) = viewModelScope.launch {
        val snapshot = apps.first()
        val selected = snapshot.filter {
            it.currentPackageName in selectedApps && it.installType == InstallType.SAVED
        }
        if (selected.isEmpty()) {
            onResult(SavedAppsExportResult(0, 0, 0))
            return@launch
        }

        val result = withContext(Dispatchers.IO) {
            exportSelectedSavedAppsInternal(selected, directory, exportTemplate)
        }
        onResult(result)
    }

    fun exportSelectedSavedAppsToTreeUri(
        context: Context,
        treeUri: Uri,
        exportTemplate: String?,
        onResult: (SavedAppsExportResult) -> Unit = {}
    ) = viewModelScope.launch {
        val snapshot = apps.first()
        val selected = snapshot.filter {
            it.currentPackageName in selectedApps && it.installType == InstallType.SAVED
        }
        if (selected.isEmpty()) {
            onResult(SavedAppsExportResult(0, 0, 0))
            return@launch
        }

        val root = DocumentFile.fromTreeUri(context, treeUri)
        if (root == null || !root.isDirectory) {
            onResult(SavedAppsExportResult(0, selected.size, selected.size))
            return@launch
        }

        val result = withContext(Dispatchers.IO) {
            var exported = 0
            var failed = 0

            selected.forEach { app ->
                val source = savedApkFile(app)
                if (source == null || !source.exists()) {
                    failed++
                    return@forEach
                }

                val exportData = buildExportMetadata(app, source)
                val fileName = ExportNameFormatter.format(exportTemplate, exportData)
                val targetName = resolveUniqueDocumentName(root, fileName)
                val target = root.createFile(if (exportData.fileExtension == "apks") "application/zip"
                    else "application/vnd.android.package-archive", targetName)
                if (target == null) {
                    failed++
                    return@forEach
                }

                val success = runCatching {
                    context.contentResolver.openOutputStream(target.uri)?.use { output ->
                        source.inputStream().use { input -> input.copyTo(output) }
                    } ?: error("Could not open output stream")
                }.isSuccess

                if (success) exported++ else failed++
            }

            SavedAppsExportResult(exported = exported, failed = failed, total = selected.size)
        }
        onResult(result)
    }

    private suspend fun setSelectionInternal(installedApp: InstalledApp, shouldSelect: Boolean) {
        val packageName = installedApp.currentPackageName

        if (shouldSelect) {
            selectedEntries[packageName] = installedApp
        } else {
            selectedApps.remove(packageName)
        }
    }

    private suspend fun resolvePackageInfo(
        installedApp: InstalledApp,
        reconcileRecord: Boolean = true
    ): PackageInfo? =
        withContext(Dispatchers.IO) {
            val packageName = installedApp.currentPackageName
            val savedCopy = savedApkFile(installedApp)
            val savedPackageInfo = try {
                savedCopy?.let(pm::getPackageInfo)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("InstalledAppsViewModel", "Could not read the saved APK for $packageName", error)
                null
            }
            val savedArchiveLabel = savedCopy?.let { pm.getArchiveLabel(it, savedPackageInfo) }
            val supportsRootMount = installedApp.supportsRootMount(savedPackageInfo?.packageName)
            val hasSavedCopy = savedCopy != null
            savedCopyMap[packageName] = hasSavedCopy
            val savedAbiLabel = savedCopy?.savedApkAbiLabel(pm.application)
            if (savedAbiLabel.isNullOrBlank()) {
                savedApkAbiLabelMap.remove(packageName)
            } else {
                savedApkAbiLabelMap[packageName] = savedAbiLabel
            }
            var removedMount = false
            try {
                if (
                    reconcileRecord && installedApp.installType == InstallType.MOUNT &&
                    supportsRootMount && !rootInstaller.isAppInstalled(packageName) &&
                    installedAppsRepository.get(packageName) == installedApp
                ) {
                    if (savedCopy == null) {
                        if (clearSavedData(installedApp, deleteRecord = true)) return@withContext null
                    } else {
                        withSavedAppMutation(packageName) {
                            if (installedAppsRepository.get(packageName) == installedApp &&
                                !rootInstaller.isAppInstalled(packageName)
                            ) {
                                removeRootMountModule(installedApp)
                                removedMount = true
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("InstalledAppsViewModel", "Could not reconcile the mount for $packageName", error)
            }

            val activeMountEntry = installedApp.installType == InstallType.MOUNT && supportsRootMount && !removedMount
            val mounted = if (activeMountEntry) {
                try {
                    val order = mountIndicators.beginObservation()
                    mountIndicators.record(packageName, rootInstaller.isAppMounted(packageName), order)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("InstalledAppsViewModel", "Could not check mount for $packageName", error)
                    mountedOnDeviceMap[packageName] ?: false
                }
            } else {
                // A list refresh can still have the old row after the picker converts it to a mount.
                val order = mountIndicators.beginObservation()
                if (mountedOnDeviceMap[packageName] != null) {
                    val current = try {
                        installedAppsRepository.get(packageName) == installedApp
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("InstalledAppsViewModel", "Could not check the current entry for $packageName", error)
                        false
                    }
                    if (current) mountIndicators.forget(packageName, order)
                }
                false
            }

            if (activeMountEntry && pm.getPackageInfo(packageName) != null) {
                playStoreInstallerSourceMap[packageName] =
                    usesPersistedPlayStoreMountMode(
                        installedApp.installType,
                        installedApp.customInstallerPackageName
                    )
            } else {
                playStoreInstallerSourceMap.remove(packageName)
            }

            var resolvedLabel = savedArchiveLabel
            val showAsSaved = installedApp.installType == InstallType.SAVED ||
                (installedApp.installType == InstallType.MOUNT && !activeMountEntry)
            val resolvedPackageInfo = when {
                showAsSaved -> {
                    if (savedCopy == null) return@withContext null
                    val archivePackageInfo = savedPackageInfo
                    val devicePackageName = archivePackageInfo?.packageName
                        ?.takeIf { it.isNotBlank() }
                        ?: installedApp.originalPackageName.takeIf { it.isNotBlank() }
                        ?: savedAppBasePackage(packageName)
                    devicePackageLookupMap[packageName] = devicePackageName

                    val installedInfo = pm.getPackageInfo(devicePackageName)
                    installedOnDeviceMap[packageName] = installedInfo != null
                    if (resolvedLabel.isNullOrBlank()) {
                        resolvedLabel = installedInfo?.let { info ->
                            runCatching { with(pm) { info.label() } }.getOrNull()
                        }
                    }
                    val archiveVersion = archivePackageInfo?.versionName?.takeIf { it.isNotBlank() }
                    val archiveVersionCode = archivePackageInfo?.versionCodeFor(archiveVersion ?: installedApp.version)
                    if (reconcileRecord && (
                            installedApp.installType != InstallType.SAVED ||
                                (archiveVersion != null && archiveVersion != installedApp.version) ||
                                (archiveVersionCode != null && archiveVersionCode != installedApp.versionCode)
                        )
                    ) {
                        withSavedAppMutation(packageName) {
                            if (installedAppsRepository.get(packageName) != installedApp) return@withSavedAppMutation
                            val selection = installedAppsRepository.getAppliedPatches(packageName)
                            installedAppsRepository.addOrUpdate(
                                currentPackageName = installedApp.currentPackageName,
                                originalPackageName = installedApp.originalPackageName,
                                version = archiveVersion ?: installedApp.version,
                                installType = InstallType.SAVED,
                                patchSelection = selection,
                                selectionPayload = installedApp.selectionPayload,
                                useMount = installedApp.useMount,
                                updateUseMount = true,
                                createdAtOverride = installedApp.createdAt,
                                versionCode = archiveVersionCode,
                                updateVersionCode = archivePackageInfo != null
                            )
                        }
                    }
                    archivePackageInfo ?: installedInfo
                }

                else -> {
                    devicePackageLookupMap[packageName] = packageName
                    val installedInfo = pm.getPackageInfo(packageName)
                    installedOnDeviceMap[packageName] = installedInfo != null
                    if (resolvedLabel.isNullOrBlank() && !mounted) {
                        resolvedLabel = installedInfo?.let { info ->
                            runCatching { with(pm) { info.label() } }.getOrNull()
                        }
                    }
                    savedPackageInfo ?: installedInfo
                }
            }

            val fallbackLabel = if (showAsSaved) {
                installedApp.originalPackageName.takeIf { it.isNotBlank() }
                    ?: savedAppBasePackage(packageName)
            } else {
                packageName
            }
            appLabelMap[packageName] = resolvedLabel
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: fallbackLabel
            val customInstallerLabel = if (
                installedApp.installType == InstallType.CUSTOM &&
                installedOnDeviceMap[packageName] == true
            ) {
                pm.getInstallerLabel(
                    resolvedPackageInfo?.packageName ?: packageName,
                    installedApp.customInstallerPackageName
                )
            } else {
                null
            }
            if (customInstallerLabel.isNullOrBlank()) {
                customInstallerLabelMap.remove(packageName)
            } else {
                customInstallerLabelMap[packageName] = customInstallerLabel
            }
            resolvedPackageInfo
        }

    private fun exportSelectedSavedAppsInternal(
        selected: List<InstalledApp>,
        directory: Path,
        exportTemplate: String?
    ): SavedAppsExportResult {
        Files.createDirectories(directory)

        var exported = 0
        var failed = 0
        selected.forEach { app ->
            val source = savedApkFile(app)
            if (source == null || !source.exists()) {
                failed++
                return@forEach
            }

            val exportData = buildExportMetadata(app, source)
            val fileName = ExportNameFormatter.format(exportTemplate, exportData)
            val target = resolveUniqueTarget(directory, fileName)
            val success = runCatching {
                Files.copy(source.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
            }.isSuccess
            if (success) exported++ else failed++
        }

        return SavedAppsExportResult(exported = exported, failed = failed, total = selected.size)
    }

    private fun buildExportMetadata(app: InstalledApp, source: File): PatchedAppExportData {
        val packageInfo = pm.getPackageInfo(source)
        val displayPackageName = if (app.installType == InstallType.SAVED) {
            app.originalPackageName.takeIf { it.isNotBlank() }
                ?: savedAppBasePackage(app.currentPackageName)
        } else {
            app.currentPackageName
        }
        val label = appLabelMap[app.currentPackageName]
            ?: pm.getArchiveLabel(source, packageInfo)
            ?: displayPackageName
        val patchBundles = bundleSummaries[app.currentPackageName]
            .orEmpty()
            .mapNotNull { summary ->
                val name = summary.title.takeIf(String::isNotBlank)
                val version = summary.version?.takeIf(String::isNotBlank)
                if (name == null && version == null) {
                    null
                } else {
                    PatchBundleExportData(name = name, version = version)
                }
            }
        return PatchedAppExportData(
            appName = label,
            packageName = packageInfo?.packageName ?: displayPackageName,
            appVersion = app.version,
            patchBundles = patchBundles,
            fileExtension = if (SplitApkPreparer.isSplitArchive(source)) "apks" else "apk"
        )
    }

    private fun resolveUniqueTarget(directory: Path, fileName: String): Path {
        val lower = fileName.lowercase(Locale.ROOT)
        val ext = if (lower.endsWith(".apk")) ".apk" else ""
        val base = if (ext.isNotEmpty()) fileName.dropLast(ext.length) else fileName
        var candidate = directory.resolve(fileName)
        if (!Files.exists(candidate)) return candidate

        var counter = 2
        while (true) {
            candidate = directory.resolve("${base}_$counter$ext")
            if (!Files.exists(candidate)) return candidate
            counter++
        }
    }

    private fun resolveUniqueDocumentName(directory: DocumentFile, fileName: String): String {
        val lower = fileName.lowercase(Locale.ROOT)
        val ext = if (lower.endsWith(".apk")) ".apk" else ""
        val base = if (ext.isNotEmpty()) fileName.dropLast(ext.length) else fileName
        if (directory.findFile(fileName) == null) return fileName

        var counter = 2
        while (true) {
            val candidate = "${base}_$counter$ext"
            if (directory.findFile(candidate) == null) return candidate
            counter++
        }
    }

    private fun savedApkFile(app: InstalledApp): File? =
        filesystem.getPatchedAppFile(
            app.currentPackageName,
            app.version
        ).takeIf(File::isFile)

    private suspend fun clearSavedData(app: InstalledApp, deleteRecord: Boolean): Boolean {
        if (deleteRecord) return deleteAppEntry(app)

        return try {
            withContext(Dispatchers.IO) {
                savedApkFile(app)?.delete()
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reportSavedAppDeleteFailure(error)
            false
        }
    }

    private suspend fun deleteAppEntry(app: InstalledApp): Boolean =
        withSavedAppMutation(app.currentPackageName) { deleteAppEntryLocked(app) }

    private suspend fun deleteAppEntryLocked(app: InstalledApp): Boolean {
        return try {
            val key = app.currentPackageName
            val current = app.isCurrentForDelete(installedAppsRepository::get) {
                packageInfoMap[key]?.versionCodeFor(app.version)
            }
            if (!current) {
                if (selectedEntries[key] == app) selectedApps.remove(key)
                return false
            }
            if (app.installType == InstallType.MOUNT) {
                removeRootMountModule(app)
            }
            installedAppsRepository.delete(app)
            if (app.installType == InstallType.SAVED || app.installType == InstallType.MOUNT) {
                withContext(Dispatchers.IO) {
                    savedApkFile(app)?.delete()
                }
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reportSavedAppDeleteFailure(error)
            false
        }
    }

    private suspend fun removeRootMountModule(app: InstalledApp) {
        rootMountCoordinator.execute(
            RootMountRequest(
                packageName = app.currentPackageName,
                userId = android.os.Process.myUid() / 100_000,
                operation = RootMountOperation.UNMOUNT,
                removeModuleAfterUnmount = true
            )
        ).requireSuccess()
    }

    private fun reportSavedAppDeleteFailure(error: Exception) {
        Log.e("InstalledAppsViewModel", "Failed to delete saved app", error)
        pm.application.toast(
            pm.application.getString(R.string.saved_app_delete_failed, error.simpleMessage())
        )
    }

    private suspend fun loadAppliedPatches(packageName: String): PatchSelection =
        withContext(Dispatchers.IO) { installedAppsRepository.getAppliedPatches(packageName) }

    private suspend fun savedEntryIdentity(app: InstalledApp): String =
        buildSavedAppVariantIdentity(
            appVersion = app.version,
            selectionPayload = app.selectionPayload,
            patchSelection = loadAppliedPatches(app.currentPackageName),
            useMount = app.useMount
        )

    private fun buildBundleSummaries(
        app: InstalledApp,
        selection: PatchSelection,
        bundleInfo: Map<Int, PatchBundleInfo.Global>,
        sourceMap: Map<Int, PatchBundleSource>
    ): List<AppBundleSummary> {
        val payloadBundles = app.selectionPayload?.bundles.orEmpty().filter { it.patches.isNotEmpty() }
        val sourceByEndpoint = sourceMap.values.mapNotNull { source ->
            source.asRemoteOrNull?.endpoint
                ?.normalizedBundleEndpoint()
                ?.let { it to source }
        }.toLegacyAwareBundleIndex()
        val payloadBundlesByUid = buildMap<Int, PatchProfilePayload.Bundle> {
            payloadBundles.forEach { bundle ->
                if (sourceMap.containsKey(bundle.bundleUid)) {
                    put(bundle.bundleUid, bundle)
                }
            }
            payloadBundles.forEach { bundle ->
                if (sourceMap.containsKey(bundle.bundleUid)) return@forEach
                val resolvedUid = bundle.sourceEndpoint
                    ?.normalizedBundleEndpoint()
                    ?.let(sourceByEndpoint::get)
                    ?.uid
                    ?: bundle.bundleUid
                putIfAbsent(resolvedUid, bundle)
            }
        }
        val summaries = mutableListOf<AppBundleSummary>()
        val processed = mutableSetOf<Int>()
        val appPatchedAt = app.selectionPayload?.patchedAt ?: app.createdAt

        selection.filterValues { it.isNotEmpty() }.keys.forEach { uid ->
            processed += uid
            buildSummaryEntry(uid, payloadBundlesByUid, bundleInfo, sourceMap, sourceByEndpoint, appPatchedAt)
                ?.let(summaries::add)
        }

        payloadBundlesByUid.keys.forEach { uid ->
            if (uid in processed) return@forEach
            processed += uid
            buildSummaryEntry(uid, payloadBundlesByUid, bundleInfo, sourceMap, sourceByEndpoint, appPatchedAt)
                ?.let(summaries::add)
        }

        return summaries
    }

    private fun buildSummaryEntry(
        uid: Int,
        payloadBundlesByUid: Map<Int, PatchProfilePayload.Bundle>,
        bundleInfo: Map<Int, PatchBundleInfo.Global>,
        sourceMap: Map<Int, PatchBundleSource>,
        sourceByEndpoint: Map<String, PatchBundleSource>,
        appPatchedAt: Long
    ): AppBundleSummary? {
        val payloadBundle = payloadBundlesByUid[uid]
        val payloadEndpoint = payloadBundle?.sourceEndpoint
            ?.normalizedBundleEndpoint()
        val source = sourceMap[uid] ?: payloadEndpoint?.let(sourceByEndpoint::get)
        val info = bundleInfo[source?.uid ?: uid] ?: bundleInfo[uid]

        val title = source?.displayTitle
            ?: payloadBundle?.displayName
            ?: payloadBundle?.sourceName
            ?: info?.name
            ?: return null

        val payloadVersion = payloadBundle?.version?.takeUnless { it.isBlank() }
        val currentVersion = info?.version?.takeUnless { it.isBlank() }
            ?: source?.version?.takeUnless { it.isBlank() }
        val version = payloadVersion ?: currentVersion
        val hasUpdate = isBundleUpdateAvailable(
            currentVersion, payloadVersion, info?.archiveSha256, payloadBundle?.archiveSha256,
            info?.archiveUpdatedAt ?: source?.updatedAt, appPatchedAt
        )

        return AppBundleSummary(
            title = title,
            version = version,
            hasUpdate = hasUpdate
        )
    }

}

// Room can emit the historical copy before the replacement row. Only the writer
// knows when it is safe to delete a saved APK or its Repatch input.
internal suspend fun visibleAppEntries(
    entries: List<InstalledApp>,
    savedAppsEnabled: Boolean,
    keepDuplicates: Boolean,
    isDuplicate: suspend (saved: InstalledApp, installed: InstalledApp) -> Boolean
): List<InstalledApp> {
    if (!savedAppsEnabled) return entries.filterNot { it.installType == InstallType.SAVED }
    if (keepDuplicates || entries.none { it.installType == InstallType.SAVED }) return entries

    val byPackage = entries.associateBy(InstalledApp::currentPackageName)
    return entries.filterNot { saved ->
        if (saved.installType != InstallType.SAVED) return@filterNot false
        val installed = byPackage[savedAppBasePackage(saved.currentPackageName)] ?: return@filterNot false
        if (installed.installType == InstallType.SAVED || installed.version != saved.version) return@filterNot false
        if (!saved.repatchSourcePath.isNullOrBlank() &&
            installed.repatchSourcePath?.let(::File)?.isFile != true
        ) return@filterNot false
        isDuplicate(saved, installed)
    }
}

private fun String.normalizedBundleEndpoint(): String? =
    app.universal.patch.manager.domain.bundles.bundleEndpointIdentity(this).trimEnd('/').takeIf(String::isNotBlank)
