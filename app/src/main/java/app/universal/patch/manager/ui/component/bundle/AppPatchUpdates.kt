package app.universal.patch.manager.ui.component.bundle

import app.universal.patch.manager.domain.bundles.AppliedChangelogSource
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.bundles.compareBundleVersions
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.ui.component.AppliedPatchBundleUi

internal fun AppliedChangelogSource.updateSubject(
    packageName: String,
    currentPackageName: String,
    version: String,
    versionCode: Long?,
    appLabel: String?,
    labels: Map<String, String>,
    bundleInfo: Map<Int, PatchBundleInfo.Global>,
    appliedBundles: List<AppliedPatchBundleUi>,
): AppChangelogSubject {
    val names = setOfNotNull(appLabel, labels[packageName]).filterTo(linkedSetOf()) { it.isNotBlank() }
    val others = buildSet {
        for (patch in bundleInfo[source.uid]?.patches.orEmpty()) {
            for (target in patch.compatiblePackages.orEmpty()) {
                val pkg = target.packageName
                if (pkg == packageName) continue
                labels[pkg]?.let { add(it) }
                add(pkg)
            }
        }
    }
    val patches = changelogPatchNames(packageName, bundleInfo, appliedBundles, version, versionCode)
    return AppChangelogSubject(packageName, names, patches, others, currentPackageName)
}

internal fun relevantPatchReleases(
    history: List<PatchBundleChangelogEntry>,
    appliedVersion: String?,
    currentVersion: String?,
    subject: AppChangelogSubject,
): List<PatchBundleChangelogEntry> {
    if (appliedVersion == null || currentVersion == null) return emptyList()
    if ((compareBundleVersions(currentVersion, appliedVersion) ?: 0) <= 0) return emptyList()

    // A skipped release can contain the only app change. Full notes are never evidence of a match.
    return history.mapNotNull { entry ->
        val sinceApplied = compareBundleVersions(entry.version, appliedVersion) ?: return@mapNotNull null
        if (sinceApplied <= 0) return@mapNotNull null
        val throughCurrent = compareBundleVersions(entry.version, currentVersion) ?: return@mapNotNull null
        if (throughCurrent > 0) return@mapNotNull null
        val matching = entry.description.sanitizePatchChangelogMarkdown().appChangelogMarkdown(subject)
        if (matching.isBlank()) null else entry.copy(description = matching)
    }.sortedWith { a, b -> checkNotNull(compareBundleVersions(b.version, a.version)) }
}
