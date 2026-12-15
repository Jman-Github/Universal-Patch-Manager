package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.network.dto.ReVancedAsset
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.Serializable

@Serializable
data class PatchBundleChangelogEntry(
    val version: String,
    val description: String,
    val publishedAtMillis: Long? = null,
    val pageUrl: String? = null,
    val hasReleaseBody: Boolean = false,
    // Only an explicitly anonymous GitLab description is portable. Never export a generation ID.
    val gitLabNotesPublic: Boolean? = null
) {
    companion object {
        fun fromAsset(
            asset: ReVancedAsset,
            hasReleaseBody: Boolean = false
        ): PatchBundleChangelogEntry {
            val publishedAt = runCatching {
                asset.createdAt.toInstant(TimeZone.UTC).toEpochMilliseconds()
            }.getOrNull()

            return PatchBundleChangelogEntry(
                version = asset.version,
                description = asset.description,
                publishedAtMillis = publishedAt,
                pageUrl = asset.pageUrl,
                hasReleaseBody = hasReleaseBody,
                gitLabNotesPublic = asset.gitLabNotesGeneration?.isEmpty()
            )
        }
    }
}
