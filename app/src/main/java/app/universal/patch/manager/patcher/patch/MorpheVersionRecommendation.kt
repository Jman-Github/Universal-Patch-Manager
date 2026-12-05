package app.universal.patch.manager.patcher.patch

import app.universal.patch.manager.util.selectSuggestedPatchVersion

internal fun suggestedMorpheVersions(
    patches: Iterable<PatchInfo>,
    packageName: String? = null
): Map<String, String?> {
    val countsByPackage = mutableMapOf<String, MutableMap<String, VersionSupportCounts>>()
    val supportedByPatch = mutableMapOf<String, MutableMap<String, Boolean>>()

    for (patch in patches) {
        for (target in patch.compatiblePackages.orEmpty()) {
            if (packageName != null && !target.packageName.equals(packageName, ignoreCase = true)) continue
            val versions = target.versions ?: continue
            val supported = supportedByPatch.getOrPut(packageName ?: target.packageName) { mutableMapOf() }
            for (version in versions) {
                // Count each patch once per version. A stable target takes precedence over an
                // experimental target when a version is listed for several builds.
                val stable = target.experimentalVersions?.contains(version) != true
                supported[version] = stable || supported[version] == true
            }
        }
        for ((name, versions) in supportedByPatch) {
            val counts = countsByPackage.getOrPut(name) { mutableMapOf() }
            for ((version, stable) in versions) {
                val count = counts.getOrPut(version) { VersionSupportCounts() }
                count.total++
                if (stable) count.stable++
            }
        }
        supportedByPatch.clear()
    }

    return countsByPackage.mapValues { (_, versions) ->
        val stableVersions = versions.mapValues { (_, count) -> count.stable }.filterValues { it > 0 }
        selectSuggestedPatchVersion(stableVersions.ifEmpty { versions.mapValues { (_, count) -> count.total } })
    }
}

private class VersionSupportCounts(var total: Int = 0, var stable: Int = 0)
