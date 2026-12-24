/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.data.platform.SharedApkFiles
import androidx.core.content.pm.PackageInfoCompat
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.installer.RootInstaller
import app.universal.patch.manager.domain.installer.installerTokenMatchesPatchMode
import app.universal.patch.manager.domain.installer.shouldApplyProfileInstallerPreference
import app.universal.patch.manager.domain.repository.InstalledAppRepository
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.PatchOptionsRepository
import app.universal.patch.manager.domain.repository.PatchProfileRepository
import app.universal.patch.manager.domain.repository.PatchSelectionRepository
import app.universal.patch.manager.domain.repository.ProfileSourceIndex
import app.universal.patch.manager.domain.repository.resolveWorkerOptions
import app.universal.patch.manager.domain.repository.resolveBatchSourceRows
import app.universal.patch.manager.domain.repository.toConfiguration
import app.universal.patch.manager.domain.repository.toPayload
import app.universal.patch.manager.domain.repository.toSignatureMap
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.patcher.patch.applyAvailability
import app.universal.patch.manager.patcher.patch.forEditedBuilds
import app.universal.patch.manager.patcher.patch.installerTypeFor
import app.universal.patch.manager.patcher.patch.removeGmsCoreSupport
import app.universal.patch.manager.patcher.split.SplitArchiveDisplayResolver
import app.universal.patch.manager.ui.model.DownloadPatchScope
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.ui.model.forPreflight
import app.universal.patch.manager.util.mergeWith
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.savedAppBasePackage
import app.universal.patch.manager.util.PatchSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

// Profile slots are replaced atomically and can be reused while earlier queue items run.
// Only this coordinator owns these copies. Workers and retry drafts borrow them.
internal class BatchProfileInputs(private val directory: File) {
    private val files = mutableSetOf<File>()

    suspend fun snapshot(source: File): File? {
        val context = currentCoroutineContext()
        context.ensureActive()
        return try {
            val resolved = try {
                SharedApkFiles.resolve(source)
            } catch (_: IllegalArgumentException) {
                // A malformed shared reference needs a replacement APK for this item only.
                context.ensureActive()
                return null
            }
            resolved.inputStream().use { input ->
                val copy = File.createTempFile("batch-profile-", ".${source.extension}", directory)
                synchronized(files) { files.add(copy) }
                copy.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        context.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
                copy
            }
        } catch (_: java.io.IOException) {
            // The profile was removed or storage is unavailable. Never reopen the mutable slot.
            context.ensureActive()
            null
        }
    }

    fun owns(file: File): Boolean = synchronized(files) { file in files }

    fun retainOnly(retained: Set<File>) {
        synchronized(files) {
            files.removeAll { it !in retained && (it.delete() || !it.exists()) }
        }
    }
}

// Code adapted from Morphe, see third-party/NOTICE for more information
// https://github.com/MorpheApp/morphe-manager/pull/795
class BatchPlanResolver(
    private val patchBundleRepository: PatchBundleRepository,
    private val installedAppRepository: InstalledAppRepository,
    private val patchSelectionRepository: PatchSelectionRepository,
    private val patchOptionsRepository: PatchOptionsRepository,
    private val patchProfileRepository: PatchProfileRepository,
    private val installerManager: InstallerManager,
    private val rootInstaller: RootInstaller,
    private val prefs: PreferencesManager,
    private val fs: Filesystem,
    private val pm: PM
) {
    internal suspend fun resolve(
        packageNames: List<String>,
        profileInputs: BatchProfileInputs,
        forcedUseMount: Boolean? = null,
        planDownloads: Boolean = false,
    ): List<BatchPatchItem> = coroutineScope {
        packageNames.distinct().map { packageName ->
            async {
                // Keyed by the requested target, so a retry resolves the same saved variant.
                resolveItem(
                    packageName,
                    forcedUseMount = forcedUseMount,
                    planDownloads = planDownloads,
                    profileInputs = profileInputs,
                ).copy(key = packageName)
            }
        }.awaitAll()
    }

    internal suspend fun resolveRetry(
        items: List<BatchPatchItem>,
        profileInputs: BatchProfileInputs,
        forcedUseMount: Boolean?,
        retry: BatchRunState,
    ): List<BatchPatchItem> = coroutineScope {
        items.map { item -> async {
            val request = item.heldBatchConfiguration()
            if (item.hasExplicitInput && item.input == null) {
                // A restored result has no APK. Do not silently substitute an automatic source.
                item.copy(state = BatchItemState.NEEDS_APK, message = null, forceVersionMismatch = false)
            } else if (request == null && !item.hasExplicitInput) {
                // Resolve package requests afresh, but never treat a vanished saved key as a package.
                resolveItem(
                    targetIdentifier = item.key,
                    profileInputs = profileInputs,
                    attachedInput = (item.input as? SelectedApp.Local)?.takeIf { profileInputs.owns(it.file) },
                    recordedPackageName = item.packageName.takeUnless { it == item.key },
                    retry = retry,
                    forcedUseMount = forcedUseMount,
                ).copy(key = item.key)
            } else {
                // Recheck installed inputs and keep any picker edits independently of the input.
                resolveItem(
                    targetIdentifier = item.sourceEntryKey ?: item.key,
                    recordedPackageName = item.packageName,
                    attachedInput = item.input,
                    hasExplicitInput = item.hasExplicitInput,
                    profileInputs = profileInputs,
                    forcedUseMount = forcedUseMount ?: item.useMount,
                    requested = request,
                    retry = retry,
                ).copy(key = item.key, signatureWorkflow = item.signatureWorkflow,
                    hasExplicitInput = item.hasExplicitInput)
            }
        } }.awaitAll()
    }

    suspend fun resolveManual(
        entries: List<ManualBatchPatchEntry>,
        retry: BatchRunState? = null,
    ): List<BatchPatchItem> = coroutineScope {
        val previous = retry?.items?.associateBy { it.key }
        // Each entry is its own item: the same app may be queued once per set of bundles.
        entries.distinctBy { it.key }.map { entry ->
            async {
                val row = previous?.get(entry.key)
                val resolved = resolveItem(
                    targetIdentifier = if (row != null) row.sourceEntryKey else {
                        entry.sourceEntryKey ?: entry.input.packageName
                    },
                    recordedPackageName = row?.packageName
                        ?: entry.input.packageName.takeIf { entry.sourceEntryKey != null },
                    attachedInput = entry.input,
                    forcedUseMount = entry.useMount,
                    requested = entry.requestedConfiguration(),
                    retry = retry,
                )
                resolved.copy(
                    signatureWorkflow = entry.signatureWorkflow ?: resolved.signatureWorkflow,
                    key = entry.key,
                )
            }
        }.awaitAll()
    }

    suspend fun resolve(
        targetIdentifier: String,
        attachedFile: File? = null,
        attachedInput: SelectedApp? = null,
        forcedUseMount: Boolean? = null
    ): BatchPatchItem = resolveItem(targetIdentifier, attachedFile, attachedInput, forcedUseMount)

    private suspend fun resolveItem(
        targetIdentifier: String?,
        attachedFile: File? = null,
        attachedInput: SelectedApp? = null,
        forcedUseMount: Boolean? = null,
        requested: BatchConfiguration? = null,
        recordedPackageName: String? = null,
        retry: BatchRunState? = null,
        planDownloads: Boolean = false,
        profileInputs: BatchProfileInputs? = null,
        hasExplicitInput: Boolean = false,
    ): BatchPatchItem = withContext(Dispatchers.IO) {
        patchBundleRepository.awaitReady()
        val (resolvedPackageName, installedRecord) = resolveBatchTarget(
            installedAppRepository.getAll().first(), targetIdentifier, recordedPackageName
        )
        val sourceEntryKey = installedRecord?.currentPackageName
        val installedInfo = pm.getPackageInfo(resolvedPackageName)
        val trackedInstalledPackageName = installedRecord
            ?.takeIf { it.installType != InstallType.SAVED }
            ?.currentPackageName
            ?.takeIf(String::isNotBlank)
            ?: resolvedPackageName
        val trackedInstalledInfo = if (trackedInstalledPackageName == resolvedPackageName) {
            installedInfo
        } else {
            pm.getPackageInfo(trackedInstalledPackageName)
        }
        suspend fun currentRecord(packageName: String, info: android.content.pm.PackageInfo?) = info?.let {
            installedAppRepository.getCurrentInstalledRecord(
                packageName = packageName,
                installedVersion = it.versionName,
                installedLastUpdateTime = it.lastUpdateTime,
                installedApk = it.applicationInfo?.sourceDir?.let(::File)
            )
        }
        val deviceInstalledRecord = currentRecord(trackedInstalledPackageName, trackedInstalledInfo)
        val targetVersion = resolveBatchTargetVersion(
            selectedRecord = installedRecord,
            currentInstalledRecord = deviceInstalledRecord,
            installedVersion = trackedInstalledInfo?.versionName
        )
        val selectedSavedInfo = installedRecord
            ?.takeIf { it.installType == InstallType.SAVED }
            ?.let { record ->
                fs.getPatchedAppFile(
                    record.currentPackageName,
                    record.version
                ).takeIf(File::isFile)
                    ?.let(pm::getPackageInfo)
            }
        val targetVersionCode = when {
            targetVersion.isNullOrBlank() -> null
            selectedSavedInfo?.versionName?.equals(targetVersion, ignoreCase = true) == true ->
                PackageInfoCompat.getLongVersionCode(selectedSavedInfo)
            installedRecord?.installType != InstallType.SAVED &&
                trackedInstalledInfo?.versionName?.equals(targetVersion, ignoreCase = true) == true ->
                PackageInfoCompat.getLongVersionCode(trackedInstalledInfo)
            else -> null
        }
        val rememberedSourceFile = installedRecord
            ?.repatchSourcePath
            ?.takeIf(String::isNotBlank)
            ?.let(::File)
        suspend fun previewSource(owner: File, excludePatched: Boolean = false) = try {
            currentCoroutineContext().ensureActive()
            val file = SharedApkFiles.resolve(owner)
            if (!file.isFile || (excludePatched && fs.isManagedPatchedAppFile(file))) {
                null
            } else {
                SplitArchiveDisplayResolver.resolvePackageInfo(
                    file, fs.tempDir, pm, currentCoroutineContext()::ensureActive
                )?.let { file to it }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An unreadable previous input must not block a replacement or another source.
            currentCoroutineContext().ensureActive()
            null
        }
        val rememberedPreview = rememberedSourceFile?.let { previewSource(it) }
        val rememberedSourceInfo = rememberedPreview?.second
        val validRememberedSource = rememberedPreview?.first?.takeIf {
            val sourceInfo = rememberedSourceInfo ?: return@takeIf false
            val sourceVersionCode = PackageInfoCompat.getLongVersionCode(sourceInfo)
            sourceInfo.packageName == resolvedPackageName &&
                if (
                    installedRecord.installType == InstallType.SAVED ||
                    deviceInstalledRecord?.currentPackageName == installedRecord.currentPackageName
                ) {
                    true
                } else {
                    (targetVersion == null ||
                        sourceInfo.versionName.equals(targetVersion, ignoreCase = true)) &&
                        (targetVersionCode == null || sourceVersionCode == targetVersionCode)
                }
        }
        val profiles = patchProfileRepository.profilesForPackageFlow(resolvedPackageName)
            .first()
            .filter { it.apkPath?.let(::File)?.isFile == true }
        val profile = profiles.firstOrNull { candidate ->
            targetVersion == null ||
                candidate.apkVersion?.takeIf(String::isNotBlank)
                    ?.equals(targetVersion, ignoreCase = true) == true ||
                candidate.appVersion?.takeIf(String::isNotBlank)
                    ?.equals(targetVersion, ignoreCase = true) == true
        }
        val globalSignatureWorkflow = prefs.injectSignatureMetadataAfterPatching.get()
        val signatureWorkflow = installedRecord?.selectionPayload?.signatureWorkflow
            ?.takeIf { it.remembered }
            ?: PatchProfilePayload.SignatureWorkflow(
                enabled = profile?.payload?.signatureWorkflow?.enabled ?: globalSignatureWorkflow,
                remembered = globalSignatureWorkflow &&
                    (profile?.payload?.signatureWorkflow?.enabled != false)
            )
        val installedRetry = if (retry != null) attachedInput as? SelectedApp.Installed else null
        // Picker changes hold configuration, not the old automatic APK. Only a stock
        // install can move the device target. A sibling output still needs the exact original.
        val replanInstalled = when {
            retry == null || installedRetry == null || profileInputs == null || hasExplicitInput -> false
            installedRecord?.installType == InstallType.SAVED -> !automaticBatchSourceMatchesTarget(
                selectedRecord = installedRecord,
                targetVersion = targetVersion,
                targetVersionCode = targetVersionCode,
                sourceVersion = installedRetry.version,
                sourceVersionCode = installedRetry.versionCode
            )
            else -> targetVersionCode != null && deviceInstalledRecord == null &&
                trackedInstalledPackageName == resolvedPackageName &&
                !retry.installedDuringBatch(resolvedPackageName) &&
                (installedRetry.version != targetVersion || installedRetry.versionCode != targetVersionCode)
        }
        val retainedOriginals = when {
            // The sibling's output may have a different version from the queued input.
            installedRetry != null && !replanInstalled -> installedRetry.versionCode?.let { code ->
                fs.originalAppCandidates(resolvedPackageName, installedRetry.version, code)
            }.orEmpty()
            targetVersion != null && targetVersionCode != null ->
                fs.originalAppCandidates(resolvedPackageName, targetVersion, targetVersionCode)
            targetVersion == null && installedRecord == null ->
                fs.originalAppCandidates(resolvedPackageName)
            else -> emptyList()
        }
        val retainedOriginal = retainedOriginals.firstNotNullOfOrNull { owner ->
            val (file, info) = previewSource(owner, excludePatched = installedRetry != null)
                ?: return@firstNotNullOfOrNull null
            if (info.packageName != resolvedPackageName) return@firstNotNullOfOrNull null
            val code = PackageInfoCompat.getLongVersionCode(info)
            if (installedRetry != null && !replanInstalled) {
                // A stale entry must not hide a later exact original in the legacy location.
                if (info.versionName != installedRetry.version || code != installedRetry.versionCode) {
                    return@firstNotNullOfOrNull null
                }
            } else {
                if (targetVersion != null && !info.versionName.equals(targetVersion, ignoreCase = true)) {
                    return@firstNotNullOfOrNull null
                }
                if (targetVersionCode != null && code != targetVersionCode) return@firstNotNullOfOrNull null
            }
            SelectedApp.Local(
                packageName = resolvedPackageName,
                version = info.versionName.orEmpty(),
                versionCode = code,
                file = file,
                temporary = false
            )
        }

        // Picker changes keep configuration, not an automatic APK. Replan mutable sources
        // and let stale private snapshots fall through to the normal source search.
        val useAttachedInput = profileInputs == null || hasExplicitInput || attachedInput !is SelectedApp.Local ||
            (profileInputs.owns(attachedInput.file) && automaticBatchSourceMatchesTarget(
                selectedRecord = installedRecord,
                targetVersion = targetVersion,
                targetVersionCode = targetVersionCode,
                sourceVersion = attachedInput.version,
                sourceVersionCode = attachedInput.versionCode
            ))
        val input = when {
            attachedInput != null && useAttachedInput && !replanInstalled -> {
                if (attachedInput.packageName != resolvedPackageName) {
                    return@withContext blocked(
                        packageName = resolvedPackageName,
                        appName = appName(installedInfo, resolvedPackageName),
                        state = BatchItemState.NEEDS_APK,
                        message = attachedInput.packageName,
                        sourceEntryKey = sourceEntryKey,
                        signatureWorkflow = signatureWorkflow
                    )
                }
                if (retry != null && attachedInput is SelectedApp.Installed) {
                    val current = installedInfo?.let {
                        SelectedApp.Installed(
                            it.packageName, it.versionName.orEmpty(), PackageInfoCompat.getLongVersionCode(it)
                        )
                    }
                    val record = if (trackedInstalledPackageName == resolvedPackageName) {
                        deviceInstalledRecord
                    } else currentRecord(resolvedPackageName, installedInfo)
                    retry.installedInputForRetry(attachedInput, current, record != null, retainedOriginal)
                } else attachedInput
            }
            attachedFile != null -> {
                val info = pm.getPatchInputInfo(attachedFile)
                if (info == null || info.packageName != resolvedPackageName) {
                    return@withContext blocked(
                        packageName = resolvedPackageName,
                        appName = appName(installedInfo, resolvedPackageName),
                        state = BatchItemState.NEEDS_APK,
                        message = info?.packageName,
                        sourceEntryKey = sourceEntryKey,
                        signatureWorkflow = signatureWorkflow
                    )
                }
                SelectedApp.Local(
                    packageName = resolvedPackageName,
                    version = info.versionName.orEmpty(),
                    versionCode = PackageInfoCompat.getLongVersionCode(info),
                    file = attachedFile,
                    temporary = false
                )
            }
            validRememberedSource != null -> SelectedApp.Local(
                packageName = resolvedPackageName,
                version = rememberedSourceInfo?.versionName ?: targetVersion.orEmpty(),
                versionCode = rememberedSourceInfo?.let {
                    PackageInfoCompat.getLongVersionCode(it)
                },
                file = validRememberedSource,
                temporary = false
            )
            retainedOriginal != null -> retainedOriginal
            profile != null -> {
                val slot = File(requireNotNull(profile.apkPath))
                val profileFile = if (profileInputs == null) slot else profileInputs.snapshot(slot)
                // Snapshots have unique paths. Inspect their base only for the duration of this
                // lookup, keeping the complete archive for the worker and any retry.
                val profileInfo = profileFile?.let { file ->
                    if (profileInputs == null) return@let pm.getPatchInputInfo(file)
                    try {
                        SplitArchiveDisplayResolver.resolvePackageInfo(
                            file, fs.tempDir, pm, currentCoroutineContext()::ensureActive
                        )
                    } catch (_: IllegalArgumentException) {
                        // A legacy profile can contain a split archive that fails entry validation.
                        currentCoroutineContext().ensureActive()
                        null
                    } catch (_: java.io.IOException) {
                        // Even after a successful snapshot, extracting the base can run out of space.
                        currentCoroutineContext().ensureActive()
                        null
                    }
                }
                val profileVersionCode = profileInfo?.let(PackageInfoCompat::getLongVersionCode)
                if (
                    profileFile == null || profileInfo == null ||
                    profileInfo.packageName != resolvedPackageName ||
                    !automaticBatchSourceMatchesTarget(
                        selectedRecord = installedRecord,
                        targetVersion = targetVersion,
                        targetVersionCode = targetVersionCode,
                        sourceVersion = profileInfo.versionName,
                        sourceVersionCode = profileVersionCode
                    )
                ) {
                    null
                } else {
                    SelectedApp.Local(
                        packageName = resolvedPackageName,
                        version = profileInfo.versionName.orEmpty(),
                        versionCode = profileVersionCode,
                        file = profileFile,
                        temporary = false
                    )
                }
            }
            installedInfo != null &&
                deviceInstalledRecord == null &&
                retry?.installedDuringBatch(resolvedPackageName) != true &&
                trackedInstalledPackageName == resolvedPackageName &&
                automaticBatchSourceMatchesTarget(
                    selectedRecord = installedRecord,
                    targetVersion = targetVersion,
                    targetVersionCode = targetVersionCode,
                    sourceVersion = installedInfo.versionName,
                    sourceVersionCode = PackageInfoCompat.getLongVersionCode(installedInfo)
                ) -> SelectedApp.Installed(
                    packageName = resolvedPackageName,
                    version = installedInfo.versionName.orEmpty(),
                    versionCode = PackageInfoCompat.getLongVersionCode(installedInfo)
                )
            else -> null
        }

        if (input == null) {
            val missing = blocked(
                packageName = resolvedPackageName,
                appName = appName(installedInfo, resolvedPackageName),
                state = BatchItemState.NEEDS_APK,
                sourceEntryKey = sourceEntryKey,
                signatureWorkflow = signatureWorkflow
            )
            if (!planDownloads) return@withContext missing
            // A saved variant needs an exact version code. Never substitute for an explicit profile APK.
            if (profile != null || (installedRecord?.installType == InstallType.SAVED && targetVersionCode == null)) {
                return@withContext missing.copy(batchDownloadHandled = true)
            }
            return@withContext missing.copy(version = targetVersion, versionCode = targetVersionCode)
        }

        val scopedBundles = patchBundleRepository.scopedBundleInfoFlow(
            resolvedPackageName,
            input.version,
            input.versionCode, input
        ).first().filter { it.enabled }
        // Keep the full metadata for build detection, but never make a hidden patch selectable or required.
        val allowUniversal = prefs.disableUniversalPatchCheck.get()
        val bundles = scopedBundles.map { it.forPreflight(allowUniversal, requested?.downloadScope) }
            .filter { it.patches.isNotEmpty() }

        val allowIncompatible = prefs.disablePatchVersionCompatCheck.get()
        val hasCompatible = bundles.any {
            it.compatible.isNotEmpty() || it.universal.isNotEmpty()
        }
        val hasIncompatible = bundles.any { it.incompatible.isNotEmpty() }
        val mismatch = !allowIncompatible && !hasCompatible && hasIncompatible
        val selectableByBundle = bundles.associate { bundle ->
            bundle.uid to bundle.patchSequence(allowIncompatible || mismatch)
                .mapTo(mutableSetOf()) { it.name }
        }
        // Keep other-build-only sources for migration; they must not trigger unrelated defaults.
        val bundleMap = scopedBundles.associateBy { it.uid }
        val sources = patchBundleRepository.sources.first()
        val sourceMap = sources.associateBy { it.uid }
        val profileConfiguration = profile?.toConfiguration(bundleMap, sourceMap)
        val storedRows = installedRecord?.let { installedAppRepository.getAppliedPatches(it.currentPackageName) }.orEmpty()
        val (installedPayload, installedSelection) = installedRecord?.selectionPayload?.resolveBatchSourceRows(
            storedRows, sources, patchBundleRepository.allBundlesInfoFlow.first().toSignatureMap(noRuntimeInspection = sources)
        ) ?: (null to storedRows)
        val (storedSelection, editedBuilds) = patchSelectionRepository.getPickerSelection(resolvedPackageName)
        val persistedSelection = storedSelection.forEditedBuilds(scopedBundles, editedBuilds).orEmpty()

        val validSavedConfiguration = installedRecord?.selectionPayload.installedBatchConfiguration(
            installedPayload, installedSelection, sourceMap, resolvedPackageName, bundleMap, selectableByBundle,
        ) ?: sequenceOf(
            profileConfiguration?.let { BatchConfiguration(it.selection, it.options, it.pendingOptions, profile.installerToken) },
            persistedSelection.takeIf { it.isNotEmpty() }?.let { BatchConfiguration(it) },
            profile?.payload.unavailableBatchRequest(profileConfiguration?.selection),
        ).filterNotNull().firstOrNull { candidate ->
            candidate.missingSources.isNotEmpty() || candidate.appliesTo(resolvedPackageName, bundleMap, selectableByBundle)
        }
        val chosen = requested?.forCurrentSources(sourceMap) ?: validSavedConfiguration
        val savedProfileInstallerToken = validSavedConfiguration?.installerToken
        val chooseInstallerPerInstall = prefs.chooseInstallerPerInstall.get()
        val mountRequested = mountRequestedFor(
            forcedUseMount = forcedUseMount,
            rememberedUseMount = installedRecord?.useMount,
            installerToken = savedProfileInstallerToken,
            chooseInstallerPerInstall = chooseInstallerPerInstall,
        )
        val useMount = mountRequested && rootInstaller.hasRootAccess()
        val profileInstallerToken = savedProfileInstallerToken?.takeIf { token ->
            shouldApplyProfileInstallerPreference(
                chooseInstallerPerInstall = chooseInstallerPerInstall,
                installerMatchesPatchMode = installerTokenMatchesPatchMode(
                    installerManager.parseToken(token),
                    useMount
                )
            )
        }
        val installerType = installerTypeFor(useMount)
        val patchesByBundle = bundles.associate { bundle ->
            bundle.uid to bundle.patchSequence(allowIncompatible || mismatch)
                .associateBy(PatchInfo::name)
        }
        val availabilityEnabled = prefs.patchAvailabilityEnabled.get()
        val removeGmsCore = useMount &&
            installerManager.baseInstallerToken(installerManager.getPrimaryToken()) ==
                InstallerManager.Token.AutoSaved &&
            prefs.removeGmsCoreForPrimaryMount.get()
        val requestedSelection = chosen.selectionForInput(bundleMap) {
            bundles.associate { bundle ->
                bundle.uid to bundle.patchSequence(allowIncompatible || mismatch)
                    .filter { it.defaultSelected(installerType, availabilityEnabled) }
                    .mapTo(mutableSetOf()) { it.name }
            }.filterValues { it.isNotEmpty() }
        }
        val roomOptions = if (chosen?.options == null) {
            patchOptionsRepository.getOptionConfiguration(resolvedPackageName, bundleMap)
        } else null
        val savedOptions = chosen?.options ?: roomOptions?.options.orEmpty()
        val pendingOptions = chosen?.pendingOptions ?: roomOptions?.pendingOptions

        val refs = bundles.map { bundle ->
            BatchBundleRef(
                uid = bundle.uid,
                name = bundle.name,
                version = bundle.version,
                patchNames = selectableByBundle[bundle.uid].orEmpty(),
                bundleType = bundle.bundleType,
                usesRevancedPatcher22 = bundle.bundleType == PatchBundleType.REVANCED &&
                    patchBundleRepository.bundleUsesRevancedPatcher22(bundle.uid),
            )
        }
        val plan = resolveBatchApkConfiguration(
            resolvedPackageName, bundleMap, refs, requestedSelection, savedOptions, pendingOptions,
            preserveOnAttach = chosen?.preserveOnAttach == true,
            missingSources = chosen?.missingSources.orEmpty(),
        ) { canonical ->
            canonical.applyAvailability(installerType, patchesByBundle, availabilityEnabled)
                .removeGmsCoreSupport(removeGmsCore)
        }
        val state = plan.stateForInput(hasBundles = bundles.isNotEmpty(), versionMismatch = mismatch)

        BatchPatchItem(
            packageName = resolvedPackageName,
            appName = appName(installedInfo, resolvedPackageName),
            version = input.version,
            versionCode = input.versionCode,
            input = input,
            selection = plan.selection,
            options = plan.options,
            optionDraft = plan.requestOptions.takeUnless { it == plan.options },
            pendingMorpheOptions = if (plan.needsApk) pendingOptions else pendingOptions?.let { payload ->
                // A decoded value now lives in the editable request. Do not restore it again if the user
                // resets it in the editor, but keep rows still waiting for a different APK/source.
                val waiting = payload.bundles.mapNotNull { entry ->
                    val index = bundleMap[entry.bundleUid]?.storedPatchIndex.orEmpty()
                    entry.options.filterKeys { it !in index }.takeIf { it.isNotEmpty() }?.let { entry.copy(options = it) }
                }
                waiting.takeIf { it.isNotEmpty() }?.let { payload.copy(bundles = it) }
            },
            downloadScope = requested?.scopeForRetry(plan.needsApk),
            apkRequiredPatchKeys = plan.apkRequiredKeys,
            downloadBuildPatchKeys = bundleMap.filterValues { it.formFactor != null }.mapValues { (uid, bundle) ->
                bundle.batchApkRequiredKeys(resolvedPackageName, pendingOptions, savedOptions[uid].orEmpty().keys,
                    forDownload = true)
            },
            patchReview = plan.review?.copy(versionMismatch = mismatch),
            preserveOnAttach = plan.preserveOnAttach(requested, chosen),
            followsPickerDefaults = requested?.followsPickerDefaults == true,
            bundles = refs,
            optionBundles = bundleMap.filterValues { bundle ->
                bundle.patches.any { patch -> patch.options.orEmpty().any { it.required } }
            },
            patcherEngine = if (plan.needsApk) null else refs.engineFor(plan.selection),
            state = state,
            sourceEntryKey = sourceEntryKey,
            profileInstallerToken = profileInstallerToken,
            signatureWorkflow = signatureWorkflow,
            useMount = useMount,
        ).retainBatchRequest(chosen, forcedUseMount, sources)
    }.let { if (it.input == null) it.retainBatchRequest(requested, forcedUseMount) else it }

    suspend fun findOutdatedPackages(
        onlyAutoPatchEnabled: Boolean = false
    ): List<String> = withContext(Dispatchers.IO) {
        patchBundleRepository.awaitReady()
        val enabledBundleInfo = patchBundleRepository.enabledBundlesInfoFlow.first()
        val currentVersions = enabledBundleInfo.mapValues { it.value.version }
        val bundleSources = patchBundleRepository.sources.first()
        val bundleSignatures = patchBundleRepository.allBundlesInfoFlow.first().toSignatureMap()
        val installedApps = installedAppRepository.getAll().first()
        val targets = if (onlyAutoPatchEnabled) {
            val enabledTargets = prefs.autoPatchEnabledPackages.get()
            resolveAutoPatchRecords(installedApps, enabledTargets).also { resolved ->
                val normalizedTargets = resolved.mapTo(mutableSetOf()) {
                    it.currentPackageName
                }
                if (normalizedTargets != enabledTargets) {
                    prefs.autoPatchEnabledPackages.update(normalizedTargets)
                }
            }
        } else {
            installedApps
                .groupBy(::batchOriginalPackageName)
                .mapNotNull { (packageName, variants) ->
                    preferredBatchRecord(variants, packageName)
                }
        }

        targets.mapNotNull { target ->
            val storedSelection = installedAppRepository.getAppliedPatches(
                target.currentPackageName
            )
            val (remappedPayload, liveSelection) = target.selectionPayload?.resolveBatchSourceRows(
                storedSelection, bundleSources, bundleSignatures
            ) ?: (null to storedSelection)
            val outdated = isAutoPatchTargetOutdated(
                payload = remappedPayload,
                storedSelection = liveSelection,
                currentVersions = currentVersions
            )
            if (!outdated) return@mapNotNull null
            if (onlyAutoPatchEnabled) {
                target.currentPackageName
            } else {
                batchOriginalPackageName(target)
            }
        }
    }

    suspend fun reattach(item: BatchPatchItem, file: File): BatchPatchItem =
        reattach(item, file, null)

    suspend fun reattach(item: BatchPatchItem, input: SelectedApp): BatchPatchItem =
        reattach(item, null, input)

    private suspend fun reattach(item: BatchPatchItem, file: File?, input: SelectedApp?): BatchPatchItem {
        val resolved = resolveItem(
            targetIdentifier = item.sourceEntryKey,
            recordedPackageName = item.packageName,
            attachedFile = file,
            attachedInput = input,
            forcedUseMount = item.useMount,
            requested = item.heldBatchConfiguration(),
        )
        val checked = if (item.forceVersionMismatch) resolved.withVersionOverride() else resolved
        return checked.copy(
            hasExplicitInput = checked.input != null,
            signatureWorkflow = item.signatureWorkflow,
            key = item.key,
        )
    }

    // Code adapted from Morphe, see third-party/NOTICE for more information.
    // https://github.com/MorpheApp/morphe-manager/pull/747
    private fun mountRequestedFor(
        forcedUseMount: Boolean?,
        rememberedUseMount: Boolean?,
        installerToken: String?,
        chooseInstallerPerInstall: Boolean,
    ): Boolean {
        forcedUseMount?.let { return it }
        rememberedUseMount?.let { return it }
        if (chooseInstallerPerInstall) return false
        installerToken?.let {
            return installerManager.baseInstallerToken(installerManager.parseToken(it)) ==
                InstallerManager.Token.AutoSaved
        }
        return installerManager.baseInstallerToken(installerManager.getPrimaryToken()) ==
            InstallerManager.Token.AutoSaved
    }

    private fun appName(
        info: android.content.pm.PackageInfo?,
        packageName: String
    ): String = info?.let { with(pm) { it.label() } }?.takeIf(String::isNotBlank)
        ?: packageName

    private fun blocked(
        packageName: String,
        appName: String,
        state: BatchItemState,
        message: String? = null,
        input: SelectedApp? = null,
        bundles: List<BatchBundleRef> = emptyList(),
        sourceEntryKey: String? = null,
        signatureWorkflow: PatchProfilePayload.SignatureWorkflow
    ) = BatchPatchItem(
        packageName = packageName,
        appName = appName,
        version = input?.version,
        versionCode = input?.versionCode,
        input = input,
        selection = emptyMap(),
        options = emptyMap(),
        bundles = bundles,
        state = state,
        message = message,
        sourceEntryKey = sourceEntryKey,
        signatureWorkflow = signatureWorkflow
    )
}

internal fun PatchProfilePayload?.installedBatchConfiguration(
    installedPayload: PatchProfilePayload?, installedSelection: PatchSelection, sourceMap: Map<Int, PatchBundleSource>,
    resolvedPackageName: String, bundleMap: Map<Int, PatchBundleInfo.Scoped>, selectableByBundle: PatchSelection,
): BatchConfiguration? {
    val decoded = installedPayload?.toConfiguration(bundleMap, sourceMap)
    val recorded = decoded?.let {
        val full = BatchConfiguration(it.selection, it.options, it.pendingOptions)
        val savedRows = installedPayload.bundles.filterNot { row -> row.repatchOnly || row.appliedOnly }
        if (savedRows.size == installedPayload.bundles.size) return@let full

        // A marker can still resolve after every recorded patch has disappeared. Only a
        // usable saved selection should take precedence over Room's rows and options.
        if (savedRows.isNotEmpty()) {
            val saved = installedPayload.copy(bundles = savedRows).toConfiguration(bundleMap, sourceMap)
            val request = BatchConfiguration(saved.selection, saved.options, saved.pendingOptions)
            if (request.appliesTo(resolvedPackageName, bundleMap, selectableByBundle)) return@let full
        }
        BatchConfiguration(installedSelection.mergeWith(it.selection))
    }
    return sequenceOf(recorded, BatchConfiguration(installedSelection)).filterNotNull().firstOrNull {
        it.appliesTo(resolvedPackageName, bundleMap, selectableByBundle)
    } ?: unavailableBatchRequest(decoded?.selection)
}

// A saved request with no live source is not a request for another bundle's defaults.
internal fun PatchProfilePayload?.unavailableBatchRequest(resolved: PatchSelection?): BatchConfiguration? {
    if (this == null || resolved == null || resolved.isNotEmpty()) return null
    val missing = restoreBatchSelection(this).takeIf { it.isNotEmpty() } ?: return null
    return BatchConfiguration(emptyMap(), options = emptyMap(), preserveOnAttach = true,
        restoredRequest = this, missingSources = missing)
}

internal fun BatchPatchItem.retainBatchRequest(
    request: BatchConfiguration?, forcedUseMount: Boolean?, sources: List<PatchBundleSource> = emptyList(),
): BatchPatchItem {
    if (request == null) return this
    // An invalid attachment returns before source lookup. The next attempt still needs the original identities.
    if (input == null) return copy(
        selection = request.selection, options = request.options.orEmpty(), optionDraft = null,
        selectionPayload = request.restoredRequest, pendingMorpheOptions = request.pendingOptions,
        downloadScope = request.downloadScope,
        useMount = forcedUseMount ?: useMount, preserveOnAttach = request.preserveOnAttach,
        followsPickerDefaults = request.followsPickerDefaults,
    )
    val recorded = request.restoredRequest?.takeUnless { request.followsPickerDefaults } ?: return this
    // Missing sources still need the original request. A validation review already has concrete IDs.
    if (state == BatchItemState.NEEDS_APK || !patchReview?.missing.isNullOrEmpty()) {
        return copy(restoredRequest = recorded, selectionPayload = recorded)
    }
    // Once the download scope is consumed, replay only this APK's choices against the same source identities.
    val scope = request.downloadScope
    if (scope != null && (scope.followsDefaults || scope.editedBuilds.isNotEmpty())) {
        val resolved = preflightSelection.toPayload(sources, emptyMap(), options)
            ?.withBatchPreflightOptions(this, pending = null)
        if (resolved != null) return copy(
            restoredRequest = recorded.copy(bundles = resolved.bundles), selectionPayload = null,
            pendingMorpheOptions = null,
        )
    }
    return copy(restoredRequest = recorded, selectionPayload = null)
}

/** An untouched plan may consult saved profiles; a picker reset uses the current APK's defaults instead. */
internal fun BatchPatchItem.heldBatchConfiguration(): BatchConfiguration? =
    if (preserveOnAttach || followsPickerDefaults) BatchConfiguration(selection, requestOptions, pendingMorpheOptions,
        preserveOnAttach = preserveOnAttach, followsPickerDefaults = followsPickerDefaults,
        downloadScope = downloadScope, restoredRequest = restoredRequest ?: selectionPayload?.takeIf { input == null }) else null

internal fun ManualBatchPatchEntry.requestedConfiguration() = BatchConfiguration(selection, options, pendingMorpheOptions,
    preserveOnAttach = preserveOnAttach, followsPickerDefaults = !preserveOnAttach,
    restoredRequest = restoredRequest, downloadScope = downloadScope)

internal fun BatchConfiguration?.selectionForInput(
    scoped: Map<Int, PatchBundleInfo.Scoped> = emptyMap(), defaults: () -> PatchSelection,
): PatchSelection {
    if (this == null || followsPickerDefaults) return defaults()
    return downloadScope?.resolve(selection, scoped, defaults) ?: selection
}

internal data class BatchConfiguration(
    val selection: PatchSelection,
    val options: Options? = null,
    val pendingOptions: PatchProfilePayload? = null,
    val installerToken: String? = null,
    val preserveOnAttach: Boolean = false,
    val followsPickerDefaults: Boolean = false,
    val restoredRequest: PatchProfilePayload? = null,
    val missingSources: PatchSelection = emptyMap(),
    val downloadScope: DownloadPatchScope? = null,
) {
    // Once an explicit download resolves, pin its concrete selection but keep the picker visibility policy.
    fun scopeForRetry(needsApk: Boolean): DownloadPatchScope? = when {
        needsApk || followsPickerDefaults -> downloadScope
        downloadScope?.allowUniversal == false -> DownloadPatchScope(allowUniversal = false)
        else -> null
    }

    fun forCurrentSources(sources: Map<Int, PatchBundleSource>): BatchConfiguration {
        val recorded = restoredRequest ?: return this
        val index = ProfileSourceIndex(sources)
        val missing = mutableListOf<PatchProfilePayload.Bundle>()
        val remappedBuilds = mutableMapOf<Int, Set<String>>()
        // Never pass a displaced UID to the APK or option resolvers, even when the patch names match.
        val live = recorded.copy(bundles = recorded.bundles.mapNotNull { row ->
            val source = index.sourceFor(row)
            if (source == null) missing += row
            source?.let {
                val builds = downloadScope?.editedBuilds?.get(row.bundleUid)
                if (builds != null) remappedBuilds[it.uid] = remappedBuilds[it.uid].orEmpty() + builds
                row.copy(bundleUid = it.uid)
            }
        })
        return copy(
            selection = restoreBatchSelection(live), options = emptyMap(),
            downloadScope = downloadScope?.copy(editedBuilds = remappedBuilds),
            pendingOptions = live.takeIf { it.bundles.isNotEmpty() },
            missingSources = if (followsPickerDefaults) emptyMap() else restoreBatchSelection(recorded.copy(bundles = missing)),
        )
    }

    fun appliesTo(packageName: String, scoped: Map<Int, PatchBundleInfo.Scoped>, selectable: PatchSelection) =
        selection.any { (uid, keys) ->
            val bundle = scoped[uid] ?: return@any false
            bundle.resolveStoredSelection(keys).any { it in selectable[uid].orEmpty() } ||
                keys.intersect(bundle.batchApkRequiredKeys(packageName, pendingOptions, options?.get(uid).orEmpty().keys)).isNotEmpty()
        }
}

internal data class BatchApkConfiguration(
    val selection: PatchSelection,
    val requestOptions: Options,
    val apkRequiredKeys: PatchSelection,
    // The unchanged request cannot run on this APK. A review permits an explicit replacement.
    val needsApk: Boolean,
    val review: BatchPatchReview? = null,
) {
    // Blocked rows hold the original request. Runnable rows only submit selected options.
    val options = if (needsApk) requestOptions else requestOptions.forBatchSelection(selection)

    // An unknown build can expose several sets of defaults. Only hold an actual request or saved choice.
    fun preserveOnAttach(requested: BatchConfiguration?, chosen: BatchConfiguration?): Boolean =
        requested?.preserveOnAttach == true || (needsApk && chosen?.followsPickerDefaults == false)

    fun stateForInput(hasBundles: Boolean, versionMismatch: Boolean): BatchItemState =
        if (review != null) BatchItemState.MISSING_PATCHES else resolveManualBatchItemState(
            resolvedState = if (versionMismatch) BatchItemState.VERSION_MISMATCH else BatchItemState.READY,
            hasInput = true, hasBundles = hasBundles, hasSelection = selection.isNotEmpty(),
            needsBuildApk = needsApk,
        )
}

internal fun PatchSelection.requiresBatchApk(apkRequiredKeys: PatchSelection): Boolean =
    any { (uid, keys) -> keys.any { it in apkRequiredKeys[uid].orEmpty() } }

internal fun PatchBundleInfo.Scoped.batchApkRequiredKeys(
    packageName: String, pending: PatchProfilePayload?, typedKeys: Set<String>,
    forDownload: Boolean = false,
): Set<String> {
    if (bundleType != PatchBundleType.MORPHE) return emptySet()
    val pendingAliases = pending?.bundles.orEmpty().filter { it.bundleUid == uid }
        .flatMapTo(typedKeys.toMutableSet()) { it.options.keys }.intersect(ambiguousMorpheNames)
    fun PatchInfo.targetFactors() = anyPackageFormFactors + compatiblePackages.orEmpty()
        .filter { it.packageName == packageName }.map { it.formFactor }
    // A detected form factor already proves the bundle distinguishes builds. A plugin cannot inherit it.
    val checkBuild = if (formFactor != null) forDownload else patches.asSequence().flatMap { it.targetFactors().asSequence() }
        .filterNotNull().distinct().take(2).count() == 2
    if (!checkBuild && pendingAliases.isEmpty()) return unresolvedMorpheOptionKeys
    return buildSet {
        addAll(unresolvedMorpheOptionKeys)
        for (patch in patches) {
            val aliases = patch.formerMorpheIds + listOfNotNull(patch.legacyMorpheName)
            // Even a patch covering every build declared in the bundle can reject another APK build.
            val targets = patch.targetFactors()
            val buildSpecific = checkBuild && targets.isNotEmpty() && null !in targets
            if (buildSpecific || aliases.any { it in pendingAliases }) {
                add(patch.name)
                addAll(aliases)
            }
        }
    }
}

/** Plan against one metadata snapshot. A version match (or override) does not identify a build. */
internal fun resolveBatchApkConfiguration(
    packageName: String,
    scoped: Map<Int, PatchBundleInfo.Scoped>,
    bundles: List<BatchBundleRef>,
    requested: PatchSelection,
    options: Options,
    pending: PatchProfilePayload?,
    preserveOnAttach: Boolean = false,
    missingSources: PatchSelection = emptyMap(),
    applyAvailability: (PatchSelection) -> PatchSelection = { it },
): BatchApkConfiguration {
    val apkRequired = scoped.mapValues { (uid, bundle) -> bundle.batchApkRequiredKeys(packageName, pending, options[uid].orEmpty().keys) }
        .filterValues { it.isNotEmpty() }
    val narrowed = requested.mapValues { (uid, keys) -> scoped[uid]?.narrowDownloadedVariants(keys) ?: keys }
    val canonical = narrowed.mapValues { (uid, keys) -> scoped[uid]?.resolveStoredSelection(keys).orEmpty() }
    val available = bundles.associate { it.uid to it.patchNames }
    val selected = applyAvailability(canonical.availableBatchSelection(available))
    fun PatchSelection.withMissingSources(): PatchSelection = if (missingSources.isEmpty()) this else toMutableMap().apply {
        for ((uid, keys) in missingSources) put(uid, get(uid).orEmpty() + keys)
    }
    val held = requested.withMissingSources()
    // A missing patch must not unlock the picker for an unresolved or wrong APK build.
    if (narrowed.requiresBatchApk(apkRequired) || selected.requiresBatchApk(apkRequired)) {
        return BatchApkConfiguration(held, options, apkRequired, needsApk = true)
    }
    val missing = if (!preserveOnAttach) emptyMap() else narrowed.mapValues { (uid, keys) ->
        val kept = selected[uid].orEmpty()
        val index = scoped[uid]?.storedPatchIndex.orEmpty()
        keys.filterTo(mutableSetOf()) { key -> index[key]?.name?.let(kept::contains) != true }
    }.filterValues { it.isNotEmpty() }.withMissingSources()
    // Resolve aliases and deferred values for every editable patch before narrowing the worker input.
    val editable = pending.resolveWorkerOptions(options, available, scoped,
        otherEngineOptions = options.forBatchSelection(available))
    if (missing.isEmpty()) return BatchApkConfiguration(
        selected, editable, apkRequired, needsApk = false,
        review = bundles.selectionReview(selected, editable, scoped),
    )

    val review = if (bundles.any { it.patchNames.isNotEmpty() }) {
        BatchPatchReview(selected, editable, missing, missingSources = missingSources)
    } else null
    return BatchApkConfiguration(held, options, apkRequired, needsApk = true, review = review)
}

internal fun resolveManualBatchItemState(
    resolvedState: BatchItemState,
    hasInput: Boolean,
    hasBundles: Boolean,
    hasSelection: Boolean,
    needsBuildApk: Boolean = false,
): BatchItemState = when {
    !hasInput -> resolvedState
    needsBuildApk -> BatchItemState.NEEDS_APK
    !hasBundles -> BatchItemState.NO_PATCHES
    resolvedState == BatchItemState.VERSION_MISMATCH -> BatchItemState.VERSION_MISMATCH
    !hasSelection -> BatchItemState.NO_PATCHES
    else -> BatchItemState.READY
}

internal fun PatchSelection.availableBatchSelection(available: PatchSelection): PatchSelection =
    mapValues { (uid, patches) -> patches intersect available[uid].orEmpty() }.filterValues { it.isNotEmpty() }

internal fun Options.forBatchSelection(selection: PatchSelection): Options = mapValues { (uid, rows) ->
    rows.filterKeys { it in selection[uid].orEmpty() }
}.filterValues { it.isNotEmpty() }

internal fun isUserBatchSelectionAllowed(count: Int): Boolean = count >= 2

internal fun isAutoPatchTargetOutdated(
    payload: PatchProfilePayload?,
    storedSelection: PatchSelection,
    currentVersions: Map<Int, String?>
): Boolean {
    // Repair markers carry patch keys, not versions. Keep the stored-selection fallback for untracked UIDs.
    val trackedBundles = payload?.bundles.orEmpty().filterNot { it.repatchOnly }
    val trackedUids = trackedBundles.mapTo(mutableSetOf()) { it.bundleUid }
    if (trackedBundles.any { bundle ->
            val currentVersion = currentVersions[bundle.bundleUid] ?: return@any false
            bundle.version == null || bundle.version != currentVersion
        }
    ) {
        return true
    }
    return storedSelection.keys.any { bundleUid ->
        bundleUid !in trackedUids && currentVersions[bundleUid] != null
    }
}

internal fun resolveAutoPatchRecords(
    records: List<InstalledApp>,
    enabledTargets: Set<String>
): List<InstalledApp> {
    if (records.isEmpty() || enabledTargets.isEmpty()) return emptyList()
    val recordsByKey = records.associateBy(InstalledApp::currentPackageName)
    return enabledTargets
        .mapNotNull { target ->
            recordsByKey[target] ?: preferredBatchRecord(records, target)
        }
        .distinctBy(InstalledApp::currentPackageName)
        .groupBy(::batchOriginalPackageName)
        .toSortedMap()
        .values
        .mapNotNull { selectedVariants ->
            selectedVariants.maxWithOrNull(
                compareBy<InstalledApp> { it.createdAt }
                    .thenBy { it.currentPackageName }
            )
        }
}

internal fun batchOriginalPackageName(app: InstalledApp): String =
    app.originalPackageName.takeIf(String::isNotBlank)
        ?: savedAppBasePackage(app.currentPackageName)

internal fun hasBatchShortcutTarget(
    records: List<InstalledApp>,
    originalPackageName: String,
    hasSavedCopy: (InstalledApp) -> Boolean
): Boolean = records.any { record ->
    batchOriginalPackageName(record) == originalPackageName && hasSavedCopy(record)
}

internal fun selectedBatchTargetIdentifiers(
    records: List<InstalledApp>,
    selectedEntryKeys: Set<String>
): List<String> = records
    .asSequence()
    .filter { it.currentPackageName in selectedEntryKeys }
    .groupBy(::batchOriginalPackageName)
    .values
    .mapNotNull { selectedVariants ->
        selectedVariants.maxWithOrNull(
            compareBy<InstalledApp> { it.createdAt }
                .thenBy { it.currentPackageName }
        )
    }
    .map(InstalledApp::currentPackageName)

internal data class BatchTarget(val packageName: String, val record: InstalledApp?)

internal fun resolveBatchTarget(
    records: List<InstalledApp>,
    targetIdentifier: String?,
    recordedPackageName: String? = null,
): BatchTarget {
    val exact = records.firstOrNull { it.currentPackageName == targetIdentifier }
    // Installing a sibling can consume a saved variant. Never use the missing key as an APK
    // package or adopt another saved row, even on a later attachment attempt.
    if (exact == null && recordedPackageName != null) return BatchTarget(recordedPackageName, null)
    val packageName = resolveBatchPackageName(exact, requireNotNull(targetIdentifier))
    return BatchTarget(packageName, exact ?: preferredBatchRecord(records, packageName))
}

internal fun resolveBatchPackageName(
    exactRecord: InstalledApp?,
    targetIdentifier: String
): String = exactRecord?.let(::batchOriginalPackageName) ?: targetIdentifier

internal fun resolveBatchTargetVersion(
    selectedRecord: InstalledApp?,
    currentInstalledRecord: InstalledApp?,
    installedVersion: String?
): String? = if (
    selectedRecord?.installType != InstallType.SAVED &&
    selectedRecord != null &&
    currentInstalledRecord == null &&
    !installedVersion.isNullOrBlank()
) {
    installedVersion
} else {
    selectedRecord?.version
}

internal fun automaticBatchSourceMatchesTarget(
    selectedRecord: InstalledApp?,
    targetVersion: String?,
    targetVersionCode: Long?,
    sourceVersion: String?,
    sourceVersionCode: Long?
): Boolean {
    if (selectedRecord?.installType != InstallType.SAVED) {
        // A retry can reuse a private snapshot without going through the profile version filter.
        return (targetVersion == null || sourceVersion.equals(targetVersion, ignoreCase = true)) &&
            (targetVersionCode == null || sourceVersionCode == targetVersionCode)
    }
    return targetVersionCode != null &&
        sourceVersion?.equals(targetVersion, ignoreCase = true) == true &&
        sourceVersionCode == targetVersionCode
}

internal fun preferredBatchRecord(
    records: List<InstalledApp>,
    packageName: String
): InstalledApp? = records
    .asSequence()
    .filter {
        it.currentPackageName == packageName ||
            batchOriginalPackageName(it) == packageName
    }
    .maxWithOrNull(
        compareBy<InstalledApp> { it.createdAt }
            .thenBy { it.currentPackageName }
    )
