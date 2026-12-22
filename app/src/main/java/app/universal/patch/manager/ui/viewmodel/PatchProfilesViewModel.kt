package app.universal.patch.manager.ui.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.data.room.options.Option.SerializedValue as StoredOptionSerializedValue
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.bundles.PatchBundleSource.Extensions.asRemoteOrNull
import app.universal.patch.manager.domain.bundles.RemotePatchBundle
import app.universal.patch.manager.domain.installer.copyInstallPayloadTo
import app.universal.patch.manager.domain.repository.DuplicatePatchProfileNameException
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.PatchProfile
import app.universal.patch.manager.domain.repository.PatchProfileRepository
import app.universal.patch.manager.domain.repository.ProfileSourceIndex
import app.universal.patch.manager.domain.repository.resolvePatchProfileAppVersion
import app.universal.patch.manager.domain.repository.launchAvailability
import app.universal.patch.manager.domain.repository.remapLocalBundles
import app.universal.patch.manager.domain.repository.toSignatureMap
import app.universal.patch.manager.domain.repository.profileSignature
import app.universal.patch.manager.domain.repository.toConfiguration
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.patcher.split.SplitArchiveDisplayResolver
import app.universal.patch.manager.util.APK_FILE_EXTENSIONS
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.mutableStateSetOf
import app.universal.patch.manager.util.tag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import app.universal.patch.manager.ui.model.SelectedApp
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

data class PatchProfileListItem(
    val id: Int,
    val name: String,
    val packageName: String,
    val appVersion: String?,
    val apkPath: String?,
    val apkSourcePath: String?,
    val apkVersion: String?,
    val useSelectedApkVersion: Boolean,
    val autoPatch: Boolean,
    val installerToken: String?,
    val autoInstall: Boolean,
    val signatureWorkflow: PatchProfilePayload.SignatureWorkflow,
    val bundleCount: Int,
    val bundleNames: List<String>,
    val createdAt: Long,
    val bundleDetails: List<BundleDetail>
)

enum class BundleSourceType {
    Remote,
    Local
}

data class ProfileBundleRow(
    val index: Int,
    val uid: Int,
    val sourceName: String?,
    val sourceEndpoint: String?,
    val patches: List<String>,
    val liveUid: Int?,
    val displayName: String?,
    val type: BundleSourceType
) {
    val isAvailable get() = liveUid != null
    val label get() = displayName ?: uid.toString()
}

data class BundleDetail(
    val row: ProfileBundleRow,
    val options: Map<String, List<BundleOptionDisplay>>,
    val patchLabels: Map<String, String> = emptyMap(),
) {
    val patchCount get() = row.patches.size
}

private val morpheIdSuffix = Regex(""" \[morphe:[0-9a-f]{32}\]$""")

internal fun PatchProfilePayload.Bundle.profilePatchLabels(scoped: PatchBundleInfo.Scoped?) =
    patches.associateWith { key ->
        scoped?.storedPatchIndex?.get(key)?.displayName?.takeIf { it.isNotBlank() }
            ?: patchDisplayInfo?.get(key)?.label?.takeIf { it.isNotBlank() }
            ?: key.replace(morpheIdSuffix, "").ifBlank { key }
    }

internal fun ProfileSourceIndex.profileBundleRow(index: Int, bundle: PatchProfilePayload.Bundle): ProfileBundleRow {
    val source = sourceFor(bundle)
    return ProfileBundleRow(
        index, bundle.bundleUid, bundle.sourceName, bundle.sourceEndpoint, bundle.patches,
        source?.uid, source?.displayTitle ?: bundle.displayName ?: bundle.sourceName, source.determineType(bundle)
    )
}

internal fun PatchProfilePayload.replaceProfileBundle(
    row: ProfileBundleRow, target: PatchBundleSource, sources: List<PatchBundleSource>
): PatchProfilePayload? {
    // A missing source and its live sibling can share a UID. Recheck the selected row after the dialog.
    val saved = bundles.getOrNull(row.index) ?: return null
    val index = ProfileSourceIndex(sources.associateBy { it.uid })
    if (index.profileBundleRow(row.index, saved) != row) return null
    val replacement = saved.copy(
        bundleUid = target.uid,
        displayName = target.displayTitle,
        sourceName = target.patchBundle?.manifestAttributes?.name ?: target.name,
        sourceEndpoint = target.asRemoteOrNull?.endpoint
    )
    return copy(bundles = bundles.toMutableList().apply { this[row.index] = replacement })
}

data class BundleOptionDisplay(
    val key: String,
    val label: String,
    val value: String,
    val displayValue: String
)

data class RemoteBundleOption(
    val uid: Int,
    val displayName: String,
    val version: String?,
    val patchCount: Int,
    val patchNamesLowercase: Set<String>
)

private fun Any?.toDisplayString(): String = when (this) {
    null -> ""
    is Boolean, is Number -> toString()
    is String -> this
    is List<*> -> joinToString(", ", prefix = "[", postfix = "]")
    else -> toString()
}

private fun <T> Map<String, T>.getIgnoreCase(key: String): T? =
    this[key]
        ?: this[key.trim()]
        ?: entries.singleOrNull { it.key.trim().equals(key.trim(), ignoreCase = true) }?.value

internal fun PatchProfilePayload.Bundle.profileOptionDisplays(
    scoped: PatchBundleInfo.Scoped?,
    resolvedOptions: Map<String, Map<String, Any?>> = emptyMap(),
): Map<String, List<BundleOptionDisplay>> = buildMap {
    val index = scoped?.storedPatchIndex.orEmpty()
    val pending = scoped?.unresolvedMorpheOptionKeys.orEmpty()
    val selected = patches.toSet()
    val cached = optionDisplayInfo.orEmpty()
    // Resolved options can span several saved rows. Only show this row's keys, including
    // former IDs, and keep its spelling rather than caching a second entry for the current ID.
    val byPatch = (selected + options.keys + cached.keys).groupBy { key ->
        val stored = key.trim()
        val exact = index[key] ?: index[stored]
        when {
            exact != null -> exact.name
            pending.any { it.equals(stored, ignoreCase = true) } -> key
            else -> index.getIgnoreCase(stored)?.name ?: key
        }
    }
    for ((name, keys) in byPatch) {
        val patch = index[name]
        val current = resolvedOptions[name].orEmpty()
        // The index has already grouped known aliases. A second case-insensitive lookup could
        // borrow a value from a different, case-sensitive ID.
        val saved = if (patch == null) options.getIgnoreCase(name) else keys.firstNotNullOfOrNull(options::get)
        val labels = if (patch == null) cached.getIgnoreCase(name) else keys.firstNotNullOfOrNull(cached::get)
        if (patch?.options.isNullOrEmpty() && current.isEmpty() && saved.isNullOrEmpty() && labels.isNullOrEmpty()) continue
        val entries = buildBundleOptionDisplays(current, saved.orEmpty(), patch?.options.orEmpty(), labels.orEmpty())
        val displayKeys = keys.filter(selected::contains).ifEmpty { listOf(keys.first()) }
        for (key in displayKeys) put(key, entries)
    }
}

private fun buildBundleOptionDisplays(
    resolvedValues: Map<String, Any?>,
    storedValues: Map<String, StoredOptionSerializedValue>,
    metadataOptions: List<app.universal.patch.manager.patcher.patch.Option<*>>,
    fallbackDisplayEntries: Map<String, PatchProfilePayload.OptionDisplayInfo>
): List<BundleOptionDisplay> {
    val metadataByKey = metadataOptions.associateBy { it.key }
    val orderedKeys = buildSet {
        addAll(metadataOptions.map { it.key })
        addAll(resolvedValues.keys)
        addAll(storedValues.keys)
        addAll(fallbackDisplayEntries.keys)
    }

    return orderedKeys.map { key ->
        val option = metadataByKey[key]
        val fallbackEntry = fallbackDisplayEntries[key]
        val stored = storedValues[key]
        val effectiveValue = when {
            key in resolvedValues -> resolvedValues[key]
            stored == null -> option?.default
            option != null -> runCatching { stored.deserializeFor(option) }.getOrNull()
            else -> null
        }
        val presetLabel = if (option != null && effectiveValue != null) {
            option.presets?.entries?.firstOrNull { (_, presetValue) -> presetValue == effectiveValue }?.key
        } else {
            null
        }
        val label = option?.title ?: fallbackEntry?.label ?: key
        val resolved = if (key in resolvedValues) effectiveValue.toDisplayString() else null
        val raw = resolved ?: stored?.toJsonString()
        val displayValue = presetLabel
            ?: resolved
            ?: effectiveValue?.toDisplayString()
            ?: fallbackEntry?.displayValue
            ?: raw
            ?: ""
        BundleOptionDisplay(
            key = key,
            label = label,
            value = raw ?: effectiveValue?.toDisplayString().orEmpty(),
            displayValue = displayValue
        )
    }
}

private fun PatchProfile.effectiveAppVersion(): String? =
    resolvePatchProfileAppVersion(appVersion, apkPath, apkVersion, useSelectedApkVersion)

class PatchProfilesViewModel(
    private val app: Application,
    private val pm: PM,
    private val filesystem: Filesystem,
    private val patchProfileRepository: PatchProfileRepository,
    private val patchBundleRepository: PatchBundleRepository
) : ViewModel() {
    enum class Event {
        DELETE_SELECTED,
        CANCEL
    }

    enum class ChangeUidResult {
        SUCCESS,
        PROFILE_OR_BUNDLE_NOT_FOUND,
        TARGET_NOT_FOUND
    }

    enum class RenameResult {
        SUCCESS,
        DUPLICATE_NAME,
        FAILED
    }

    enum class VersionUpdateResult {
        SUCCESS,
        PROFILE_NOT_FOUND,
        FAILED
    }

    enum class ReplaceRemoteBundleResult {
        SUCCESS,
        INCOMPATIBLE,
        PROFILE_OR_BUNDLE_NOT_FOUND,
        TARGET_NOT_FOUND,
        FAILED
    }

    enum class ApkSelectionResult {
        SUCCESS,
        CLEARED,
        PROFILE_NOT_FOUND,
        INVALID_FILE,
        PACKAGE_MISMATCH,
        FAILED
    }

    val selectedProfiles = mutableStateSetOf<Int>()
    private val splitWorkspace = filesystem.tempDir

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                profileApkCommit.withLock { recoverProfileApks() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(tag, "Failed to recover patch profile APKs", error)
            }
        }
    }

    val profiles = combine(
        patchProfileRepository.profilesFlow(),
        patchBundleRepository.bundleInfoFlow,
        patchBundleRepository.sources
    ) { profiles, bundleInfoMap, sources ->
        val sourceMap = sources.associateBy { it.uid }
        val signatureMap = bundleInfoMap.toSignatureMap()
        val availableIds = profiles.map { it.uid }.toSet()
        selectedProfiles.retainAll(availableIds)
        profiles.map { profile ->
            val workingPayload = profile.payload.remapLocalBundles(sources, signatureMap)
            val sourceIndex = ProfileSourceIndex(sourceMap)
            val workingProfile = profile.copy(payload = workingPayload)
            val effectiveAppVersion = workingProfile.effectiveAppVersion()
            val scopedBundles = bundleInfoMap.mapValues { (_, info) ->
                info.forPackage(profile.packageName, effectiveAppVersion)
            }
            val optionsByBundle = workingProfile.toConfiguration(scopedBundles, sourceMap).options
            var payloadNeedsDisplayUpdate = false
            val updatedBundles = workingPayload.bundles.toMutableList()
            val bundleDetails = workingPayload.bundles.mapIndexed { bundleIndex, bundle ->
                val row = sourceIndex.profileBundleRow(bundleIndex, bundle)
                val scopedInfo = row.liveUid?.let(scopedBundles::get)
                val resolvedOptions = row.liveUid?.let(optionsByBundle::get).orEmpty()
                val optionDisplays = bundle.profileOptionDisplays(scopedInfo, resolvedOptions)
                val optionDisplayInfoMap = optionDisplays
                    .filterValues { it.isNotEmpty() }
                    .mapValues { (_, entries) ->
                        entries.associate { entry ->
                            entry.key to PatchProfilePayload.OptionDisplayInfo(entry.label, entry.displayValue)
                        }
                    }
                val normalizedDisplayInfo = optionDisplayInfoMap.takeIf { it.isNotEmpty() }
                if (bundle.optionDisplayInfo != normalizedDisplayInfo) {
                    payloadNeedsDisplayUpdate = true
                    updatedBundles[bundleIndex] = bundle.copy(optionDisplayInfo = normalizedDisplayInfo)
                }
                BundleDetail(row, optionDisplays, bundle.profilePatchLabels(scopedInfo))
            }

            if (workingPayload !== profile.payload || payloadNeedsDisplayUpdate) {
                val newPayload = workingPayload.copy(bundles = updatedBundles)
                viewModelScope.launch(Dispatchers.Default) {
                    patchProfileRepository.updateRemappedPayload(profile.uid, profile.payload, newPayload)
                }
            }

            PatchProfileListItem(
                id = profile.uid,
                name = profile.name,
                packageName = profile.packageName,
                appVersion = profile.appVersion,
                apkPath = profile.apkPath,
                apkSourcePath = profile.apkSourcePath,
                apkVersion = profile.apkVersion,
                useSelectedApkVersion = profile.useSelectedApkVersion,
                autoPatch = profile.autoPatch,
                installerToken = profile.installerToken,
                autoInstall = profile.autoInstall,
                signatureWorkflow = workingPayload.signatureWorkflow,
                bundleCount = workingPayload.bundles.size,
                bundleNames = bundleDetails.map { it.row.label },
                createdAt = profile.createdAt,
                bundleDetails = bundleDetails
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val remoteBundleOptions = combine(
        patchBundleRepository.sources,
        patchBundleRepository.bundleInfoFlow
    ) { sources, bundleInfoMap ->
        val remoteSources = sources.filterIsInstance<RemotePatchBundle>().associateBy { it.uid }
        bundleInfoMap.mapNotNull { (uid, info) ->
            val source = remoteSources[uid] ?: return@mapNotNull null
            RemoteBundleOption(
                uid = uid,
                displayName = source.displayTitle,
                version = info.version,
                patchCount = info.patches.size,
                patchNamesLowercase = info.patches.profileSignature().acceptedKeys
            )
        }.sortedBy { it.displayName.lowercase() }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    suspend fun resolveProfile(profileId: Int): PatchProfileLaunchData? {
        val profile = patchProfileRepository.getProfile(profileId) ?: return null
        val sourcesList = patchBundleRepository.sources.first()
        val bundleInfoSnapshot = patchBundleRepository.bundleInfoFlow.first()
        val signatureMap = bundleInfoSnapshot.toSignatureMap()
        val remappedPayload = profile.payload.remapLocalBundles(sourcesList, signatureMap)
        val workingProfile = if (remappedPayload === profile.payload) profile else profile.copy(payload = remappedPayload)
        val effectiveAppVersion = workingProfile.effectiveAppVersion()
        val scopedBundles = patchBundleRepository
            .scopedBundleInfoFlow(workingProfile.packageName, effectiveAppVersion, selectedApp =
                workingProfile.apkPath?.let(::File)?.takeIf { it.isFile }?.let { apk ->
                    SelectedApp.Local(workingProfile.packageName, workingProfile.apkVersion.orEmpty(), apk, temporary = false)
                })
            .first()
            .associateBy { it.uid }
        val sources = sourcesList.associateBy { it.uid }
        val configuration = workingProfile.toConfiguration(scopedBundles, sources)
        val availability = workingProfile.payload.launchAvailability(sources, scopedBundles, bundleInfoSnapshot)
        return PatchProfileLaunchData(
            profile = workingProfile,
            missingBundles = configuration.missingBundles,
            changedBundles = configuration.changedBundles,
            availableBundleCount = availability.availableBundleCount,
            containsUniversalPatches = availability.containsUniversalPatches
        )
    }

    suspend fun deleteProfile(profileId: Int) {
        deleteProfilesWithApks(listOf(profileId))
    }

    private suspend fun deleteProfilesWithApks(ids: List<Int>) {
        try {
            withContext(Dispatchers.IO) {
                profileApkCommit.withLock {
                    val previous = patchProfileRepository.profilesFlow().first().filter { it.uid in ids }
                    // A deleted row cannot identify its files on restart. Leave an exact ID marker
                    // until cleanup succeeds, including when Room commits just before process death.
                    for (profile in previous) {
                        val marker = deletionMarker(profile.uid)
                        if (!marker.createNewFile() && !marker.isDeletionMarker()) {
                            throw IOException("Invalid profile deletion marker")
                        }
                    }
                    ensureActive()
                    withContext(NonCancellable) {
                        if (ids.size == 1) patchProfileRepository.deleteProfile(ids.single())
                        else patchProfileRepository.deleteProfiles(ids)
                        val remaining = patchProfileRepository.profilesFlow().first()
                        val active = remaining.mapNotNullTo(hashSetOf()) { it.apkPath?.let(::File)?.canonicalFile }
                        for (profile in previous) {
                            if (remaining.any { it.uid == profile.uid }) continue
                            if (deleteOwnedProfileApk(profile.uid, profile.apkPath, active)) {
                                deletionMarker(profile.uid).delete()
                            }
                        }
                        selectedProfiles.removeAll(ids.toSet() - remaining.map { it.uid }.toSet())
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(tag, "Failed to delete patch profiles", error)
        }
    }

    suspend fun renameProfile(profileId: Int, name: String): RenameResult {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return RenameResult.FAILED
        return withContext(Dispatchers.Default) {
            val profile = patchProfileRepository.getProfile(profileId)
                ?: return@withContext RenameResult.FAILED
            try {
                val updated = patchProfileRepository.updateProfile(
                    uid = profileId,
                    packageName = profile.packageName,
                    appVersion = profile.appVersion,
                    name = trimmed,
                    payload = profile.payload
                )
                if (updated != null) RenameResult.SUCCESS else RenameResult.FAILED
            } catch (duplicate: DuplicatePatchProfileNameException) {
                RenameResult.DUPLICATE_NAME
            } catch (t: Exception) {
                Log.e(tag, "Failed to rename patch profile", t)
                RenameResult.FAILED
            }
        }
    }

    suspend fun updateProfileVersion(
        profileId: Int,
        version: String?,
        useSelectedApkVersion: Boolean = false
    ): VersionUpdateResult =
        withContext(Dispatchers.Default) {
            val profile = patchProfileRepository.getProfile(profileId)
                ?: return@withContext VersionUpdateResult.PROFILE_NOT_FOUND
            val sanitized = version?.trim()?.takeUnless { it.isBlank() }
            return@withContext try {
                val updated = patchProfileRepository.updateProfile(
                    uid = profileId,
                    packageName = profile.packageName,
                    appVersion = sanitized,
                    name = profile.name,
                    payload = profile.payload,
                    useSelectedApkVersion = useSelectedApkVersion
                )
                if (updated != null) VersionUpdateResult.SUCCESS else VersionUpdateResult.FAILED
            } catch (t: Exception) {
                Log.e(tag, "Failed to update patch profile version", t)
                VersionUpdateResult.FAILED
            }
        }

    suspend fun updateProfileApk(
        profileId: Int,
        file: File,
        confirm: suspend (File) -> Boolean
    ): ApkSelectionResult? = withContext(Dispatchers.IO) {
        var pending: File? = null
        try {
            val checkCancelled = coroutineContext::ensureActive
            val input = try {
                CacheCleanupGuard.withCacheInUse {
                    // The source or its shared reference may change while the warning is visible.
                    // Publish the private copy we checked, never another read of the original path.
                    val source = SharedApkFiles.resolve(file)
                    if (!source.isFile) return@withCacheInUse null
                    val extension = source.extension.lowercase(Locale.ROOT)
                        .takeIf { it in APK_FILE_EXTENSIONS } ?: "apk"
                    // Filesystem clears this workspace on restart, including abandoned prompts.
                    val destination = File.createTempFile("profile_${profileId}_", ".$extension", filesystem.tempDir)
                    pending = destination
                    source.inputStream().use { input ->
                        destination.outputStream().use { input.copyInstallPayloadTo(it) }
                    }
                    // Use the same archive identity for the warning, retained slot and worker.
                    try {
                        SplitApkPreparer.prepareLocalInput(
                            source = destination,
                            workspace = splitWorkspace,
                            checkCancelled = checkCancelled,
                            moveStagedCopy = true,
                            readPackage = pm::getPatchInputInfo
                        )?.also { pending = it.file }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.e(tag, "Failed to inspect patch profile APK", error)
                        null
                    }
                } ?: return@withContext ApkSelectionResult.INVALID_FILE
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(tag, "Failed to copy patch profile APK", error)
                return@withContext ApkSelectionResult.FAILED
            }
            val destination = input.file
            ensureActive()
            if (!confirm(destination)) return@withContext null
            CacheCleanupGuard.withCacheInUse {
                val packageInfo = input.standalonePackage ?: try {
                    SplitArchiveDisplayResolver.resolvePackageInfo(destination, splitWorkspace, pm, checkCancelled)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(tag, "Failed to resolve package info for patch profile APK", error)
                    null
                }
                ensureActive()
                if (packageInfo == null) return@withCacheInUse ApkSelectionResult.INVALID_FILE

                // Only serialize publication. Other picks can scan and prompt independently.
                profileApkCommit.withLock {
                    val profile = patchProfileRepository.getProfile(profileId)
                        ?: return@withLock ApkSelectionResult.PROFILE_NOT_FOUND
                    if (packageInfo.packageName != profile.packageName) {
                        return@withLock ApkSelectionResult.PACKAGE_MISMATCH
                    }
                    val version = packageInfo.versionName?.takeIf { it.isNotBlank() } ?: profile.appVersion.orEmpty()
                    ensureActive()
                    val otherInputs = otherProfileApks(profileId)
                    val retained = try {
                        val active = otherInputs + listOfNotNull(profile.apkPath?.let(::File)?.canonicalFile)
                        promoteProfileApk(profileId, destination, active)
                    } catch (error: IOException) {
                        Log.e(tag, "Failed to retain patch profile APK", error)
                        return@withLock ApkSelectionResult.FAILED
                    }
                    // Roll back before unlocking. A later pick may reuse this slot immediately.
                    var committed = false
                    try {
                        ensureActive()
                        withContext(NonCancellable) commit@{
                            patchProfileRepository.updateProfileApk(
                                profileId,
                                retained.absolutePath,
                                version,
                                file.absolutePath,
                                appVersion = profile.appVersion,
                                useSelectedApkVersion = true
                            ) ?: return@commit ApkSelectionResult.FAILED
                            committed = true
                            deleteOwnedProfileApk(profileId, profile.apkPath, otherInputs + retained)
                            ApkSelectionResult.SUCCESS
                        }
                    } finally {
                        if (!committed) retained.delete()
                    }
                }
            }
        } finally {
            pending?.delete()
        }
    }

    // Only these two names per supported extension are reserved. Room identifies the active
    // slot after a crash on either side of its write. Never sweep by prefix or timestamp.
    private fun profileApkSlots(profileId: Int, extension: String): List<File> {
        val target = filesystem.getPatchProfileInputFile(profileId, extension)
        return listOf(target, target.resolveSibling("${target.nameWithoutExtension}_alternate.$extension"))
    }

    private fun promoteProfileApk(profileId: Int, staged: File, active: Set<File>): File {
        val slots = profileApkSlots(profileId, staged.extension)
        requireNotNull(slots.first().parentFile).mkdirs()
        val retained = slots.firstOrNull { !Files.isSymbolicLink(it.toPath()) && it.canonicalFile !in active }
            ?: throw IOException("No inactive profile APK slot")
        Files.move(staged.toPath(), retained.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return retained
    }

    private suspend fun otherProfileApks(profileId: Int): Set<File> =
        patchProfileRepository.profilesFlow().first().filter { it.uid != profileId }
            .mapNotNullTo(hashSetOf()) { it.apkPath?.let(::File)?.canonicalFile }

    private fun deletionMarker(id: Int) =
        filesystem.getPatchProfileInputFile(id, "apk").resolveSibling(".profile_$id.deleting")

    private fun File.isDeletionMarker() = isFile && !Files.isSymbolicLink(toPath()) && length() == 0L

    // Read Room inside the publication lock, never from a previously emitted UI snapshot.
    private suspend fun recoverProfileApks() {
        val rows = patchProfileRepository.profilesFlow().first()
        val active = rows.mapNotNullTo(hashSetOf()) { it.apkPath?.let(::File)?.canonicalFile }
        val ids = rows.mapTo(mutableSetOf()) { it.uid }
        val directory = deletionMarker(0).parentFile ?: return
        for (entry in directory.listFiles().orEmpty()) {
            val id = entry.name.removePrefix(".profile_").removeSuffix(".deleting").toIntOrNull() ?: continue
            if (entry == deletionMarker(id) && entry.isDeletionMarker()) ids.add(id)
        }
        for (id in ids) {
            if (deleteOwnedProfileApk(id, null, active)) {
                deletionMarker(id).takeIf { it.isDeletionMarker() }?.delete()
            }
        }
    }

    private fun deleteOwnedProfileApk(profileId: Int, path: String?, active: Set<File>): Boolean {
        val candidates = APK_FILE_EXTENSIONS.flatMap { profileApkSlots(profileId, it) }.toMutableList()
        // An older unique file is ours only if the previous row named it explicitly.
        val old = path?.let(::File)
        if (old != null && old.extension in APK_FILE_EXTENSIONS &&
            old.parentFile == filesystem.getPatchProfileInputFile(profileId, old.extension).parentFile &&
            old.nameWithoutExtension.matches(Regex("profile_${profileId}_-?[0-9]+"))
        ) candidates.add(old)
        var complete = true
        for (file in candidates) {
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) continue
            if (file !in active && file.canonicalFile !in active && !file.delete()) complete = false
        }
        return complete
    }

    suspend fun clearProfileApk(profileId: Int): ApkSelectionResult = withContext(Dispatchers.IO) {
        CacheCleanupGuard.withCacheInUse {
            profileApkCommit.withLock {
                val profile = patchProfileRepository.getProfile(profileId)
                    ?: return@withLock ApkSelectionResult.PROFILE_NOT_FOUND
                val active = otherProfileApks(profileId)
                ensureActive()
                withContext(NonCancellable) clear@{
                    patchProfileRepository.updateProfileApk(
                        profileId,
                        null,
                        null,
                        null,
                        appVersion = if (profile.useSelectedApkVersion) null else profile.appVersion,
                        useSelectedApkVersion = false
                    ) ?: return@clear ApkSelectionResult.FAILED
                    deleteOwnedProfileApk(profileId, profile.apkPath, active)
                    ApkSelectionResult.CLEARED
                }
            }
        }
    }

    private companion object {
        val profileApkCommit = Mutex()
    }

    suspend fun updateProfileSignatureWorkflow(
        profileId: Int,
        workflow: PatchProfilePayload.SignatureWorkflow
    ): Boolean = withContext(Dispatchers.IO) {
        patchProfileRepository.updateProfileSignatureWorkflow(profileId, workflow) != null
    }

    suspend fun updateProfileAutoPatch(profileId: Int, enabled: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            patchProfileRepository.updateProfileAutoPatch(profileId, enabled) != null
        }

    suspend fun updateProfileInstaller(
        profileId: Int,
        installerToken: String?,
        autoInstall: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        patchProfileRepository.updateProfileInstaller(profileId, installerToken, autoInstall) != null
    }

    suspend fun changeLocalBundleUid(
        profileId: Int,
        row: ProfileBundleRow,
        newUid: Int
    ): ChangeUidResult = withContext(Dispatchers.Default) {
        val profile = patchProfileRepository.getProfile(profileId)
            ?: return@withContext ChangeUidResult.PROFILE_OR_BUNDLE_NOT_FOUND
        val sourcesList = patchBundleRepository.sources.first()
        val remappedPayload = profile.payload.remapLocalBundles(sourcesList)
        val targetSource = sourcesList.firstOrNull { it.uid == newUid && it.asRemoteOrNull == null }
            ?: return@withContext ChangeUidResult.TARGET_NOT_FOUND

        val updated = remappedPayload.replaceProfileBundle(row, targetSource, sourcesList)
            ?: return@withContext ChangeUidResult.PROFILE_OR_BUNDLE_NOT_FOUND
        if (patchProfileRepository.updateRemappedPayload(profileId, profile.payload, updated)) {
            ChangeUidResult.SUCCESS
        } else {
            ChangeUidResult.PROFILE_OR_BUNDLE_NOT_FOUND
        }
    }

    suspend fun replaceRemoteBundle(
        profileId: Int,
        row: ProfileBundleRow,
        targetUid: Int,
        requiredPatchesLowercase: Set<String>,
        allowIncompatible: Boolean = false
    ): ReplaceRemoteBundleResult = withContext(Dispatchers.Default) {
        val profile = patchProfileRepository.getProfile(profileId)
            ?: return@withContext ReplaceRemoteBundleResult.PROFILE_OR_BUNDLE_NOT_FOUND
        if (requiredPatchesLowercase.isEmpty() && !allowIncompatible) {
            return@withContext ReplaceRemoteBundleResult.INCOMPATIBLE
        }
        if (!allowIncompatible) {
            val bundleInfoSnapshot = patchBundleRepository.bundleInfoFlow.first()
            val targetInfo = bundleInfoSnapshot[targetUid]
                ?: return@withContext ReplaceRemoteBundleResult.INCOMPATIBLE
            val availablePatches = targetInfo.patches.profileSignature().acceptedKeys
            if (!requiredPatchesLowercase.all { it in availablePatches }) {
                return@withContext ReplaceRemoteBundleResult.INCOMPATIBLE
            }
        }
        val sourcesList = patchBundleRepository.sources.first()
        val targetSource = sourcesList.firstOrNull { it.uid == targetUid }?.asRemoteOrNull
            ?: return@withContext ReplaceRemoteBundleResult.TARGET_NOT_FOUND
        val remappedPayload = profile.payload.remapLocalBundles(sourcesList)
        val updated = remappedPayload.replaceProfileBundle(row, targetSource, sourcesList)
            ?: return@withContext ReplaceRemoteBundleResult.PROFILE_OR_BUNDLE_NOT_FOUND
        if (!patchProfileRepository.updateRemappedPayload(profileId, profile.payload, updated)) {
            ReplaceRemoteBundleResult.FAILED
        } else {
            ReplaceRemoteBundleResult.SUCCESS
        }
    }

    fun toggleSelection(profileId: Int) {
        setSelection(profileId, profileId !in selectedProfiles)
    }

    fun handleEvent(event: Event) {
        when (event) {
            Event.CANCEL -> selectedProfiles.clear()
            Event.DELETE_SELECTED -> viewModelScope.launch(Dispatchers.Default) {
                val ids = selectedProfiles.toList()
                if (ids.isEmpty()) return@launch
                deleteProfilesWithApks(ids)
            }
        }
    }

    fun setSelection(profileId: Int, shouldSelect: Boolean) {
        if (shouldSelect) {
            selectedProfiles.add(profileId)
        } else {
            selectedProfiles.remove(profileId)
        }
    }

    fun reorderProfiles(orderedUids: List<Int>) = viewModelScope.launch(Dispatchers.IO) {
        patchProfileRepository.reorderProfiles(orderedUids)
    }
}

private fun PatchBundleSource?.determineType(bundle: PatchProfilePayload.Bundle): BundleSourceType {
    return when {
        this?.asRemoteOrNull != null -> BundleSourceType.Remote
        this != null -> BundleSourceType.Local
        bundle.sourceEndpoint != null -> BundleSourceType.Remote
        else -> BundleSourceType.Local
    }
}

data class PatchProfileLaunchData(
    val profile: PatchProfile,
    val missingBundles: Set<Int>,
    val changedBundles: Set<Int>,
    val availableBundleCount: Int,
    val containsUniversalPatches: Boolean
)
