package app.universal.patch.manager.ui.screen

import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.ProfileBundleSignature
import app.universal.patch.manager.ui.component.bundle.relevantPatchReleases
import app.universal.patch.manager.ui.component.bundle.updateSubject
import kotlinx.coroutines.CancellationException
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.batch.batchOriginalPackageName
import app.universal.patch.manager.domain.bundles.AppliedChangelogSource
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.bundles.appChangelogSources
import app.universal.patch.manager.domain.bundles.changelogVersion
import app.universal.patch.manager.domain.bundles.isBundleUpdateAvailable
import app.universal.patch.manager.domain.repository.RecordedSourceRows
import app.universal.patch.manager.domain.repository.DisplacedRepair
import app.universal.patch.manager.domain.repository.recordedSourceRows
import app.universal.patch.manager.domain.repository.recordedSourceTitle
import app.universal.patch.manager.domain.repository.remapLocalBundles
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.patcher.morphe.MorpheRuntimeBridge
import app.universal.patch.manager.patcher.patch.installerTypeFor
import app.universal.patch.manager.patcher.patch.needsMatchingMorpheBuild
import app.universal.patch.manager.ui.viewmodel.SelectionState
import app.universal.patch.manager.ui.viewmodel.forPickerAvailability
import app.universal.patch.manager.ui.viewmodel.initialPickerMount
import app.universal.patch.manager.ui.viewmodel.primaryIsMount
import app.universal.patch.manager.ui.viewmodel.selectionRecommendedVersion
import app.universal.patch.manager.ui.viewmodel.visiblePickerBundles
import java.io.File
import app.universal.patch.manager.ui.viewmodel.manualRepatchConfiguration
import app.universal.patch.manager.domain.repository.resolveSavedSelection
import app.universal.patch.manager.domain.repository.toSignatureMap
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.ui.component.AppliedPatchBundleUi
import app.universal.patch.manager.util.PackageLabel
import app.universal.patch.manager.util.PatchSelection
import app.universal.patch.manager.util.SAVED_APP_ENTRY_DELIMITER
import app.universal.patch.manager.data.room.apps.installed.InstallType

internal class LocalBuild(val packageName: String?, private val code: (String) -> Long?) {
    fun versionCodeFor(version: String): Long? = code(version)
}

// Package names can contain the delimiter. Only strip a generated variant suffix and optional nonce.
private val savedVariantSuffix = Regex("${SAVED_APP_ENTRY_DELIMITER}[0-9a-f]{12}(?:__[0-9a-f]{8})?$")

internal val InstalledApp.outputPackage: String
    get() = if (installType == InstallType.SAVED) {
        currentPackageName.replace(savedVariantSuffix, "")
    } else currentPackageName

// Only the installed fallback can supply the original app's label for a renamed output.
internal fun InstalledApp.acceptsLabelFrom(pkg: String?, allowOriginal: Boolean = false): Boolean =
    !pkg.isNullOrBlank() && (pkg == outputPackage || (allowOriginal && pkg == originalPackageName))

// A real device label can still identify the app when the APK only supplies a display fallback.
internal fun installedAppLabel(archive: PackageLabel?, device: PackageLabel?, fallback: String) =
    PackageLabel(
        display = archive?.display ?: device?.display?.takeIf { it.isNotBlank() } ?: fallback,
        evidence = archive?.evidence ?: device?.evidence
    )

// Keep the row read before inspecting the APK so a later code change invalidates this result.
internal data class ObservedBuild(val source: InstalledApp, val versionCode: Long?) {
    fun matches(app: InstalledApp) =
        source.copy(sortOrder = app.sortOrder, selectionPayload = app.selectionPayload) == app
}

internal fun InstalledApp.withLocalBuild(
    archive: LocalBuild?,
    device: LocalBuild?,
    repatch: (String) -> LocalBuild?,
): ObservedBuild {
    if (versionCode != null && installType != InstallType.SAVED) return ObservedBuild(this, versionCode)
    val output = outputPackage
    fun LocalBuild.matches(pkg: String) = pkg.isNotBlank() && packageName == pkg
    // A saved variant or mount can coexist with stock at the same package and version name.
    val installedOutput = installType != InstallType.SAVED && installType != InstallType.MOUNT
    // A restored saved row can carry a stale code even when its version name matches.
    val code = archive?.takeIf { it.matches(output) }?.versionCodeFor(version)
        ?: versionCode
        ?: device?.takeIf { installedOutput && it.matches(output) }?.versionCodeFor(version)
        ?: repatchSourcePath?.takeIf(String::isNotBlank)?.let(repatch)
            ?.takeIf { it.matches(originalPackageName) || it.matches(output) }?.versionCodeFor(version)
    return ObservedBuild(this, code)
}

// Resolving the saved selection can change the payload while version recovery is in flight.
internal fun InstalledApp.withRecoveredVersion(recovered: ObservedBuild?): InstalledApp {
    if (recovered?.versionCode == null || !recovered.matches(this)) return this
    return copy(versionCode = recovered.versionCode)
}

internal data class PickerInstallRules(val useMount: Boolean, val availability: Boolean, val removeGmsCore: Boolean)

internal suspend fun pickerInstallRules(
    remembered: Boolean?, hasRoot: Boolean, prefs: PreferencesManager, installerManager: InstallerManager,
): PickerInstallRules {
    val primaryMount = installerManager.primaryIsMount()
    val mount = initialPickerMount(remembered, hasRoot, prefs.chooseInstallerPerInstall.get(), primaryMount)
    return PickerInstallRules(
        mount, prefs.patchAvailabilityEnabled.get(), mount && primaryMount && prefs.removeGmsCoreForPrimaryMount.get(),
    )
}

internal enum class RepatchBlock { EMPTY, UNIVERSAL, MIXED, VERSIONS }

internal suspend fun repatchBlock(
    app: InstalledApp, applied: PatchSelection, sources: List<PatchBundleSource>,
    info: Map<Int, PatchBundleInfo.Global>, allowUniversalPatches: Boolean, allowIncompatible: Boolean,
    mixedTypes: suspend (PatchSelection) -> Boolean,
    mixedVersions: suspend (PatchSelection) -> Boolean,
    rules: PickerInstallRules,
    target: SelectedApp,
    formFactor: (File) -> String? = MorpheRuntimeBridge::apkFormFactor,
): RepatchBlock? {
    if (applied.values.all { it.isEmpty() }) return RepatchBlock.EMPTY
    // Keep the full history for the picker and its Room fallback. Only validate the request it restores.
    val enabled = info.filterValues { it.enabled }
    val packageName = target.packageName
    val factor = if (enabled.values.any { it.splitsBuildsOf(packageName) }) {
        try {
            (target as? SelectedApp.Local)?.file?.takeIf(File::isFile)?.let(formFactor)?.takeIf(String::isNotBlank)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    } else null
    val scoped = enabled.mapValues { (_, bundle) ->
        bundle.forPackage(packageName, target.version, target.versionCode, factor)
    }
    val payload = app.selectionPayload?.remapLocalBundles(sources, enabled.toSignatureMap())
    val request = payload?.manualRepatchConfiguration(
        packageName, applied, scoped, sources.associateBy { it.uid }, allowUniversalPatches, allowIncompatible,
    ) { PatchProfilePayload(emptyList()) } // Room options do not affect selection.
    // The picker adds required patches to explicitly empty bundles, but not to absent ones.
    val launch = if (request == null) applied else request.selectionForLaunch
    val restored = launch.orEmpty().filterKeys { it in scoped }
    if (!allowUniversalPatches) {
        for ((uid, keys) in restored) {
            val bundle = scoped.getValue(uid)
            for (key in keys) {
                val patch = bundle.appliedPatch(key) ?: continue
                if (patch.compatiblePackages == null) return RepatchBlock.UNIVERSAL
            }
        }
    }
    val installer = installerTypeFor(rules.useMount)
    fun SelectionState.Customized.prune(bundles: List<PatchBundleInfo.Scoped>) = forPickerAvailability(
        bundles, allowIncompatible, installer, rules.availability, rules.removeGmsCore,
    )
    var visible = scoped.values.visiblePickerBundles(allowUniversalPatches)
    // Legacy input is already present when the picker prunes deleted keys. Saved payloads
    // load afterwards and can explicitly request an empty bundle's required patches.
    var state = when {
        request == null -> SelectionState.Customized(applied).prune(visible)
        launch == null -> SelectionState.Default
        else -> SelectionState.Customized(restored, fromRecord = true)
    }
    var version = target.version
    val visited = mutableSetOf<Pair<String?, SelectionState>>()
    var selection: PatchSelection
    while (true) {
        // A fresh Repatch has no build edits. Let the picker resolve the APK before checking engines.
        if (state is SelectionState.Customized && state.patchSelection.needsMatchingMorpheBuild(visible)) return null
        selection = state.patches(visible, allowIncompatible, installer, rules.availability, rules.removeGmsCore)
            .filterValues { it.isNotEmpty() }
        if (target !is SelectedApp.Search) break

        // Automatic Search follows the selected patches, which can change the defaults again.
        val next = selectionRecommendedVersion(visible, selection, packageName) ?: target.version
        if (next == version) break
        if (!visited.add(version to state)) return null // No stable target to validate yet.
        version = next
        visible = enabled.values.map { it.forPackage(packageName, version, null) }
            .visiblePickerBundles(allowUniversalPatches)
        if (state is SelectionState.Customized) state = state.prune(visible)
    }
    return when {
        mixedTypes(selection) -> RepatchBlock.MIXED
        mixedVersions(selection) -> RepatchBlock.VERSIONS
        else -> null
    }
}

internal class InstalledAppPatchDetails(
    val selection: PatchSelection,
    val bundles: List<AppliedPatchBundleUi>,
    val displaced: List<PatchProfilePayload.Bundle>,
    val displacedRepairs: List<DisplacedRepair>,
    val changelogs: List<AppliedChangelogSource>,
    historicalBundles: List<AppliedPatchBundleUi>,
) {
    val missingBundles = bundles.filterNot { bundle ->
        bundle.bundleAvailable || displacedRepairs.any { bundle.uid in it.coveredUids }
    }
    val history = bundles + historicalBundles
    val appliedPatchCount = history.sumOf { it.patchInfos.size + it.fallbackNames.size }
    val containsUniversalPatches = bundles.any { bundle -> bundle.patchInfos.any { it.compatiblePackages == null } }
}

private fun PatchBundleInfo.Scoped.appliedPatch(key: String): PatchInfo? {
    val stored = key.trim()
    storedPatchIndex[stored]?.let { return it }
    if (stored in ambiguousMorpheNames) return null
    // Keep the old case-insensitive safeguard for canonical names, never for a display label or alias.
    return forSelection().patches.singleOrNull { it.name.trim().equals(stored, ignoreCase = true) }
        ?.takeIf { it.compatiblePackages == null }
}

internal fun RecordedSourceRows.hasBundleUpdate(
    uid: Int,
    currentVersion: String?,
    info: PatchBundleInfo.Global?,
    patchedAt: Long,
): Boolean {
    fun changed(saved: PatchProfilePayload.Bundle?) = isBundleUpdateAvailable(
        currentVersion, saved?.version, info?.archiveSha256, saved?.archiveSha256,
        info?.archiveUpdatedAt ?: sourcesForAppliedRows[uid]?.updatedAt, patchedAt
    )
    val records = resolved[uid].orEmpty().filterNot { it.repatchOnly || it.appliedOnly }
    if (records.size < 2) return changed(records.singleOrNull())
    // A merged selection can only use revision evidence from contributing rows.
    return records.any { it.patches.any(String::isNotBlank) && changed(it) }
}

/** Resolve one snapshot for both the applied list and the safeguard. Source manifests can require I/O. */
internal fun installedAppPatchDetails(
    app: InstalledApp,
    applied: PatchSelection,
    sources: List<PatchBundleSource>,
    bundleInfo: Map<Int, PatchBundleInfo.Global>,
    defaultName: String,
    fallbackName: String,
    signatures: Map<Int, ProfileBundleSignature> = bundleInfo.toSignatureMap(noRuntimeInspection = sources),
): InstalledAppPatchDetails {
    val (payload, selection) = app.selectionPayload?.resolveSavedSelection(
        applied, sources, signatures
    ) ?: (null to applied)
    val rows = payload.recordedSourceRows(sources)
    val patchedAt = payload?.patchedAt ?: app.createdAt
    val packageName = batchOriginalPackageName(app)
    val bundles = selection.mapNotNull { (uid, patches) ->
        if (patches.isEmpty()) return@mapNotNull null
        val saved = rows.byId[uid]
        val source = rows.sourcesForAppliedRows[uid]
        val info = source?.let { bundleInfo[it.uid] }
        val scoped = info?.forPackage(packageName, app.version, app.versionCode)
        val matches = patches.associateWith { scoped?.appliedPatch(it) }
        // A repair moves the selection, not the release that originally supplied these keys.
        val records = rows.resolved[uid].orEmpty()
        val repatchOnly = records.filter { it.repatchOnly }.flatMapTo(mutableSetOf()) { it.patches }
        if (repatchOnly.isNotEmpty()) {
            // A second repair can bring a genuine record for the same key to this source.
            for (record in records) if (!record.repatchOnly) {
                record.patches.forEach { repatchOnly.remove(it.trim()) }
            }
        }
        val savedVersion = saved?.version?.takeIf(String::isNotBlank)
        val currentVersion = info?.version?.takeIf(String::isNotBlank) ?: source?.version?.takeIf(String::isNotBlank)
        val name = if (uid == 0) defaultName else fallbackName
        AppliedPatchBundleUi(
            uid = uid,
            title = source?.displayTitle ?: saved?.recordedSourceTitle ?: info?.name ?: "$name (#$uid)",
            version = savedVersion ?: currentVersion,
            appliedByKey = if (repatchOnly.isEmpty()) matches else matches.filterKeys { it !in repatchOnly },
            patchInfos = matches.values.filterNotNull().distinctBy(PatchInfo::name).sortedBy(PatchInfo::name),
            fallbackNames = matches.filterValues { it == null }.keys.sorted(),
            fallbackDetails = saved?.patchDisplayInfo.orEmpty(),
            bundleAvailable = info != null,
            hasUpdate = rows.hasBundleUpdate(uid, currentVersion, info, patchedAt)
        )
    }.sortedBy { it.title }
    val historicalBundles = rows.displaced.mapIndexedNotNull { index, saved ->
        val keys = saved.patches.map { it.trim() }.filter(String::isNotEmpty).distinct().sorted()
        if (keys.isEmpty()) return@mapIndexedNotNull null
        AppliedPatchBundleUi(
            uid = saved.bundleUid,
            title = saved.recordedSourceTitle ?: "$fallbackName (#${saved.bundleUid})",
            version = saved.version?.takeIf(String::isNotBlank),
            patchInfos = emptyList(),
            fallbackNames = keys,
            fallbackDetails = saved.patchDisplayInfo.orEmpty(),
            bundleAvailable = false,
            rowKey = "displaced:${saved.bundleUid}:$index",
        )
    }
    // Repair markers have no release history. Independent applied keys still get an unbounded page.
    val legacy = bundles.filter { bundle ->
        bundle.appliedByKey.isNotEmpty() && rows.resolved[bundle.uid].orEmpty().all { it.repatchOnly || it.appliedOnly }
    }.associate { it.uid to it.hasUpdate }
    val recorded = payload?.bundles.orEmpty().filterNot { it.repatchOnly || it.appliedOnly || it in rows.displaced }
    val changelogs = appChangelogSources(sources, recorded, legacy) { source, saved ->
        val info = bundleInfo[source.uid]
        isBundleUpdateAvailable(
            info?.version ?: source.version, saved.version, info?.archiveSha256, saved.archiveSha256,
            info?.archiveUpdatedAt ?: source.updatedAt, patchedAt
        )
    }
    return InstalledAppPatchDetails(selection, bundles, rows.displaced, rows.groupedRepairs(), changelogs, historicalBundles)
}

// A revision is evidence about the bundle, not necessarily about this app. Never use
// the dialog's unfiltered fallback to promote an update on the Apps tab.
internal fun InstalledAppPatchDetails.withPatchUpdates(
    app: InstalledApp,
    info: Map<Int, PatchBundleInfo.Global>,
    appLabel: String?,
    labels: Map<String, String>,
    histories: Map<Int, List<PatchBundleChangelogEntry>>,
): List<AppliedPatchBundleUi> {
    val pages = changelogs.associateBy { it.source.uid }
    return history.map { row ->
        if (!row.hasUpdate) return@map row
        val page = pages[row.uid] ?: return@map row
        val releases = histories[row.uid]?.takeIf { it.isNotEmpty() } ?: return@map row
        val subject = page.updateSubject(
            batchOriginalPackageName(app), app.currentPackageName, app.version, app.versionCode,
            appLabel, labels, info, bundles
        )
        val current = page.source.changelogVersion(
            info[row.uid]?.version?.takeIf(String::isNotBlank) ?: page.source.version
        )
        row.copy(hasAppPatchUpdate = relevantPatchReleases(releases, page.appliedVersion, current, subject).isNotEmpty())
    }
}

// The cache belongs to one snapshot of the source list and credentials. A single
// bundle can be used by many apps; read its local history at most once per pass.
internal suspend fun InstalledAppPatchDetails.updateRows(
    app: InstalledApp,
    info: Map<Int, PatchBundleInfo.Global>,
    appLabel: String?,
    labels: Map<String, String>,
    repository: PatchBundleRepository,
    cache: MutableMap<Int, List<PatchBundleChangelogEntry>> = mutableMapOf(),
): List<AppliedPatchBundleUi> {
    for (page in changelogs) {
        if (!page.hasUpdate || page.appliedVersion == null) continue
        cache.getOrPut(page.source.uid) {
            try {
                repository.getChangelogHistory(page.source)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    return withPatchUpdates(app, info, appLabel, labels, cache)
}
