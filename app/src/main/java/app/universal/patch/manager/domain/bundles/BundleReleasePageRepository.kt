package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.api.ExternalBundlesApi
import app.universal.patch.manager.network.api.UpmAPI
import app.universal.patch.manager.network.dto.ReVancedAsset
import app.universal.patch.manager.network.service.sameOrigin
import app.universal.patch.manager.network.utils.getOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Resolving a directly imported source must not disclose its repository or artifact to the catalog. */
internal suspend fun lookupCatalogReleasePage(
    endpoint: String?, artifact: String?, lookup: suspend (String?) -> String?,
): String? {
    if (endpoint == null) return null
    val uri = runCatching { java.net.URI(endpoint) }.getOrNull() ?: return null
    val registry = uri.scheme.equals("https", true) && uri.host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) &&
        uri.rawUserInfo == null && uri.port in setOf(-1, 443) && uri.rawPath.trimEnd('/') == ExternalBundlesEndpoints.V3_BUNDLE_PATH
    if (!registry && legacyDiscoveryEndpoint(endpoint) == null) return null
    // The installed URL can be a temporary signed download, not a public catalog identifier.
    val publicArtifact = artifact?.takeIf { value -> runCatching {
        val link = java.net.URI(value)
        link.scheme in setOf("https", "http") && link.host != null && link.rawUserInfo == null &&
            link.rawQuery == null && link.rawFragment == null
    }.getOrDefault(false) }
    return lookup(publicArtifact)
}

private fun JsonPatchBundle.numericGitLabProject() =
    (RepositoryReleaseSourceParser.parse(endpoint) as? RepositoryReleaseSource.GitLab)
        ?.takeIf { it.repositoryPath.toLongOrNull() != null }

internal fun RepositoryReleaseSource.GitLab.checkedReleasePage(raw: String?, version: String): String? {
    val page = releasePageFromArtifact(raw) ?: return null
    val url = page.toHttpUrlOrNull() ?: return null
    val expected = origin.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || !url.sameOrigin(expected)) return null
    val parts = url.pathSegments
    // The decoded tag may itself contain a slash. A moving permalink is not an installed tag.
    if (parts.size < 5 || parts.takeLast(3) != listOf("-", "releases", version.trim())) return null
    return page
}

// A public manifest can point to upstream notes without changing the installed GitLab project.
internal fun checkedGitHubReleasePage(raw: String?, version: String): String? {
    if (raw == null || version.isBlank()) return null
    val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", true) || !uri.host.equals("github.com", true) ||
        uri.port !in setOf(-1, 443) || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null
    ) return null
    val parts = uri.rawPath.split('/', limit = 6)
    if (parts.size != 6 || parts[3] != "releases" || parts[4] != "tag") return null
    if (!parts[1].matches(Regex("[A-Za-z0-9-]+")) || !parts[2].matches(Regex("[A-Za-z0-9_.-]+")) ||
        parts[2] in setOf(".", "..")
    ) return null
    return raw.takeIf { uri.path.substringAfter("/releases/tag/") == version }
}

/** Numeric projects have no browser path. Store only the project ID and the exact, unsigned page. */
internal fun JsonPatchBundle.gitLabReleaseRecord(asset: ReVancedAsset): String? {
    if (useSpecificVersion) return null
    val project = numericGitLabProject() ?: return null
    val page = project.checkedReleasePage(asset.pageUrl, asset.version) ?: return null
    return "${project.repositoryPath}\n$page"
}

internal fun JsonPatchBundle.installedGitLabReleasePage(installedVersion: String?): String? {
    if (installedVersion.isNullOrBlank()) return null
    val project = numericGitLabProject() ?: return null
    // Opening the picker does not replace the installed archive. Only an actual pin takes precedence.
    val asset = selectedVersion.takeIf { useSpecificVersion }
    val page = if (asset != null) {
        if (asset.version.trim() != installedVersion.trim()) return null
        asset.pageUrl
    } else {
        if (!patchesJarFile.isFile || !installedGitLabReleaseFile.isFile) return null
        val fields = runCatching { installedGitLabReleaseFile.readLines() }.getOrNull() ?: return null
        if (fields.size != 2 || fields.first() != project.repositoryPath) return null
        fields.last()
    }
    return project.checkedReleasePage(page, installedVersion)
}

/** Resolve only on tap; reuse results across the details and quick-action buttons. */
class BundleReleasePageRepository(
    private val api: ExternalBundlesApi,
    private val github: UpmAPI,
) {
    private data class Cached(val url: String?, val expiresAt: Long)
    private val cache = linkedMapOf<String, Cached>()
    private val mutex = Mutex()

    suspend fun resolve(source: PatchBundleSource, online: Boolean): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val remote = source as? RemotePatchBundle
            val version = bundleReleaseVersion(remote?.installedVersionSignature, source.version)
            // Changing a pin need not change the installed version or invalidate the cached fallback.
            (remote as? JsonPatchBundle)?.installedGitLabReleasePage(version)?.let { return@withLock it }
            val metadata = ExternalBundleMetadataStore.read(source.bundleDirectory)
            val key = "${source.uid}|${source.updatedAt}|$version|${remote?.endpoint}|$online"
            val now = System.currentTimeMillis()
            cache[key]?.takeIf { it.expiresAt > now }?.let { return@withLock it.url }
            val installedUrl = runCatching {
                source.bundleDirectory.resolve("installed_artifact_url").readText().trim()
            }.getOrNull()
            val matchingMetadata = metadata?.takeIf { version == null ||
                it.version.removePrefix("v") == version.removePrefix("v") }
            val repository = bundleRepositoryUrl(metadata?.sourceUrl, source.patchBundle?.manifestAttributes?.source,
                    remote?.endpoint, installedUrl, matchingMetadata?.downloadUrl,
                    metadata?.takeIf { !it.ownerName.isNullOrBlank() && !it.repoName.isNullOrBlank() }
                        ?.let { "https://github.com/${it.ownerName}/${it.repoName}" })
            suspend fun exact(): String? {
                releasePageFromArtifact(installedUrl)?.let { return it }
                releasePageFromArtifact(matchingMetadata?.downloadUrl)?.let { return it }
                if (online && repository != null) {
                    // Registry history knows upstream tags even for archived artifacts.
                    lookupCatalogReleasePage(remote?.endpoint, installedUrl ?: matchingMetadata?.downloadUrl) { artifact ->
                        api.getBundleReleasePage(repository, version.orEmpty(), artifact).getOrNull()
                    }?.safeReleasePage()?.let { return it }
                    if (repository.startsWith("https://github.com/") && !version.isNullOrBlank()) {
                        val tags = listOf(version, if (version.startsWith("v")) version.drop(1) else "v$version").distinct()
                        for (tag in tags) {
                            val release = github.getRepositoryReleaseByTag(repository, tag).getOrNull()
                            if (release != null) return repositoryReleasePage(repository, release.tagName)
                        }
                    }
                }
                if (online && remote != null && version.isNullOrBlank()) {
                    val asset = remote.fetchLatestReleaseInfo()
                    return releasePageFromArtifact(asset.downloadUrl)
                        ?: asset.pageUrl?.safeReleasePage()
                }
                return null
            }
            val exactUrl = try { exact() } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) { null }
            val result = exactUrl ?: releasePageFromArtifact(remote?.endpoint)
                ?: repository?.let { repo ->
                    val gitLab = (remote as? JsonPatchBundle)?.configuredReleaseSource() as? RepositoryReleaseSource.GitLab
                    repositoryReleasePage(repo, gitLabSource = gitLab)
                }
            cache[key] = Cached(result, now + if (exactUrl != null) 24 * 60 * 60 * 1000L else 5 * 60 * 1000L)
            while (cache.size > 64) cache.remove(cache.keys.first())
            result
        }
    }
}
