package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.ProfileSourceIndex

internal data class AppliedChangelogSource(
    val source: RemotePatchBundle,
    val hasUpdate: Boolean,
    // Every selected key is present, even if the archive supplied no display label.
    val recordedLabels: Map<String, Set<String>>,
    val appliedVersion: String? = null,
)

// The same manifest can ship in a prerelease and its stable successor.
internal fun RemotePatchBundle.changelogVersion(manifestVersion: String?): String? =
    bundleReleaseVersion(installedVersionSignature?.trim(), manifestVersion)

/** Opening app details may remap local sources for repatching; it must not erase a remote's recorded origin. */
internal fun PatchProfilePayload.retainRecordedRemoteOrigins(original: PatchProfilePayload): PatchProfilePayload {
    if (this === original) return this
    return copy(bundles = original.bundles.zip(bundles) { saved, remapped ->
        when {
            saved.sourceEndpoint.isNullOrBlank() -> remapped
            saved.sourceEndpoint == remapped.sourceEndpoint -> saved.copy(bundleUid = remapped.bundleUid)
            else -> saved
        }
    })
}

// Keep the recorded spelling, but require every remapped revision to establish the same history bound.
private fun Set<String?>.commonAppliedVersion(): String? {
    val first = firstOrNull() ?: return null
    return first.takeIf { all { version -> version != null && compareBundleVersions(first, version) == 0 } }
}

/** Resolve every recorded origin, even when several saved UIDs now point at one source. */
internal fun appChangelogSources(
    sources: List<PatchBundleSource>,
    recorded: List<PatchProfilePayload.Bundle>,
    legacyUpdates: Map<Int, Boolean>,
    recordedHasUpdate: (RemotePatchBundle, PatchProfilePayload.Bundle) -> Boolean,
): List<AppliedChangelogSource> {
    val remote = sources.filterIsInstance<RemotePatchBundle>().associateBy { it.uid }
    val index = ProfileSourceIndex(remote)
    // Only a selection without a snapshot may fall back to a live UID. In particular,
    // a recorded local bundle must not pick up notes from a remote that replaced it.
    val updates = legacyUpdates.toMutableMap()
    val versions = mutableMapOf<Int, MutableSet<String?>>()
    val labelsBySource = mutableMapOf<Int, MutableMap<String, MutableSet<String>>>()
    for (saved in recorded) updates.remove(saved.bundleUid)
    for (saved in recorded) {
        if (saved.patches.isEmpty() || saved.sourceEndpoint?.let(::bundleEndpointIdentity).isNullOrBlank()) continue
        val source = index.sourceFor(saved) as? RemotePatchBundle ?: continue
        val applied = if (saved.revisionFromOtherSource) null else
            saved.releaseTag?.takeIf(String::isNotBlank) ?: saved.version
        versions.getOrPut(source.uid) { mutableSetOf() }.add(applied?.trim())
        val labels = labelsBySource.getOrPut(source.uid) { mutableMapOf() }
        for (key in saved.patches) {
            val archived = labels.getOrPut(key.trim()) { mutableSetOf() }
            saved.patchDisplayInfo?.get(key)?.label?.trim()?.takeIf(String::isNotEmpty)?.let { archived.add(it) }
        }
        updates[source.uid] = updates[source.uid] == true || recordedHasUpdate(source, saved)
    }
    return remote.values.mapNotNull { source ->
        updates[source.uid]?.let {
            AppliedChangelogSource(
                source, it, labelsBySource[source.uid].orEmpty(),
                versions[source.uid]?.commonAppliedVersion()
            )
        }
    }
}

/** Stable sorting preserves the user's source order within each group. */
internal fun List<AppliedChangelogSource>.changelogPages(pendingDownloads: Set<Int>): List<RemotePatchBundle> =
    sortedByDescending { it.hasUpdate || it.source.uid in pendingDownloads }.map { it.source }
