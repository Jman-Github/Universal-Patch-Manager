package app.universal.patch.manager.domain.bundles

internal fun isBundleUpdateAvailable(
    currentVersion: String?,
    appliedVersion: String?,
    currentSha256: String? = null,
    appliedSha256: String? = null,
    bundleUpdatedAt: Long? = null,
    appPatchedAt: Long? = null
): Boolean {
    if (currentSha256 != null && appliedSha256 != null) return currentSha256 != appliedSha256
    if (!currentVersion.isNullOrBlank() && !appliedVersion.isNullOrBlank()) {
        val comparison = compareBundleVersions(currentVersion, appliedVersion)
            ?: compareLooseBundleVersionStrings(currentVersion, appliedVersion)
        if (comparison != 0) return comparison > 0
    }
    // Older saved entries recorded no checksum. Use the last known bundle publication
    // only when we have a loaded archive and no version change to compare.
    return currentSha256 != null && bundleUpdatedAt != null &&
        appPatchedAt != null && appPatchedAt > 0 && bundleUpdatedAt > appPatchedAt
}

private fun compareLooseBundleVersionStrings(first: String, second: String): Int {
    val aParts = first.split(Regex("[^0-9]+"))
        .filter { it.isNotBlank() }
        .map { it.toIntOrNull() ?: 0 }
    val bParts = second.split(Regex("[^0-9]+"))
        .filter { it.isNotBlank() }
        .map { it.toIntOrNull() ?: 0 }
    val max = maxOf(aParts.size, bParts.size)
    for (index in 0 until max) {
        val a = aParts.getOrElse(index) { 0 }
        val b = bParts.getOrElse(index) { 0 }
        if (a != b) return a.compareTo(b)
    }
    return first.compareTo(second, ignoreCase = true)
}
