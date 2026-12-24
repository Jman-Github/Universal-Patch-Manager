package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.util.awaitBrowserApk
import android.app.Application
import android.content.pm.PackageInfo
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.universal.patch.manager.R
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.domain.installer.copyInstallPayloadTo
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import androidx.documentfile.provider.DocumentFile
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.ui.model.SupportedVersionInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.patcher.split.SplitArchiveDisplayResolver
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.APK_FILE_EXTENSIONS
import app.universal.patch.manager.util.resolveSupportedApkExtension
import app.universal.patch.manager.util.resolveAppDisplayLabel
import app.universal.patch.manager.patcher.morphe.MorpheRuntimeBridge
import app.universal.patch.manager.util.noPatchesForBuild
import app.universal.patch.manager.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.coroutineContext

// Keep unconfirmed picks in Filesystem.tempDir. Only the exact inspected file may enter
// saved UI state. Register its new path before cancellation can discard the IO result.
internal suspend fun File.promoteApprovedInput(
    directory: File,
    prefix: String,
    onMoved: (File) -> Unit
): File = withContext(Dispatchers.IO) {
    val target = File.createTempFile(prefix, ".$extension", directory)
    try {
        java.nio.file.Files.move(
            toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING
        )
        onMoved(target)
        target
    } catch (error: Throwable) {
        target.delete()
        throw error
    }
}

// A reference copied from a document is not a durable pool owner. Snapshot its payload
// and archive suffix before package inspection, then release the guard before prompting.
internal suspend fun File.materializeStagedInput(workspace: File): File {
    require(parentFile == workspace) { "Cannot replace an external APK" }
    return CacheCleanupGuard.withCacheInUse {
        val source = SharedApkFiles.resolve(this)
        if (source === this) return@withCacheInUse this
        require(source.isFile && source.extension in APK_FILE_EXTENSIONS) { "Invalid shared APK" }
        val copy = File.createTempFile("local-input-", ".${source.extension}", workspace)
        try {
            source.inputStream().use { input -> copy.outputStream().use { input.copyInstallPayloadTo(it) } }
            require(copy.length() > 0 && SharedApkFiles.resolve(copy) === copy) { "Invalid shared APK payload" }
            java.nio.file.Files.delete(toPath())
            copy
        } catch (error: Throwable) {
            copy.delete()
            throw error
        }
    }
}

class AppSelectorViewModel(
    private val app: Application,
    private val pm: PM,
    fs: Filesystem,
    private val patchBundleRepository: PatchBundleRepository,
) : ViewModel() {
    private val storageInputDir = fs.uiTempDir
    private val splitWorkspace = fs.tempDir
    val appList = pm.appList.shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    private val storageSelectionChannel = Channel<SelectedApp.Local>(
        capacity = Channel.BUFFERED,
        onUndeliveredElement = { selected ->
            selected.file.delete()
            consumeStorageSelectionResult()
        }
    )
    val storageSelectionFlow = storageSelectionChannel.receiveAsFlow()
    var storageSelectionInProgress by mutableStateOf(false)
        private set

    private val installedSplitBuilds = combine(
        patchBundleRepository.appListBundleInfoFlow
            .map { bundles -> bundles.values.flatMapTo(mutableSetOf()) { it.splitBuildPackages } }
            .distinctUntilChanged(),
        appList.map { apps ->
            buildMap {
                for (entry in apps) {
                    val info = entry.packageInfo ?: continue
                    val apk = info.applicationInfo?.sourceDir ?: continue
                    put(entry.packageName, apk to info.lastUpdateTime)
                }
            }
        }.distinctUntilChanged()
    ) { splitPackages, installedApks ->
        if (splitPackages.isEmpty()) return@combine emptyMap()
        withContext(Dispatchers.IO) {
            buildMap {
                for (name in splitPackages) {
                    val apk = installedApks[name]?.first ?: continue
                    val build = MorpheRuntimeBridge.apkFormFactor(File(apk)) ?: continue
                    put(name, build)
                }
            }
        }
    }

    val bundleSuggestionsByApp =
        combine(
            patchBundleRepository.appListBundleInfoFlow,
            patchBundleRepository.appListSuggestedVersionsByBundle,
            patchBundleRepository.sources,
            installedSplitBuilds
        ) { bundleInfo, bundleVersions, sources, installedBuilds ->
            val result = mutableMapOf<String, MutableList<BundleVersionSuggestion>>()
            val displayNames = sources.associate { source ->
                source.uid to source.displayTitle
            }

            bundleInfo.forEach { (bundleUid, info) ->
                val packageSupport = mutableMapOf<String, BundleSupportAccumulator>()

                info.patches.forEach { patch ->
                    patch.compatiblePackages?.forEach target@{ compatible ->
                        val build = installedBuilds[compatible.packageName]
                        if (build != null && info.splitsBuildsOf(compatible.packageName) &&
                            compatible.formFactor != null && compatible.formFactor != build
                        ) return@target
                        val accumulator =
                            packageSupport.getOrPut(compatible.packageName) {
                                BundleSupportAccumulator(
                                    mutableSetOf(),
                                    mutableSetOf(),
                                    mutableSetOf(),
                                    mutableMapOf(),
                                    false
                                )
                            }
                        if (info.bundleType == PatchBundleType.MORPHE || info.bundleType == PatchBundleType.RESEAM) {
                            compatible.versionCodes.orEmpty().forEach { (version, codes) ->
                                accumulator.versionCodes.getOrPut(version) { mutableSetOf() } += codes
                            }
                        }
                        val versions = compatible.versions
                        if (versions.isNullOrEmpty()) {
                            accumulator.supportsAllVersions = true
                        } else {
                            val experimentalVersions = compatible.experimentalVersions.orEmpty().toSet()
                            accumulator.versions += versions
                            accumulator.experimentalVersions += experimentalVersions
                            accumulator.stableVersions += versions.filterNot { it in experimentalVersions }
                        }
                    }
                }

                packageSupport.forEach { (packageName, support) ->
                    val build = installedBuilds[packageName]?.takeIf { info.splitsBuildsOf(packageName) }
                    val recommended = if (build == null) {
                        bundleVersions[bundleUid]?.get(packageName)
                    } else {
                        patchBundleRepository.suggestedVersionsForBundle(
                            info.forPackage(packageName, version = null, apkFormFactor = build)
                        )[packageName]
                    }
                    if (
                        recommended == null &&
                        support.versions.isEmpty() &&
                        !support.supportsAllVersions
                    ) return@forEach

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

                    val suggestions = result.getOrPut(packageName) { mutableListOf() }
                    suggestions += BundleVersionSuggestion(
                        bundleUid = bundleUid,
                        bundleName = displayNames[bundleUid]
                            ?.takeIf { it.isNotBlank() }
                            ?: info.name,
                        recommendedVersion = recommended,
                        recommendedVersionCodes = recommended?.let(support.versionCodes::get).orEmpty(),
                        recommendedVersionExperimental = recommendedExperimental,
                        otherSupportedVersions = otherVersions,
                        supportsAllVersions = support.supportsAllVersions
                    )
                }
            }

            result.mapValues { (_, values) ->
                values.sortedBy { it.bundleName.lowercase(Locale.ROOT) }
            }
        }
            .flowOn(Dispatchers.Default)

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

    fun loadLabel(app: PackageInfo?): String {
        val fallback = this.app.getString(R.string.not_installed)
        return resolveAppDisplayLabel(this.app, app, app?.packageName ?: fallback, requireMetadataLabel = true)
            ?: app?.packageName ?: fallback
    }

    fun dismissNonSuggestedVersionDialog() {
        nonSuggestedVersionDialogSubject?.file?.delete()
        nonSuggestedVersionDialogSubject = null
        nonSuggestedVersionDialogSuggestedVersion = null
        nonSuggestedVersionDialogSuggestedVersionCodes = emptySet()
        nonSuggestedVersionDialogRequiresUniversalEnabled = false
    }

    fun dismissUniversalFallbackDialog() {
        universalFallbackDialogSubject?.file?.delete()
        clearUniversalFallbackDialog()
    }

    private fun clearUniversalFallbackDialog() {
        universalFallbackDialogSubject = null
        universalFallbackDialogSuggestedVersion = null
    }

    override fun onCleared() {
        // Cancel rather than close so queued picks are released even without a collector.
        storageSelectionChannel.cancel()
        dismissUniversalFallbackDialog()
        dismissNonSuggestedVersionDialog()
        super.onCleared()
    }

    fun continueWithUniversalFallback() = viewModelScope.launch {
        val staged = universalFallbackDialogSubject ?: return@launch
        if (storageSelectionInProgress) return@launch
        storageSelectionInProgress = true
        // Take ownership before suspending. A receiver can clear this view model inside trySend.
        clearUniversalFallbackDialog()
        dismissNonSuggestedVersionDialog()
        val pick = StoragePick().apply { pending = staged.file }
        try {
            sendApprovedStorageApp(staged, pick)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            coroutineContext.ensureActive()
            app.toast(app.getString(R.string.failed_to_load_apk))
        } finally {
            pick.pending?.let {
                storageSelectionInProgress = false
                it.delete()
            }
        }
    }

    fun consumeStorageSelectionResult() {
        storageSelectionInProgress = false
    }

    fun handleStorageResult(uri: Uri) = selectStorage { loadSelectedFile(uri, it) }

    fun handleStorageFile(file: File) = selectStorage { loadSelectedFile(file, it) }

    // Equal search parameters still represent different visits to the browser.
    class BrowserDownload(val pkg: String, val version: String?, val codes: Set<Long>, val since: Long)
    var browserDownload by mutableStateOf<BrowserDownload?>(null)
        private set
    private var browserStaging: Job? = null

    fun cancelBrowserDownload() {
        browserDownload = null
        browserStaging?.cancel()
    }

    fun expectDownload(pkg: String, version: String?, codes: Set<Long>) {
        cancelBrowserDownload()
        browserDownload = BrowserDownload(pkg, version, codes, System.currentTimeMillis())
    }

    suspend fun watchDownload(expected: BrowserDownload) {
        if (browserDownload !== expected) return
        val file = awaitBrowserApk(pm, expected.pkg, expected.version, expected.codes, expected.since)
        // Keep the old job visible to manual picks until its cleanup finishes.
        browserStaging?.join()
        coroutineContext.ensureActive()
        if (browserDownload !== expected) return
        browserDownload = null
        browserStaging = selectStorage(fromBrowser = true) { loadSelectedFile(file, it) }
    }

    // Keep ownership outside withContext: cancellation can discard a completed IO result.
    private class StoragePick {
        var pending: File? = null
    }

    private fun selectStorage(
        fromBrowser: Boolean = false,
        load: suspend (StoragePick) -> StorageApkLoadResult
    ): Job {
        if (!fromBrowser) cancelBrowserDownload()
        val previous = browserStaging
        return viewModelScope.launch {
            // Let the cancelled pick reset its progress before the next one starts.
            previous?.join()
            if (storageSelectionInProgress) return@launch
            storageSelectionInProgress = true
            val pick = StoragePick()
            try {
                when (val result = withContext(Dispatchers.IO) { load(pick) }) {
                    is StorageApkLoadResult.Success -> {
                        if (handleSelectedStorageApp(result.app, pick)) pick.pending = null
                    }
                    StorageApkLoadResult.InvalidType -> {
                        storageSelectionInProgress = false
                        app.toast(app.getString(R.string.selected_file_not_supported_apk))
                    }
                    StorageApkLoadResult.Failed -> {
                        storageSelectionInProgress = false
                        app.toast(app.getString(R.string.failed_to_load_apk))
                    }
                }
            } catch (cancelled: CancellationException) {
                storageSelectionInProgress = false
                throw cancelled
            } catch (_: Exception) {
                storageSelectionInProgress = false
                coroutineContext.ensureActive()
                app.toast(app.getString(R.string.failed_to_load_apk))
            } finally {
                pick.pending?.let { file ->
                    withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                }
            }
        }
    }

    internal val architectureCheck = ApkArchitectureCheck(app.cacheDir)

    private suspend fun sendApprovedStorageApp(staged: SelectedApp.Local, pick: StoragePick) {
        val selectedApp = staged.copy(
            file = staged.file.promoteApprovedInput(storageInputDir, "selector-") { pick.pending = it }
        )
        coroutineContext.ensureActive()
        storageSelectionChannel.trySend(selectedApp).getOrThrow()
        pick.pending = null
    }

    // True once the channel or a version dialog owns the file.
    private suspend fun handleSelectedStorageApp(staged: SelectedApp.Local, pick: StoragePick): Boolean {
        if (!architectureCheck.confirm(staged.file)) {
            storageSelectionInProgress = false
            return false
        }
        val assessment =
            patchBundleRepository.assessVersionSelection(
                staged.packageName,
                staged.version,
                staged.versionCode,
                staged
            )
        coroutineContext.ensureActive()
        dismissUniversalFallbackDialog()
        dismissNonSuggestedVersionDialog()
        if (assessment.isAllowed) {
            sendApprovedStorageApp(staged, pick)
            return true
        }

        storageSelectionInProgress = false
        app.noPatchesForBuild(assessment.missingBuild)?.let { message ->
            app.toast(message)
            return false
        }
        if (assessment.canContinueWithUniversalFallback) {
            universalFallbackDialogSubject = staged
            universalFallbackDialogSuggestedVersion = assessment.suggestedVersion
        } else {
            nonSuggestedVersionDialogSubject = staged
            nonSuggestedVersionDialogSuggestedVersion = assessment.suggestedVersion
            nonSuggestedVersionDialogSuggestedVersionCodes = assessment.suggestedVersionCodes
            nonSuggestedVersionDialogRequiresUniversalEnabled =
                assessment.requiresUniversalPatchesEnabled
        }
        return true
    }

    private suspend fun loadSelectedFile(uri: Uri, pick: StoragePick): StorageApkLoadResult =
        app.contentResolver.openInputStream(uri)?.use { stream ->
            val extension = resolveExtension(uri)
            if (extension.isBlank()) return@use StorageApkLoadResult.InvalidType
            val destination = prepareInputFile(extension, pick)
            destination.outputStream().use { stream.copyInstallPayloadTo(it) }
            loadStagedInput(destination, pick)
        } ?: StorageApkLoadResult.Failed

    private suspend fun loadSelectedFile(file: File, pick: StoragePick): StorageApkLoadResult {
        if (!file.exists()) return StorageApkLoadResult.Failed
        val extension = file.extension.lowercase(Locale.ROOT)
            .takeIf { it in APK_FILE_EXTENSIONS }
            ?: "apk"
        val destination = prepareInputFile(extension, pick)
        file.inputStream().use { stream ->
            destination.outputStream().use { stream.copyInstallPayloadTo(it) }
        }
        return loadStagedInput(destination, pick)
    }

    private fun resolveExtension(uri: Uri): String {
        val document = DocumentFile.fromSingleUri(app, uri)
        val mime = app.contentResolver.getType(uri)
        return resolveSupportedApkExtension(document?.name, mime).orEmpty()
    }

    private fun prepareInputFile(extension: String, pick: StoragePick): File {
        val sanitized = extension.lowercase(Locale.ROOT).takeIf { it.matches(Regex("^[a-z0-9]{1,10}$")) }
            ?: "apk"
        return File.createTempFile("selector-", ".$sanitized", splitWorkspace).also { pick.pending = it }
    }

    private suspend fun loadStagedInput(destination: File, pick: StoragePick): StorageApkLoadResult {
        val checkCancelled = coroutineContext::ensureActive
        val source = destination.materializeStagedInput(splitWorkspace)
        pick.pending = source
        val input = SplitApkPreparer.prepareLocalInput(
            source = source,
            workspace = splitWorkspace,
            checkCancelled = checkCancelled,
            moveStagedCopy = true,
            readPackage = pm::getPatchInputInfo
        ) ?: return StorageApkLoadResult.Failed
        // prepareLocalInput can move the private copy to a new .apks path.
        pick.pending = input.file
        val info = input.standalonePackage ?: SplitArchiveDisplayResolver.resolvePackageInfo(
            input.file, splitWorkspace, pm, checkCancelled
        ) ?: return StorageApkLoadResult.Failed
        checkCancelled()
        val selected = SelectedApp.Local(
            packageName = info.packageName,
            version = info.versionName ?: if (input.standalonePackage == null) {
                app.getString(R.string.app_version_unspecified)
            } else "",
            file = input.file,
            temporary = true,
            resolved = true,
            versionCode = pm.getVersionCode(info)
        )
        return StorageApkLoadResult.Success(selected)
    }
}

private sealed interface StorageApkLoadResult {
    data class Success(val app: SelectedApp.Local) : StorageApkLoadResult
    data object InvalidType : StorageApkLoadResult
    data object Failed : StorageApkLoadResult
}

data class BundleVersionSuggestion(
    val bundleUid: Int,
    val bundleName: String,
    val recommendedVersion: String?,
    val recommendedVersionCodes: Set<Long>,
    val recommendedVersionExperimental: Boolean,
    val otherSupportedVersions: List<SupportedVersionInfo>,
    val supportsAllVersions: Boolean
)

private data class BundleSupportAccumulator(
    val versions: MutableSet<String>,
    val stableVersions: MutableSet<String>,
    val experimentalVersions: MutableSet<String>,
    val versionCodes: MutableMap<String, MutableSet<Long>>,
    var supportsAllVersions: Boolean
)
