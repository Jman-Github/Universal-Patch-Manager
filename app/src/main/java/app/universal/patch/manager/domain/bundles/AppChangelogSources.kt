package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.ProfileSourceIndex

internal data class AppliedChangelogSource(val source: RemotePatchBundle, val hasUpdate: Boolean)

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
    for (saved in recorded) updates.remove(saved.bundleUid)
    for (saved in recorded) {
        if (saved.patches.isEmpty() || saved.sourceEndpoint?.let(::bundleEndpointIdentity).isNullOrBlank()) continue
        val source = index.sourceFor(saved) as? RemotePatchBundle ?: continue
        updates[source.uid] = updates[source.uid] == true || recordedHasUpdate(source, saved)
    }
    return remote.values.mapNotNull { source ->
        updates[source.uid]?.let { AppliedChangelogSource(source, it) }
    }
}

/** Stable sorting preserves the user's source order within each group. */
internal fun List<AppliedChangelogSource>.changelogPages(pendingDownloads: Set<Int>): List<RemotePatchBundle> =
    sortedByDescending { it.hasUpdate || it.source.uid in pendingDownloads }.map { it.source }
