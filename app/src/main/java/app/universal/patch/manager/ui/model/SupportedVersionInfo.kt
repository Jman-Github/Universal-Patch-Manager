package app.universal.patch.manager.ui.model

import app.universal.patch.manager.patcher.patch.PatchInfo

data class SupportedVersionInfo(
    val version: String,
    val experimental: Boolean = false,
    val versionCodes: Set<Long> = emptySet()
)

internal data class PatchVersionChoices(
    val supportsAllVersions: Boolean,
    val listed: Map<String, SupportedVersionInfo>,
)

internal fun PatchInfo.versionChoices(packageName: String): PatchVersionChoices {
    val targets = compatiblePackages.orEmpty().filter { it.packageName == packageName }
    val stable = mutableSetOf<String>()
    val unrestrictedCodes = mutableSetOf<String>()
    val codes = sortedMapOf<String, MutableSet<Long>>()
    for (target in targets) for (version in target.versions.orEmpty()) {
        if (version !in target.experimentalVersions.orEmpty()) stable += version
        val declared = target.versionCodes?.get(version).orEmpty()
        if (declared.isEmpty()) unrestrictedCodes += version
        codes.getOrPut(version) { mutableSetOf() } += declared
    }
    return PatchVersionChoices(
        supportsAllVersions = compatiblePackages == null || anyPackageFormFactors.isNotEmpty() || targets.any { it.versions == null },
        listed = codes.mapValues { (version, values) ->
            SupportedVersionInfo(version, version !in stable, if (version in unrestrictedCodes) emptySet() else values)
        },
    )
}
