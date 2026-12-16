package app.universal.patch.manager.ui.screen

import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.batch.batchOriginalPackageName
import app.universal.patch.manager.domain.bundles.AppliedChangelogSource
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.bundles.appChangelogSources
import app.universal.patch.manager.domain.bundles.isBundleUpdateAvailable
import app.universal.patch.manager.domain.repository.recordedSourceRows
import app.universal.patch.manager.domain.repository.recordedSourceTitle
import app.universal.patch.manager.domain.repository.resolveSavedSelection
import app.universal.patch.manager.domain.repository.toSignatureMap
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.ui.component.AppliedPatchBundleUi
import app.universal.patch.manager.util.PatchSelection

internal class InstalledAppPatchDetails(
    val selection: PatchSelection,
    val bundles: List<AppliedPatchBundleUi>,
    val displaced: List<PatchProfilePayload.Bundle>,
    val changelogs: List<AppliedChangelogSource>,
    historicalBundles: List<AppliedPatchBundleUi>,
) {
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

/** Resolve one snapshot for both the applied list and the safeguard. Source manifests can require I/O. */
internal fun installedAppPatchDetails(
    app: InstalledApp,
    applied: PatchSelection,
    sources: List<PatchBundleSource>,
    bundleInfo: Map<Int, PatchBundleInfo.Global>,
    defaultName: String,
    fallbackName: String,
): InstalledAppPatchDetails {
    val (payload, selection) = app.selectionPayload?.resolveSavedSelection(
        applied, sources, bundleInfo.toSignatureMap(noRuntimeInspection = sources)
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
        val savedVersion = saved?.version?.takeIf(String::isNotBlank)
        val currentVersion = info?.version?.takeIf(String::isNotBlank) ?: source?.version?.takeIf(String::isNotBlank)
        val name = if (uid == 0) defaultName else fallbackName
        AppliedPatchBundleUi(
            uid = uid,
            title = source?.displayTitle ?: saved?.recordedSourceTitle ?: info?.name ?: "$name (#$uid)",
            version = savedVersion ?: currentVersion,
            patchInfos = matches.values.filterNotNull().distinctBy(PatchInfo::name).sortedBy(PatchInfo::name),
            fallbackNames = matches.filterValues { it == null }.keys.sorted(),
            fallbackDetails = saved?.patchDisplayInfo.orEmpty(),
            bundleAvailable = info != null,
            hasUpdate = isBundleUpdateAvailable(
                currentVersion, savedVersion, info?.archiveSha256, saved?.archiveSha256,
                info?.archiveUpdatedAt ?: source?.updatedAt, patchedAt
            )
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
    val legacy = bundles.filterNot { it.uid in rows.byId }.associate { it.uid to it.hasUpdate }
    val recorded = payload?.bundles.orEmpty().filterNot { it in rows.displaced }
    val changelogs = appChangelogSources(sources, recorded, legacy) { source, saved ->
        val info = bundleInfo[source.uid]
        isBundleUpdateAvailable(
            info?.version ?: source.version, saved.version, info?.archiveSha256, saved.archiveSha256,
            info?.archiveUpdatedAt ?: source.updatedAt, patchedAt
        )
    }
    return InstalledAppPatchDetails(selection, bundles, rows.displaced, changelogs, historicalBundles)
}
