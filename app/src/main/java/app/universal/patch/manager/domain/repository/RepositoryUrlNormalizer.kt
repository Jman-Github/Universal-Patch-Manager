package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.domain.bundles.RepositoryReleaseSource
import app.universal.patch.manager.domain.bundles.RepositoryReleaseSourceParser
import app.universal.patch.manager.network.service.gitLabBundleInputUri
import io.ktor.http.Url
import io.ktor.http.decodeURLPart
import java.net.URI

internal fun validatedGitLabImportUri(input: String, parsed: Url, httpsRequired: () -> String): URI? {
    val uri = gitLabBundleInputUri(input, parsed.host, parsed.encodedPath)
    if (parsed.protocol.name.equals("http", ignoreCase = true)) {
        // Self-hosted subgroup roots have no /-/ marker but still use the GitLab API.
        val isGitLab = uri != null || RepositoryReleaseSourceParser.parse(input) is RepositoryReleaseSource.GitLab
        require(!isGitLab, httpsRequired)
    }
    return uri
}

/** Direct manifests can be served on a nondefault port. Do not carry that port across a forge rewrite. */
internal fun normalizedJsonManifestUrl(parsed: Url, host: String, path: String, inputOrigin: String?): String {
    val origin = when {
        host != parsed.host -> "https://$host"
        inputOrigin != null -> inputOrigin
        parsed.port != parsed.protocol.defaultPort -> "https://$host:${parsed.port}"
        else -> "https://$host"
    }
    val query = parsed.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
    return origin + path + query
}

/** A Files API raw URL ends in /raw, not .json. Keep its encoded file path, ref and authority. */
internal fun gitLabProjectApiManifestUrl(uri: URI): String? {
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null || uri.rawUserInfo != null) return null
    val parts = uri.rawPath.removePrefix("/").split('/')
    if (parts.take(3) != listOf("api", "v4", "projects") || parts.getOrNull(3).isNullOrEmpty()) return null
    val jsonFile = parts.size == 8 && parts.subList(4, 6) == listOf("repository", "files") &&
        parts[7] == "raw" && runCatching {
            parts[6].decodeURLPart().endsWith(".json", ignoreCase = true)
        }.getOrDefault(false)
    return uri.toASCIIString().substringBefore('#').takeIf { jsonFile || parts.last().endsWith(".json", ignoreCase = true) }
}

internal fun gitHubRepositoryManifestUrl(pathSegments: List<String>): String? {
    if (pathSegments.size < 2) return null

    val owner = pathSegments[0]
    val repository = pathSegments[1].removeSuffix(".git").takeIf { it.isNotBlank() }
        ?: return null
    val remainingSegments = pathSegments.drop(2)
    val reference = when {
        remainingSegments.isEmpty() -> "HEAD"
        remainingSegments == listOf("releases") -> "HEAD"
        remainingSegments == listOf("tree") -> "HEAD"
        remainingSegments.size == 2 && remainingSegments[0] == "tree" -> {
            remainingSegments[1].takeIf { it.isNotBlank() } ?: "HEAD"
        }
        else -> return null
    }

    return "https://raw.githubusercontent.com/$owner/$repository/$reference/patches-bundle.json"
}

internal fun gitLabRepositoryManifestUrl(
    pathSegments: List<String>,
    origin: String = "https://gitlab.com",
    encodedQuery: String = "",
): String? {
    if (pathSegments.size < 2) return null
    val markerIndex = pathSegments.indexOf("-")
    if (markerIndex >= 0) {
        val repositorySegments = pathSegments.take(markerIndex)
        if (repositorySegments.size < 2) return null

        val remainingSegments = pathSegments.drop(markerIndex + 1)
        val reference = when {
            remainingSegments == listOf("releases") -> "HEAD"
            remainingSegments.firstOrNull() == "tree" && remainingSegments.size <= 2 -> {
                remainingSegments.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "HEAD"
            }
            else -> return null
        }
        val query = encodedQuery.takeIf { it.isNotEmpty() && remainingSegments.firstOrNull() == "tree" }
            ?.let { "?$it" }.orEmpty()
        return "$origin/${repositorySegments.joinToString("/")}/-/raw/" +
            "$reference/patches-bundle.json$query"
    }

    val repositorySegments = pathSegments.toMutableList()
    repositorySegments[repositorySegments.lastIndex] =
        repositorySegments.last().removeSuffix(".git")
    if (repositorySegments.any { it.isBlank() }) return null
    return "$origin/${repositorySegments.joinToString("/")}/-/raw/HEAD/" +
        "patches-bundle.json"
}
