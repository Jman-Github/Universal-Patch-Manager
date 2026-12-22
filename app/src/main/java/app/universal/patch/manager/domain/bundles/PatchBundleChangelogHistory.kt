package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.network.dto.GitHubRelease
import kotlinx.datetime.Instant
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal fun PatchBundleChangelogEntry.isSameRelease(other: PatchBundleChangelogEntry): Boolean {
    val left = version.normalizedChangelogVersion()
    val right = other.version.normalizedChangelogVersion()
    // A repository or "latest" URL can be shared by different releases.
    if (left != null && right != null) return left == right
    val url = pageUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
    val otherUrl = other.pageUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
    if (url != null && url == otherUrl) return true
    return publishedAtMillis != null && publishedAtMillis > 0 &&
        publishedAtMillis == other.publishedAtMillis &&
        description.trim() == other.description.trim()
}

// A shared release key is not enough. The public row must match every field except visibility.
internal fun PatchBundleChangelogEntry.matchesPublicEntry(other: PatchBundleChangelogEntry): Boolean =
    other.gitLabNotesPublic == true && copy(gitLabNotesPublic = true) == other

internal fun mergePatchBundleChangelogs(
    current: List<PatchBundleChangelogEntry>,
    incoming: List<PatchBundleChangelogEntry>,
    limit: Int
): List<PatchBundleChangelogEntry> {
    val merged = mutableListOf<PatchBundleChangelogEntry>()
    (current + incoming).forEach { candidate ->
        val index = merged.indexOfFirst { it.isSameRelease(candidate) }
        if (index < 0) {
            merged += candidate
        } else {
            val previous = merged[index]
            val useIncomingDescription = candidate.description.isNotBlank() &&
                (candidate.hasReleaseBody || !previous.hasReleaseBody || previous.description.isBlank())
            val notes = if (useIncomingDescription) candidate else previous
            val other = if (useIncomingDescription) previous else candidate
            merged[index] = when {
                previous.gitLabNotesPublic == candidate.gitLabNotesPublic -> {
                    // Migration checks the exact tag and page together. Neither can come from a different row.
                    val published = candidate.publishedAtMillis ?: previous.publishedAtMillis
                    if (notes.hasReleaseBody) notes.copy(publishedAtMillis = published)
                    else notes.copy(
                        version = candidate.version.ifBlank { previous.version },
                        publishedAtMillis = published,
                        pageUrl = candidate.pageUrl?.takeIf { it.isNotBlank() } ?: previous.pageUrl
                    )
                }
                notes.matchesPublicEntry(other) -> other
                else -> notes
            }
        }
    }
    return merged.sortedByDescending { it.publishedAtMillis ?: Long.MIN_VALUE }
        .take(limit.coerceAtLeast(1))
}

private fun String.normalizedChangelogVersion(): String? =
    trim().takeIf { it.isNotEmpty() }?.let {
        if (it.length > 1 && it[0].equals('v', ignoreCase = true) && it[1].isDigit()) {
            it.substring(1)
        } else it
    }

internal fun GitHubRelease.toChangelogEntry(repoUrl: String): PatchBundleChangelogEntry {
    val notes = body?.takeIf { it.isNotBlank() }.orEmpty()
    return PatchBundleChangelogEntry(
        version = tagName,
        // A release title is not changelog content and must not replace saved notes.
        description = notes,
        publishedAtMillis = (publishedAt ?: createdAt)?.let {
            runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull()
        },
        pageUrl = gitHubReleasePage(repoUrl, tagName),
        hasReleaseBody = notes.isNotEmpty()
    )
}

internal fun gitHubReleasePage(repoUrl: String, tag: String): String {
    val encoded = URLEncoder.encode(tag, StandardCharsets.UTF_8.name()).replace("+", "%20")
    return "${repoUrl.removeSuffix("/")}/releases/tag/$encoded"
}
