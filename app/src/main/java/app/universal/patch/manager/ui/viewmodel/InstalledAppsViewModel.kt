package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.domain.batch.batchOriginalPackageName
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.repository.AppNameRepository
import app.universal.patch.manager.ui.component.AppliedPatchBundleUi
import app.universal.patch.manager.ui.screen.hasBundleUpdate
import app.universal.patch.manager.ui.screen.installedAppPatchDetails
import app.universal.patch.manager.ui.screen.updateRows
import app.universal.patch.manager.ui.screen.LocalBuild
import app.universal.patch.manager.ui.screen.ObservedBuild
import app.universal.patch.manager.ui.screen.acceptsLabelFrom
import app.universal.patch.manager.ui.screen.installedAppLabel
import app.universal.patch.manager.ui.screen.outputPackage
import app.universal.patch.manager.ui.screen.withLocalBuild
import kotlinx.coroutines.flow.collectLatest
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
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.installer.RootInstaller
import app.universal.patch.manager.domain.installer.usesPersistedPlayStoreMountMode
import app.universal.patch.manager.domain.installer.root.RootMountOperation
import app.universal.patch.manager.domain.installer.root.RootMountRequest
import app.universal.patch.manager.domain.installer.root.RootMountTransactionCoordinator
import app.universal.patch.manager.domain.installer.root.requireSuccess
import app.universal.patch.manager.domain.repository.InstalledAppRepository
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.ProfileBundleSignature
import app.universal.patch.manager.domain.repository.recordedSourceRows
import app.universal.patch.manager.domain.repository.recordedSourceTitle
import app.universal.patch.manager.domain.repository.resolveSavedSelection
import app.universal.patch.manager.domain.repository.toSignatureMap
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale

class InstalledAppsViewModel(
    private val installedAppsRepository: InstalledAppRepository,
    private val patchBundleRepository: PatchBundleRepository,
    private val pm: PM,
    private val rootInstaller: RootInstaller,
    private val rootMountCoordinator: RootMountTransactionCoordinator,
    private val filesystem: Filesystem,
    private val prefs: PreferencesManager,
    private val appNames: AppNameRepository,
) : ViewModel() {
    val apps = combine(
        installedAppsRepository.getAll(),
        prefs.enableSavedApps.flow
    ) { installedApps, savedAppsEnabled ->
        if (savedAppsEnabled) installedApps
        else installedApps.filter { it.installType != InstallType.SAVED }
    }.flowOn(Dispatchers.IO)

    val packageInfoMap = mutableStateMapOf<String, PackageInfo?>()
    val installedOnDeviceMap = mutableStateMapOf<String, Boolean>()
    val mountedOnDeviceMap = mutableStateMapOf<String, Boolean>()
    val playStoreInstallerSourceMap = mutableStateMapOf<String, Boolean>()
    val savedCopyMap = mutableStateMapOf<String, Boolean>()
    val savedApkAbiLabelMap = mutableStateMapOf<String, String>()
    val appLabelMap = mutableStateMapOf<String, String>()
    val customInstallerLabelMap = mutableStateMapOf<String, String>()
    private val devicePackageLookupMap = mutableStateMapOf<String, String>()
    private var normalizingSavedEntries = false
    private val packageRefresh = Mutex()
    private val summaryInputs = AppSummaryInputs(::clearSummary)

    val selectedApps = mutableStateSetOf<String>()
    val missingPackages = mutableStateSetOf<String>()
    val bundleSummaries = mutableStateMapOf<String, List<AppBundleSummary>>()
    val bundleSummaryLoaded = mutableStateSetOf<String>()

    // The UI needs the new order, but moving a row changes neither its APK nor its patches.
    private val appContents = apps.distinctUntilChangedBy { rows ->
        rows.associate { it.currentPackageName to it.copy(sortOrder = 0) }
    }

    init {
        viewModelScope.launch {
            appContents.collect { installedApps ->
                if (normalizeDuplicateSavedEntries(installedApps)) {
                    return@collect
                }
                packageRefresh.withLock { refreshPackages(installedApps) }
            }
        }

        // Repair can change applied_patch without changing the saved payload or APK.
        viewModelScope.launch {
            installedAppsRepository.observeAppliedSelections().collect(summaryInputs::updateSelections)
        }

        viewModelScope.launch {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            combine(
                appContents,
                patchBundleRepository.allBundlesInfoFlow,
                patchBundleRepository.sources,
                patchBundleRepository.changelogRevision,
            ) { installedApps, bundleInfo, sources, _ ->
                Triple(installedApps, bundleInfo, sources)
            }.flatMapLatest { snapshot ->
                // Labels can arrive after a saved app appears. Ignore unrelated catalog lookups.
                val packages = buildSet {
                    snapshot.first.forEach { add(batchOriginalPackageName(it)) }
                    for (bundle in snapshot.second.values) {
                        for (patch in bundle.patches) {
                            patch.compatiblePackages.orEmpty().forEach { add(it.packageName) }
                        }
                    }
                }
                appNames.names.map { names -> names.filterKeys { it in packages } }
                    .distinctUntilChanged()
                    .map { labels -> snapshot to labels }
            }.flowOn(Dispatchers.Default).collectLatest { (snapshot, labels) ->
                val (installedApps, bundleInfo, sources) = snapshot
                val histories = mutableMapOf<Int, List<PatchBundleChangelogEntry>>()
                val signatures = withContext(Dispatchers.Default) {
                    bundleInfo.toSignatureMap(noRuntimeInspection = sources)
                }
                val fallbackName = pm.application.getString(R.string.patches_name_fallback)
                summaryInputs.collect(installedApps, load = { app, label, stored ->
                    withContext(Dispatchers.IO) {
                        val summaries = installedAppBundleSummaries(
                            app, stored, sources, bundleInfo, fallbackName, signatures
                        )
                        if (summaries.none { it.hasUpdate }) return@withContext summaries
                        val details = installedAppPatchDetails(
                            app, stored, sources, bundleInfo, fallbackName, fallbackName, signatures
                        )
                        summaries.withPatchUpdates(details.updateRows(
                            app, bundleInfo, label, labels, patchBundleRepository, histories
                        ))
                    }
                }) { key, summaries ->
                    if (summaries.isEmpty()) bundleSummaries.remove(key)
                    else bundleSummaries[key] = summaries
                    bundleSummaryLoaded.add(key)
                }
            }
        }
    }

    private fun clearSummary(key: String) {
        bundleSummaries.remove(key)
        bundleSummaryLoaded.remove(key)
    }

    private suspend fun refreshPackages(installedApps: List<InstalledApp>) {
        val current = installedApps.associateBy(InstalledApp::currentPackageName)
        summaryInputs.retain(current)
        val newMissing = mutableSetOf<String>()

        installedApps.forEach { installedApp ->
            val packageName = installedApp.currentPackageName
            val packageInfo = resolvePackageInfo(installedApp)

            if (installedApp.installType != InstallType.SAVED && packageInfo == null) {
                newMissing += packageName
            }
        }

        val stalePackages = packageInfoMap.keys.toSet() - current.keys
        stalePackages.forEach { packageName ->
            packageInfoMap.remove(packageName)
            installedOnDeviceMap.remove(packageName)
            mountedOnDeviceMap.remove(packageName)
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

        selectedApps.retainAll(current.keys)
    }

    fun refreshDeviceAndMountState() = viewModelScope.launch {
        packageRefresh.withLock { refreshPackages(apps.first()) }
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
                packageRefresh.withLock {
                    apps.first().filter { it.currentPackageName in targetEntries }.forEach { entry ->
                        val info = resolvePackageInfo(entry, reconcileRecord = false)
                        val key = entry.currentPackageName
                        if (info == null && entry.installType != InstallType.SAVED) {
                            missingPackages.add(key)
                        } else {
                            missingPackages.remove(key)
                        }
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
        val hasUpdate: Boolean,
        val hasAppPatchUpdate: Boolean = false,
        val sourceUid: Int? = null,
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
        val signatures = patchBundleRepository.allBundlesInfoFlow.first().toSignatureMap()
        payload.resolveSavedSelection(storedSelection, sources, signatures).second.takeIf { it.isNotEmpty() }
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

        val snapshot = apps.first()
        val toDelete = snapshot.filter { it.currentPackageName in selectedApps }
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
            selectedApps.add(packageName)
        } else {
            selectedApps.remove(packageName)
        }
    }

    private data class PackageResolution(val info: PackageInfo?, val build: ObservedBuild, val label: String?)

    private suspend fun resolvePackageInfo(
        installedApp: InstalledApp,
        reconcileRecord: Boolean = true
    ): PackageInfo? {
        val result = withContext(Dispatchers.IO) {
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
            val savedArchiveLabel = savedCopy
                ?.takeIf { installedApp.acceptsLabelFrom(savedPackageInfo?.packageName) }
                ?.let { pm.resolveArchiveLabel(it, savedPackageInfo) }
            val supportsRootMount = installedApp.supportsRootMount(savedPackageInfo?.packageName)
            val hasSavedCopy = savedCopy != null
            savedCopyMap[packageName] = hasSavedCopy
            val savedAbiLabel = savedCopy?.savedApkAbiLabel(pm.application)
            if (savedAbiLabel.isNullOrBlank()) {
                savedApkAbiLabelMap.remove(packageName)
            } else {
                savedApkAbiLabelMap[packageName] = savedAbiLabel
            }
            // appContents skips reorders, so a move won't trigger another reconciliation.
            suspend fun stillCurrent() =
                installedAppsRepository.get(packageName)?.copy(sortOrder = installedApp.sortOrder) == installedApp

            var removedMount = false
            try {
                if (
                    reconcileRecord && installedApp.installType == InstallType.MOUNT &&
                    supportsRootMount && !rootInstaller.isAppInstalled(packageName) &&
                    stillCurrent()
                ) {
                    if (savedCopy == null) {
                        if (clearSavedData(installedApp, deleteRecord = true)) return@withContext null
                    } else {
                        removeRootMountModule(installedApp)
                        removedMount = true
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("InstalledAppsViewModel", "Could not reconcile the mount for $packageName", error)
            }

            val activeMountEntry = installedApp.installType == InstallType.MOUNT && supportsRootMount && !removedMount
            val mounted = if (activeMountEntry) {
                runCatching { rootInstaller.isAppMounted(packageName) }.getOrDefault(false).also {
                    mountedOnDeviceMap[packageName] = it
                }
            } else {
                mountedOnDeviceMap.remove(packageName)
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

            val installedInfo: PackageInfo?
            val showAsSaved = installedApp.installType == InstallType.SAVED ||
                (installedApp.installType == InstallType.MOUNT && !activeMountEntry)
            val observed: ObservedBuild
            val resolvedPackageInfo = when {
                showAsSaved -> {
                    val archivePackageInfo = savedPackageInfo
                    val devicePackageName = archivePackageInfo?.packageName
                        ?.takeIf { it.isNotBlank() }
                        ?: installedApp.originalPackageName.takeIf { it.isNotBlank() }
                        ?: savedAppBasePackage(packageName)
                    devicePackageLookupMap[packageName] = devicePackageName

                    installedInfo = pm.getPackageInfo(devicePackageName)
                    observed = installedApp.resolveLocalBuild(pm, savedPackageInfo, installedInfo)
                    // A fallback label does not identify the package saved in a missing archive.
                    installedOnDeviceMap[packageName] = savedCopy != null && installedInfo != null
                    val matchingArchive = archivePackageInfo?.takeIf { it.packageName == installedApp.outputPackage }
                    val archiveVersion = matchingArchive?.versionName?.takeIf { it.isNotBlank() }
                    val archiveVersionCode = matchingArchive?.versionCodeFor(archiveVersion ?: installedApp.version)
                        ?: installedApp.versionCode.takeIf { archiveVersion == null || archiveVersion == installedApp.version }
                    if (savedCopy != null && reconcileRecord && (
                            installedApp.installType != InstallType.SAVED ||
                                (archiveVersion != null && archiveVersion != installedApp.version) ||
                                (archiveVersionCode != null && archiveVersionCode != installedApp.versionCode)
                        )
                    ) {
                        installedAppsRepository.reconcileSavedArchive(
                            installedApp,
                            archiveVersion ?: installedApp.version,
                            archiveVersionCode
                        )
                    }
                    if (savedCopy == null) null else archivePackageInfo ?: installedInfo
                }

                else -> {
                    devicePackageLookupMap[packageName] = packageName
                    installedInfo = pm.getPackageInfo(packageName)
                    observed = installedApp.resolveLocalBuild(pm, savedPackageInfo, installedInfo)
                    installedOnDeviceMap[packageName] = installedInfo != null
                    savedPackageInfo ?: installedInfo
                }
            }

            val fallbackLabel = if (showAsSaved) {
                installedApp.originalPackageName.takeIf { it.isNotBlank() }
                    ?: savedAppBasePackage(packageName)
            } else {
                packageName
            }
            val installedLabel = if (!mounted && savedArchiveLabel?.evidence == null) {
                installedInfo
                    ?.takeIf { installedApp.acceptsLabelFrom(it.packageName, allowOriginal = true) }
                    ?.let { info -> runCatching { with(pm) { info.resolvedLabel() } }.getOrNull() }
            } else null
            val label = installedAppLabel(savedArchiveLabel, installedLabel, fallbackLabel)
            appLabelMap[packageName] = label.display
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
            PackageResolution(resolvedPackageInfo, observed, label.evidence)
        }
        val key = installedApp.currentPackageName
        packageInfoMap[key] = result?.info
        summaryInputs.update(key, result?.build, result?.label)
        return result?.info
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

    private suspend fun deleteAppEntry(app: InstalledApp): Boolean {
        return try {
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

    private suspend fun normalizeDuplicateSavedEntries(installedApps: List<InstalledApp>): Boolean {
        // When overwrite protection is active, duplicate saved entries for the
        // currently installed variant are intentional and should remain visible.
        if (prefs.enableSavedApps.get() && prefs.disableSavedAppOverwrite.get()) return false
        if (normalizingSavedEntries || installedApps.isEmpty()) return false
        val duplicateSavedEntries = withContext(Dispatchers.IO) {
            val duplicates = mutableListOf<InstalledApp>()
            installedApps
                .groupBy(::appsBasePackage)
                .forEach { (packageName, entries) ->
                    val installedEntries = entries.filter { entry ->
                        entry.installType != InstallType.SAVED && savedApkFile(entry) != null
                    }
                    if (installedEntries.isEmpty()) return@forEach
                    val installedIdentities = installedEntries.mapTo(mutableSetOf()) { app ->
                        savedEntryIdentity(app)
                    }
                    entries
                        .filter { it.installType == InstallType.SAVED }
                        .forEach { savedEntry ->
                            if (savedEntryIdentity(savedEntry) in installedIdentities &&
                                installedAppsRepository.savedApkMatchesPackage(savedEntry, packageName)
                            ) {
                                duplicates += savedEntry
                            }
                        }
                }
            duplicates
        }
        if (duplicateSavedEntries.isEmpty()) return false

        normalizingSavedEntries = true
        try {
            withContext(Dispatchers.IO) {
                duplicateSavedEntries.forEach { savedEntry ->
                    installedAppsRepository.delete(savedEntry)
                    filesystem.getPatchedAppFile(
                        savedEntry.currentPackageName,
                        savedEntry.version
                    ).takeIf { it.exists() }?.delete()
                }
            }
        } finally {
            normalizingSavedEntries = false
        }
        return true
    }

    private suspend fun savedEntryIdentity(app: InstalledApp): String =
        buildSavedAppVariantIdentity(
            appVersion = app.version,
            selectionPayload = app.selectionPayload,
            patchSelection = loadAppliedPatches(app.currentPackageName),
            useMount = app.useMount
        )

    private fun appsBasePackage(app: InstalledApp): String =
        if (app.installType == InstallType.SAVED) {
            savedAppBasePackage(app.currentPackageName)
        } else {
            app.currentPackageName
        }
}

// Main-confined. A slow lookup must not block other cards or restart their summary reads.
internal class AppSummaryInputs(private val clear: (String) -> Unit) {
    private data class Evidence(var build: ObservedBuild, val label: String?) {
        fun accept(app: InstalledApp): Boolean {
            if (build.matches(app)) return true
            // Room can emit the saved APK's corrected code before or after the lookup returns.
            if (app.installType != InstallType.SAVED || app.versionCode == null || app.versionCode != build.versionCode) {
                return false
            }
            val corrected = build.copy(source = build.source.copy(versionCode = app.versionCode))
            if (!corrected.matches(app)) return false
            // From now on a change back to the old code also requires a fresh lookup.
            build = corrected
            return true
        }
    }
    private val resolved = mutableMapOf<String, Evidence>()
    private val pending = linkedSetOf<String>()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private var selections: Map<String, PatchSelection>? = null

    fun updateSelections(next: Map<String, PatchSelection>) {
        val previous = selections
        selections = next
        for (key in resolved.keys) {
            if (previous != null && previous[key] == next[key]) continue
            if (previous != null) clear(key)
            pending.add(key)
        }
        changed.trySend(Unit)
    }

    fun retain(current: Map<String, InstalledApp>) {
        resolved.entries.removeAll { (key, evidence) ->
            val stale = current[key]?.let(evidence::accept) != true
            if (stale) clear(key)
            stale
        }
    }

    fun update(key: String, build: ObservedBuild?, label: String?) {
        // Explicit package refreshes can see a newer position than the active summary read.
        val next = build?.let { Evidence(it.copy(source = it.source.copy(sortOrder = 0)), label) }
        if (resolved[key] == next) return
        clear(key)
        if (next == null) {
            resolved.remove(key)
            return
        }
        resolved[key] = next
        pending.add(key)
        changed.trySend(Unit)
    }

    suspend fun <T> collect(
        apps: List<InstalledApp>,
        load: suspend (InstalledApp, String?, PatchSelection) -> T,
        publish: (String, T) -> Unit,
    ) {
        // A new catalog, history revision or app list invalidates all summaries, not all APKs.
        val current = apps.associateBy(InstalledApp::currentPackageName)
        pending.clear()
        for ((key, evidence) in resolved) {
            // The app list can change while the package scan is suspended on another row.
            if (current[key]?.let(evidence::accept) == true) pending.add(key)
            else clear(key)
        }
        while (true) {
            val key = pending.firstOrNull()
            val stored = selections
            if (key == null || stored == null) {
                changed.receive()
                continue
            }
            pending.remove(key)
            val evidence = resolved[key] ?: continue
            val app = current[key] ?: continue
            if (!evidence.accept(app)) continue
            val summary = load(app.summaryApp(evidence.build) ?: continue, evidence.label, stored[key].orEmpty())
            // A refresh replaces the evidence. A selection change requeues the same install.
            if (resolved[key] === evidence && key !in pending) publish(key, summary)
        }
    }
}

// Wait for this install's lookup rather than briefly showing the first matching variant.
// A completed lookup without a matching code still permits ordinary version-name matching.
internal fun InstalledApp.summaryApp(observed: ObservedBuild?): InstalledApp? {
    if (versionCode != null && installType != InstallType.SAVED) return this
    if (observed == null || !observed.matches(this)) return null
    return copy(versionCode = observed.versionCode)
}

internal fun InstalledApp.resolveLocalBuild(pm: PM, archive: PackageInfo?, device: PackageInfo?): ObservedBuild {
    fun PackageInfo.build() = LocalBuild(packageName, this::versionCodeFor)
    return withLocalBuild(archive?.build(), device?.build()) { path ->
        try {
            File(path).takeIf(File::isFile)?.let(pm::getPackageInfo)?.build()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}

internal fun installedAppBundleSummaries(
    app: InstalledApp,
    stored: PatchSelection,
    sources: List<PatchBundleSource>,
    bundleInfo: Map<Int, PatchBundleInfo.Global>,
    fallbackName: String,
    signatures: Map<Int, ProfileBundleSignature> = bundleInfo.toSignatureMap(noRuntimeInspection = sources),
): List<InstalledAppsViewModel.AppBundleSummary> {
    val (payload, selection) = app.selectionPayload?.resolveSavedSelection(stored, sources, signatures)
        ?: (null to stored)
    val rows = payload.recordedSourceRows(sources)
    val patchedAt = payload?.patchedAt ?: app.createdAt
    val summaries = selection.mapNotNull { (uid, patches) ->
        if (patches.isEmpty()) return@mapNotNull null
        val saved = rows.byId[uid]
        val source = rows.sourcesForAppliedRows[uid]
        val info = source?.let { bundleInfo[it.uid] }
        val title = source?.displayTitle ?: saved?.recordedSourceTitle ?: info?.name
            ?: saved?.let { "$fallbackName (#$uid)" } ?: return@mapNotNull null
        val savedVersion = saved?.version?.takeIf(String::isNotBlank)
        val currentVersion = info?.version?.takeIf(String::isNotBlank) ?: source?.version?.takeIf(String::isNotBlank)
        InstalledAppsViewModel.AppBundleSummary(
            title = title,
            version = savedVersion ?: currentVersion,
            hasUpdate = rows.hasBundleUpdate(uid, currentVersion, info, patchedAt),
            sourceUid = source?.uid,
        )
    }
    // A displaced snapshot can share its number with a live source, but never its name or revision.
    return summaries + rows.displaced.mapNotNull { saved ->
        if (saved.patches.none(String::isNotBlank)) return@mapNotNull null
        val title = saved.recordedSourceTitle ?: "$fallbackName (#${saved.bundleUid})"
        InstalledAppsViewModel.AppBundleSummary(title, saved.version?.takeIf(String::isNotBlank), hasUpdate = false)
    }
}

internal fun List<InstalledAppsViewModel.AppBundleSummary>.withPatchUpdates(
    rows: List<AppliedPatchBundleUi>,
): List<InstalledAppsViewModel.AppBundleSummary> {
    val relevant = rows.filter { it.hasAppPatchUpdate }.mapTo(mutableSetOf()) { it.uid }
    return map { it.copy(hasAppPatchUpdate = it.hasUpdate && it.sourceUid in relevant) }
}
