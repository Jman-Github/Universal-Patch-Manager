package app.universal.patch.manager.domain.bundles

import java.net.URI
import java.net.URLEncoder

internal const val OFFICIAL_PATCH_REPOSITORY = "https://github.com/ReVanced/revanced-patches"

/** Preserve the tag instead of reducing a download URL to the releases overview. */
internal fun releasePageFromArtifact(raw: String?): String? {
    val uri = raw?.let { runCatching { URI(it.trim()) }.getOrNull() } ?: return null
    if (uri.scheme !in listOf("http", "https") || uri.host == null || uri.rawUserInfo != null) return null
    val path = uri.rawPath ?: return null
    val segments = path.split('/')
    val apiProject = if (path.startsWith("/api/v4/projects/")) {
        if (segments.getOrNull(5) != "releases") return null
        val source = RepositoryReleaseSourceParser.parse(raw) as? RepositoryReleaseSource.GitLab ?: return null
        // Decode project separators only. A tag or project component may itself contain escapes.
        if (source.webUrl == null) return null
        segments[4].replace("%2F", "/", ignoreCase = true)
    } else null
    val marker = if (apiProject != null) 5 else segments.indices.firstOrNull { index -> segments[index] == "releases" &&
        (segments.getOrNull(index + 1) in listOf("download", "tag") || segments.getOrNull(index - 1) == "-")
    } ?: return null
    val action = segments.getOrNull(marker + 1)
    val gitlab = apiProject != null || (marker > 0 && segments[marker - 1] == "-")
    val tag = when {
        gitlab && action == "permalink" && segments.getOrNull(marker + 2) == "latest" -> "permalink/latest"
        gitlab -> action
        action == "download" || action == "tag" -> segments.getOrNull(marker + 2)
        else -> null
    }
    if (tag.isNullOrBlank()) return null
    val prefix = if (apiProject != null) "/$apiProject/-/releases" else segments.take(marker + 1).joinToString("/")
    val releasePath = if (gitlab) "$prefix/$tag" else "$prefix/tag/$tag"
    return "${uri.scheme}://${uri.rawAuthority}$releasePath"
}

internal fun bundleRepositoryUrl(vararg candidates: String?): String? {
    for (raw in candidates) {
        if (raw.isNullOrBlank()) continue
        val github = Regex("^(?:git@|ssh://git@|https?://|git://)?github\\.com[:/]([^/]+)/([^/?#]+)",
            RegexOption.IGNORE_CASE).find(raw.trim())
        if (github != null) return "https://github.com/${github.groupValues[1]}/" +
            github.groupValues[2].removeSuffix(".git")
        when (val source = RepositoryReleaseSourceParser.parse(raw)) {
            is RepositoryReleaseSource.GitHub -> return source.repositoryUrl
            is RepositoryReleaseSource.GitLab -> source.webUrl?.let { return it }
            is RepositoryReleaseSource.Forgejo -> return source.repositoryUrl
            null -> {
                // Plain GitLab repository roots have no /-/ separator.
                val uri = runCatching { URI(raw) }.getOrNull()
                if (uri?.host.equals("gitlab.com", true) && uri?.path?.trim('/')?.contains('/') == true)
                    return "https://gitlab.com/" + uri.path.trim('/').removeSuffix(".git")
            }
        }
    }
    return null
}

internal fun repositoryReleasePage(repository: String, tag: String? = null, gitLabSource: RepositoryReleaseSource.GitLab? = null): String {
    val parsed = RepositoryReleaseSourceParser.parse(repository)
    val gitlab = parsed is RepositoryReleaseSource.GitLab || URI(repository).host.equals("gitlab.com", true) ||
        (gitLabSource != null && (gitLabSource.webUrl == repository ||
            (parsed as? RepositoryReleaseSource.Forgejo)?.asGitLab() == gitLabSource))
    val prefix = repository.trimEnd('/') + if (gitlab) "/-/releases" else "/releases"
    if (tag.isNullOrBlank()) return prefix
    val encoded = URLEncoder.encode(tag, "UTF-8").replace("+", "%20")
    return prefix + if (gitlab) "/$encoded" else "/tag/$encoded"
}

internal fun String?.safeReleasePage(): String? =
    this?.takeIf { value -> runCatching {
        val uri = URI(value)
        uri.scheme in listOf("http", "https") && uri.host != null && uri.rawUserInfo == null
    }.getOrDefault(false) }

internal fun bundleReleaseVersion(signature: String?, manifestVersion: String?): String? =
    signature?.takeIf { it.isNotBlank() && !it.startsWith("sha256:") && !it.startsWith("url:") &&
        !it.matches(Regex("[a-fA-F0-9]{40,64}")) } ?: manifestVersion?.takeIf(String::isNotBlank)
