package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.api.canonicalSourceOrigin
import java.net.URI

internal data class RegistryBundleIconSource(val sourceUrl: String, val prerelease: Boolean?)

// Keep repeated selectors distinct from omitted ones. Only omissions may use the sidecar.
internal class RegistryBundleQuery(private val values: Map<String, List<String>>) {
    val ambiguous = listOf("source_url", "channel", "version").any { (values[it]?.size ?: 0) > 1 }
    operator fun get(key: String) = values[key]?.singleOrNull()

    // Without an explicit publisher the sidecar must identify one repository, including its forge.
    fun acceptsPublisher(source: String?, owner: String?, repo: String?) = !ambiguous &&
        (!this["source_url"].isNullOrBlank() || numericDiscoverySource(source, owner, repo) != null)
}

internal fun registryBundleQuery(endpoint: String): RegistryBundleQuery? = runCatching {
    val uri = URI(endpoint.trim())
    if (!uri.host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) ||
        !uri.path.trimEnd('/').isDiscoveryV3Path()) return null
    RegistryBundleQuery(uri.discoveryQuery())
}.getOrNull()

// Never pass names or an artifact URL as icon hints when selecting a release.
internal fun registryReleaseSource(
    endpoint: String, source: String?, owner: String?, repo: String?, prerelease: Boolean? = null
): RegistryBundleIconSource? {
    if (registryBundleQuery(endpoint)?.acceptsPublisher(source, owner, repo) == false) return null
    if (legacyDiscoveryEndpoint(endpoint)?.bundleId != null && numericDiscoverySource(source, owner, repo) == null) return null
    return registryBundleIconSource(endpoint, source, storedPrerelease = prerelease)
}

/** Only icon lookups may pass owner/repo or downloadUrl hints. They cannot establish a publisher. */
internal fun registryBundleIconSource(
    endpoint: String,
    storedSourceUrl: String? = null,
    owner: String? = null,
    repo: String? = null,
    storedPrerelease: Boolean? = null,
    downloadUrl: String? = null
): RegistryBundleIconSource? {
    legacyDiscoveryEndpoint(endpoint)?.let { legacy ->
        return discoveryRegistryMigration(legacy, storedSourceUrl, owner, repo, storedPrerelease, downloadUrl)
            ?.let { RegistryBundleIconSource(it.sourceUrl, it.prerelease) }
    }
    return runCatching {
        val parameters = registryBundleQuery(endpoint) ?: return null
        if (parameters.ambiguous || (!storedSourceUrl.isNullOrBlank() &&
                !parameters.acceptsPublisher(storedSourceUrl, owner, repo))) return null
        val source = parameters["source_url"]?.trim()?.takeIf(String::isNotBlank)
            ?: (storedSourceUrl ?: inferRepositorySourceUrl(downloadUrl))?.trim()?.takeIf(String::isNotBlank)
            ?: (if (!owner.isNullOrBlank() && !repo.isNullOrBlank()) "https://github.com/${owner.trim()}/${repo.trim()}" else null)
            ?: return null
        val sourceUri = URI(source.canonicalSourceOrigin())
        if (sourceUri.scheme !in listOf("http", "https") || sourceUri.host.isNullOrBlank() ||
            sourceUri.userInfo != null) return null
        val prerelease = when (parameters["channel"]?.trim()?.lowercase()) {
            "any", "latest" -> null
            "stable", "release" -> false
            "prerelease", "dev" -> true
            else -> storedPrerelease
        }
        RegistryBundleIconSource(source.trimEnd('/'), prerelease)
    }.getOrNull()
}
