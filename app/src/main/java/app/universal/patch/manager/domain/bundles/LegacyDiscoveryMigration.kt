package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.api.canonicalSourceOrigin
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** IDs belong to their original catalog. Resolve a source before changing catalogs. */
internal data class LegacyDiscoveryEndpoint(
    val host: String,
    val sourceUrl: String?,
    val version: String,
    val prerelease: Boolean?,
    val bundleId: Int? = null,
    val repositoryPath: String? = null,
    // A null prerelease can mean either an explicit all-channel selection or no selector.
    val hasChannel: Boolean = bundleId == null && version.equals("latest", true),
    val validSelection: Boolean = true
)

internal data class DiscoveryRegistryMigration(
    val endpoint: String,
    val sourceUrl: String,
    val prerelease: Boolean?
)

// Match the same route as URL import without changing publisher names or release tags.
internal fun String.isDiscoveryV3Path(): Boolean =
    equals(ExternalBundlesEndpoints.V3_BUNDLE_PATH, ignoreCase = true)

internal fun legacyDiscoveryEndpoint(raw: String): LegacyDiscoveryEndpoint? =
    discoveryManifestEndpoint(raw)?.takeIf { it.validSelection && it.host != ExternalBundlesEndpoints.REGISTRY_HOST }

// Named v1/v2 routes and numeric IDs share a parser across catalogs, not migration eligibility.
internal fun discoveryManifestEndpoint(raw: String): LegacyDiscoveryEndpoint? = runCatching {
    // A malformed query cannot select a release, but the catalog route still rules out asset mirrors.
    val endpoint = raw.trim()
    val parsed = runCatching { URI(endpoint) }.getOrNull()
    val url = parsed ?: URI(endpoint.substringBefore('?'))
    val host = url.host?.lowercase() ?: return null
    if (!ExternalBundlesEndpoints.isExternalBundlesHost(host)) return null
    val scheme = url.scheme?.lowercase()
    if (scheme !in listOf("http", "https") || url.userInfo != null ||
        (url.port != -1 && url.port != if (scheme == "https") 443 else 80)) return null
    val path = url.rawPath.trim('/').split('/').map { decodeQuery(it.replace("+", "%2B")) }
    val query = url.discoveryQuery()
    // Migration rewrites the entire query. Reads only need unambiguous route selectors.
    val uniqueQuery = parsed != null && query.values.all { it.size == 1 }
    fun repeated(key: String) = (query[key]?.size ?: 0) > 1
    fun param(key: String) = query[key]?.singleOrNull()?.trim()
    fun manifestOnly(source: String? = null, version: String = "latest") =
        LegacyDiscoveryEndpoint(host, source, version, null, hasChannel = false, validSelection = false)

    val id = when {
        path == listOf("bundles", "id") -> param("id") ?: return manifestOnly()
        path.size == 4 && path.take(3) == listOf("api", "v1", "bundle") &&
            path[3].matches(Regex("[+-]?[0-9]+")) -> path[3]
        else -> null
    }
    if (id != null) {
        val number = id.toIntOrNull()
        if (!uniqueQuery || number == null || number <= 0) return manifestOnly()
        return LegacyDiscoveryEndpoint(host, null, "latest", null, number)
    }
    fun channel(value: String?): Boolean? = when (value?.lowercase()) {
        "any", "latest" -> null
        "stable", "release" -> false
        "prerelease", "dev" -> true
        else -> throw IllegalArgumentException("Unknown channel")
    }
    if (path.size == 3 && path.joinToString("/", prefix = "/").isDiscoveryV3Path()) {
        // A unique tag binds the asset even when no publisher can own the notes.
        val source = repositorySourceUrl(param("source_url"))
        val tag = if (parsed == null) endpoint.versionFromMalformedQuery() else param("version")
        val version = tag?.takeIf(String::isNotBlank) ?: "latest"
        if (source == null || parsed == null || host == ExternalBundlesEndpoints.REGISTRY_HOST ||
            repeated("version") || repeated("channel")) {
            return manifestOnly(source, version)
        }
        val selector = param("channel")
        val prerelease = if (selector.isNullOrBlank() && !version.equals("latest", true)) null
            else runCatching { channel(selector) }.getOrElse { return manifestOnly(source, version) }
        return LegacyDiscoveryEndpoint(host, source, version, prerelease,
            hasChannel = !selector.isNullOrBlank(), validSelection = uniqueQuery && !tag.isNullOrBlank())
    }
    // An encoded slash can be part of a tag, but never part of the owner or repository.
    if (path.size !in 5..6 || !path[0].equals("api", true) || path[1].lowercase() !in listOf("v1", "v2") ||
        !path[2].equals("bundle", true) || path.subList(3, 5).any { it.isBlank() || '/' in it }) return null
    val version = path.getOrElse(5) { "latest" }
    if (version.isBlank()) return null
    val source = repositorySourceUrl("https://github.com/${path[3]}/${path[4]}") ?: return null
    // URL import accepts short and mixed-case routes. Honor their explicit channels
    // without allowing migration or inferring a channel from a missing selector.
    val canonicalRoute = path.size == 6 && path[0] == "api" &&
        path[1] in listOf("v1", "v2") && path[2] == "bundle"
    // A bad selector prevents migration, but the named path still owns release notes.
    fun publisherOnly() = LegacyDiscoveryEndpoint(host, source, version, null,
        repositoryPath = "${path[3]}/${path[4]}", hasChannel = false, validSelection = false)
    if (parsed == null) return publisherOnly()
    val prerelease = if (path[1].equals("v2", true)) {
        if (!version.equals("latest", true)) return publisherOnly()
        runCatching { channel(param("channel")) }.getOrElse { return publisherOnly() }
    } else if (version.equals("latest", true)) {
        // The v1 API defaults to stable, independently of the last cached release.
        when (param("prerelease")?.lowercase()) {
            null -> if (canonicalRoute && "prerelease" !in query) false else return publisherOnly()
            "false" -> false
            "true" -> true
            else -> return publisherOnly()
        }
    } else null
    LegacyDiscoveryEndpoint(host, source, version, prerelease,
        repositoryPath = "${path[3]}/${path[4]}", validSelection = canonicalRoute && uniqueQuery)
}.getOrNull()

internal fun discoveryRegistryMigration(
    legacy: LegacyDiscoveryEndpoint,
    sourceUrl: String? = null,
    owner: String? = null,
    repo: String? = null,
    isPrerelease: Boolean? = null,
    downloadUrl: String? = null
): DiscoveryRegistryMigration? {
    if (!legacy.validSelection) return null
    // A mirror can repeat the named repository path without being its publisher.
    val inferredSource = if (legacy.bundleId != null) inferRepositorySourceUrl(downloadUrl) else null
    val savedSource = repositorySourceUrl(sourceUrl ?: inferredSource)
    // v1/v2 encode owner/repo but not the git host. Keep a matching saved host;
    // v3 already carries an explicit source URL and must not be overridden.
    val matchingSavedSource = savedSource?.takeIf {
        val path = legacy.repositoryPath ?: return@takeIf false
        val savedPath = URI(it).rawPath.removePrefix("/")
        // Compare literal paths except for one clone suffix on either repository.
        val canonical = path.removeSuffix(".git")
        val name = canonical.substringAfterLast('/')
        name.isNotBlank() && name != "." && name != ".." && !name.endsWith(".git") &&
            savedPath.removeSuffix(".git") == canonical
    }
    val source = matchingSavedSource ?: legacy.sourceUrl ?: savedSource
        ?: (if (!owner.isNullOrBlank() && !repo.isNullOrBlank()) {
            repositorySourceUrl("https://github.com/${owner.trim()}/${repo.trim()}")
        } else null)
        ?: return null
    // ID imports follow the channel saved by discovery; null means Latest.
    val prerelease = if (legacy.bundleId != null) isPrerelease else legacy.prerelease
    val channel = when (prerelease) { null -> "any"; false -> "stable"; true -> "prerelease" }
    val version = if (legacy.version.equals("latest", true)) "latest" else legacy.version
    val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}${ExternalBundlesEndpoints.V3_BUNDLE_PATH}" +
        "?source_url=${encodeQuery(source)}&version=${encodeQuery(version)}&channel=$channel"
    return DiscoveryRegistryMigration(endpoint, source, prerelease)
}

// A numeric endpoint has no publisher path of its own. Check every available
// name before allowing its saved URL to select a registry source offline.
internal fun numericDiscoverySource(raw: String?, owner: String?, repo: String?): String? {
    val source = repositorySourceUrl(raw) ?: return null
    val uri = URI(source)
    val github = uri.host.equals("github.com", true)
    val path = uri.rawPath.removePrefix("/")
    val namespace = path.substringBeforeLast('/')
    val name = path.substringAfterLast('/').removeSuffix(".git")
    if ((github && '/' in namespace) || name.isBlank() || name.endsWith(".git")) return null
    if (!owner.isNullOrBlank() && !namespace.equals(owner.trim(), ignoreCase = github)) return null
    if (!repo.isNullOrBlank() && !name.equals(repo.trim().removeSuffix(".git"), ignoreCase = github)) return null
    return source
}

internal fun inferRepositorySourceUrl(raw: String?): String? = runCatching {
    val uri = URI(raw?.trim()?.canonicalSourceOrigin() ?: return null)
    if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null) return null
    val host = uri.host.lowercase()
    if (ExternalBundlesEndpoints.isExternalBundlesHost(host)) return null
    val segments = uri.path.trim('/').split('/').filter(String::isNotBlank)
    when {
        host == "github.com" || host == "raw.githubusercontent.com" -> {
            if (segments.size >= 2) "https://github.com/${segments[0]}/${segments[1].removeSuffix(".git")}" else null
        }
        host == "gitlab.com" -> {
            val dashIndex = segments.indexOf("-")
            val releaseIndex = segments.indexOf("releases")
            val cutoff = when {
                dashIndex >= 2 -> dashIndex
                releaseIndex >= 2 -> releaseIndex
                segments.size >= 2 -> 2
                else -> -1
            }
            if (cutoff >= 2) "https://gitlab.com/${segments.take(cutoff).joinToString("/").removeSuffix(".git")}" else null
        }
        // Arbitrary mirrors can repeat the publisher's path without hosting the repository.
        else -> null
    }
}.getOrNull()

// Migration may normalize a clone URL, but must not change the forge, port or non-GitHub path case.
internal fun sameDiscoveryRepository(saved: String?, target: String): Boolean {
    fun repository(url: String) = url.canonicalSourceOrigin().substringAfter("://").removeSuffix(".git")
    val source = repositorySourceUrl(saved) ?: return false
    val expected = repository(repositorySourceUrl(target) ?: return false)
    return repository(source).equals(expected, ignoreCase = expected.startsWith("github.com/"))
}

internal fun repositorySourceUrl(raw: String?): String? = runCatching {
    val value = raw?.trim()?.trimEnd('/') ?: return null
    val uri = URI(value.canonicalSourceOrigin())
    if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank() ||
        uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
        ExternalBundlesEndpoints.isExternalBundlesHost(uri.host) ||
        uri.path.trim('/').split('/').filter(String::isNotBlank).size < 2) return null
    value
}.getOrNull()

// A bad escape in another field can invalidate the whole URI. Count version keys before
// decoding the value so that even a malformed second version prevents a pin.
private fun String.versionFromMalformedQuery(): String? {
    val field = substringBefore('#').substringAfter('?', "").split('&').singleOrNull {
        runCatching { decodeQuery(it.substringBefore('=')) }.getOrNull() == "version"
    } ?: return null
    return runCatching { decodeQuery(field.substringAfter('=', "")).trim() }.getOrNull()
}

internal fun URI.discoveryQuery() = rawQuery.orEmpty().split('&').filter(String::isNotBlank)
    .map { it.split('=', limit = 2) }
    .groupBy({ decodeQuery(it[0]) }, { decodeQuery(it.getOrElse(1) { "" }) })

private fun decodeQuery(value: String): String = URLDecoder.decode(value, Charsets.UTF_8.name())
private fun encodeQuery(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
