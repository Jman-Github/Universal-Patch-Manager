package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.domain.manager.GitLabCredentialReadException
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.network.api.ExternalBundlesApi
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.api.UpmAPI
import app.universal.patch.manager.network.api.scanRepositoryReleasePages
import app.universal.patch.manager.network.dto.ExternalBundleSnapshot
import app.universal.patch.manager.network.dto.GitHubAsset
import app.universal.patch.manager.network.dto.GitHubRelease
import app.universal.patch.manager.network.dto.GitLabRelease
import app.universal.patch.manager.network.dto.GitLabReleaseLink
import app.universal.patch.manager.network.dto.ReVancedAsset
import app.universal.patch.manager.network.dto.parseReleaseTimestamp
import app.universal.patch.manager.network.service.BundleHttp
import app.universal.patch.manager.network.service.HttpService
import app.universal.patch.manager.network.service.bundleEndpointForExport
import app.universal.patch.manager.network.service.durableManifestParameter
import app.universal.patch.manager.network.service.gitLabApiUrl
import app.universal.patch.manager.network.service.sameOrigin
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.network.utils.getOrNull
import app.universal.patch.manager.network.utils.getOrThrow
import app.universal.patch.manager.util.sha256OrNull
import app.universal.patch.manager.patcher.patch.PatchBundle
import app.universal.patch.manager.patcher.patch.ReseamBundleFormat
import app.universal.patch.manager.patcher.reseam.ReseamRuntimeBridge
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.toInstant
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.jar.JarFile
import java.util.zip.ZipInputStream
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Protocol

private fun gitLabAssetKey(kind: String, value: String): String = kind + ":" +
    java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

private fun List<String>.isGitLabRawFile() = size == 8 && take(3) == listOf("api", "v4", "projects") &&
    subList(4, 6) == listOf("repository", "files") && last() == "raw"

internal fun List<String>.gitLabWebRawProject(): List<String>? {
    val dash = indexOf("-")
    if (dash < 2 || size < dash + 4 || this[dash + 1] != "raw" || any { it.isBlank() }) return null
    return take(dash)
}

// A project API index can use GitLab credentials without supporting release discovery.
// Use the routed project ID for pins, including web paths encoded differently from the asset.
internal fun bundleManifestSource(
    endpoint: String,
    repository: RepositoryReleaseSource? = null
): RepositoryReleaseSource? {
    val authority = runCatching { java.net.URI(endpoint).rawAuthority }.getOrNull()
    if (authority != null) {
        val origin = "https://$authority"
        val api = gitLabApiUrl(endpoint, origin)?.toHttpUrlOrNull()
        if (api != null) return RepositoryReleaseSource.GitLab(api.pathSegments[3], origin)
    }
    return repository ?: RepositoryReleaseSourceParser.parse(endpoint)
}

// Older two-part roots can lack a GitLab asset key. Use the same evidence for saved notes and backups.
internal fun RepositoryReleaseSource?.gitLabProjectForPin(
    pin: ReVancedAsset?,
    history: List<PatchBundleChangelogEntry> = emptyList()
): RepositoryReleaseSource.GitLab? = when (this) {
    is RepositoryReleaseSource.GitLab -> this
    is RepositoryReleaseSource.Forgejo -> {
        val gitLab = asGitLab()
        fun isRelease(page: String?): Boolean {
            if (page == null || gitLab == null) return false
            val uri = runCatching { java.net.URI(page) }.getOrNull() ?: return false
            if (uri.host == null || uri.rawUserInfo != null) return false
            val url = page.toHttpUrlOrNull() ?: return false
            val expected = origin.toHttpUrlOrNull() ?: return false
            if (!url.isHttps || !url.sameOrigin(expected)) return false
            val prefix = gitLab.repositoryPath.split('/') + listOf("-", "releases")
            return url.pathSegments.take(prefix.size) == prefix && url.pathSegments.size > prefix.size
        }
        gitLab.takeIf { pin?.gitLabAssetKey != null || isRelease(pin?.pageUrl) || history.any { isRelease(it.pageUrl) } }
    }
    else -> null
}

internal fun RepositoryReleaseSource.GitLab.isDurableFileUrl(raw: String): Boolean {
    val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return false
    if (uri.host == null || uri.rawUserInfo != null || uri.rawFragment != null) return false
    val url = raw.toHttpUrlOrNull() ?: return false
    val expected = origin.toHttpUrlOrNull() ?: return false
    if (!url.isHttps || !url.sameOrigin(expected)) return false
    url.pathSegments.gitLabWebRawProject()?.let { project ->
        return project == repositoryPath.split('/') && url.queryParameterNames.all(url::durableManifestParameter)
    }
    if (!url.pathSegments.isGitLabRawFile() || url.pathSegments[3] != repositoryPath) return false
    return url.queryParameterNames.all(url::durableManifestParameter)
}

private val temporaryDownloadParameters = setOf(
    "signature", "sig", "expires", "token", "access_token", "private_token", "job_token",
    "policy", "key-pair-id", "awsaccesskeyid", "googleaccessid",
    "x-amz-algorithm", "x-amz-credential", "x-amz-date", "x-amz-expires", "x-amz-security-token",
    "x-amz-signature", "x-amz-signedheaders", "x-goog-algorithm", "x-goog-credential", "x-goog-date",
    "x-goog-expires", "x-goog-signature", "x-goog-signedheaders"
)

// Older pins and Reseam indexes have no release link name. Never guess from the tag alone.
internal fun gitLabUrlKey(url: String): String {
    val parsed = url.toHttpUrlOrNull() ?: return gitLabAssetKey("url", url.substringBefore('?').substringBefore('#'))
    val unsigned = parsed.newBuilder().username("").password("").query(null).fragment(null)
    // Keep the historical order of GitLab file selectors so existing keys still match.
    val fileSelectors = when {
        parsed.pathSegments.isGitLabRawFile() -> listOf("ref", "lfs")
        parsed.pathSegments.gitLabWebRawProject() != null -> listOf("ref_type")
        else -> emptyList()
    }
    // Storage links can select different files at one path. Hash unknown selectors too,
    // keeping duplicate values in order without putting any of them in the backup.
    val otherSelectors = parsed.queryParameterNames.filterNot { name ->
        name in fileSelectors || name.lowercase() in temporaryDownloadParameters ||
            (name == "download" && parsed.durableManifestParameter(name))
    }.sorted()
    for (name in fileSelectors + otherSelectors) {
        parsed.queryParameterValues(name).forEach { unsigned.addQueryParameter(name, it) }
    }
    return gitLabAssetKey("url", unsigned.build().toString())
}

data class PatchBundleDownloadResult(
    val versionSignature: String,
    val assetCreatedAtMillis: Long?,
    val changelogAsset: ReVancedAsset? = null
)

data class PatchBundleChangelogResult(
    val asset: ReVancedAsset,
    val hasReleaseBody: Boolean = false
)

typealias PatchBundleDownloadProgress = (bytesRead: Long, bytesTotal: Long?) -> Unit

/** A completed lookup found no compatible release. Transport and decoding failures are not withdrawals. */
internal class NoAvailableBundleException(message: String) : NoSuchElementException(message)

sealed class RemotePatchBundle(
    name: String,
    uid: Int,
    displayName: String?,
    createdAt: Long?,
    updatedAt: Long?,
    private val installedVersionSignatureInternal: String?,
    error: Throwable?,
    directory: File,
    val endpoint: String,
    val autoUpdate: Boolean,
    val searchUpdate: Boolean,
    val lastNotifiedVersion: String?,
    enabled: Boolean,
) : PatchBundleSource(name, uid, displayName, createdAt, updatedAt, error, directory, enabled), KoinComponent {
    protected val http: HttpService by inject()
    internal val bundleHttp: BundleHttp by inject()
    open val supportsHistoricalChangelog: Boolean = false

    protected abstract suspend fun getLatestInfo(generation: String?, refresh: Boolean): ReVancedAsset

    protected fun exactRegistryVersion(): String? {
        val url = endpoint.toHttpUrlOrNull() ?: return null
        if (url.host != ExternalBundlesEndpoints.REGISTRY_HOST ||
            !ExternalBundlesEndpoints.isBundleApiPath(url.encodedPath.trimEnd('/'))) return null
        return url.queryParameter("version")?.takeUnless { it.isBlank() || it.equals("latest", true) }
    }

    protected fun ReVancedAsset.checkRegistryVersion(requested: String?): ReVancedAsset {
        require(requested == null || version == requested) { "Registry returned a different bundle version" }
        return this
    }

    abstract fun copy(
        error: Throwable? = this.error,
        name: String = this.name,
        displayName: String? = this.displayName,
        createdAt: Long? = this.createdAt,
        updatedAt: Long? = this.updatedAt,
        autoUpdate: Boolean = this.autoUpdate,
        searchUpdate: Boolean = this.searchUpdate,
        lastNotifiedVersion: String? = this.lastNotifiedVersion,
        enabled: Boolean = this.enabled
    ): RemotePatchBundle

    override fun copy(
        error: Throwable?,
        name: String,
        displayName: String?,
        createdAt: Long?,
        updatedAt: Long?,
        enabled: Boolean
    ): RemotePatchBundle = copy(
        error,
        name,
        displayName,
        createdAt,
        updatedAt,
        this.autoUpdate,
        this.searchUpdate,
        this.lastNotifiedVersion,
        enabled
    )

    protected fun normalizeSha256FileHash(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val digest = when {
            trimmed.startsWith("sha256:", ignoreCase = true) -> trimmed.substringAfter(':')
            ':' !in trimmed -> trimmed
            else -> return null
        }
        if (!digest.matches(Regex("^[0-9a-fA-F]{64}$"))) return null
        return digest.lowercase(Locale.US)
    }

    // PR #35: https://github.com/Jman-Github/Universal-Patch-Manager/pull/35
    protected open suspend fun download(
        info: ReVancedAsset,
        onProgress: PatchBundleDownloadProgress?,
        beforeDownload: suspend () -> Unit,
        generation: String?,
    ): PatchBundleDownloadResult =
        withContext(Dispatchers.IO) {
            val tempFile = stagingFile()
            try {
                tempFile.parentFile?.mkdirs()
                runCatching { tempFile.setWritable(true, true) }
                runCatching { tempFile.delete() }
                // A saved GitLab pin can outlive its credential and bypass the manifest request.
                val guardedPin = isVersionPinned && (info.gitLabAssetKey != null ||
                    bundleManifestSource(endpoint) is RepositoryReleaseSource.GitLab ||
                    info.pageUrl?.contains("/-/releases/") == true)
                bundleHttp.download(info.downloadUrl, tempFile, onProgress, privateSource = generation != null || guardedPin) {
                    beforeDownload()
                    checkReleaseCredential(generation)
                }
                // Registry REST manifests also carry a digest when GraphQL hydration failed.
                val catalogAsset = this@RemotePatchBundle is ExternalGraphqlPatchBundle ||
                    endpoint.toHttpUrlOrNull()?.let {
                        ExternalBundlesEndpoints.isExternalBundlesHost(it.host) &&
                            ExternalBundlesEndpoints.isBundleApiPath(it.encodedPath)
                    } == true
                if (catalogAsset) normalizeSha256FileHash(info.fileHash)?.let { expected ->
                    if (tempFile.sha256OrNull() != expected) {
                        throw IOException("Downloaded patch bundle does not match its catalog SHA-256")
                    }
                }
                validateDownloadedPatchBundle(tempFile, info.downloadUrl)
                checkReleaseCredential(generation)
                publishBundle(tempFile, (this@RemotePatchBundle as? JsonPatchBundle)?.gitLabReleaseRecord(info))
            } catch (t: Throwable) {
                runCatching { tempFile.setWritable(true, true) }
                runCatching { tempFile.delete() }
                throw t
            }

            PatchBundleDownloadResult(
                versionSignature = info.version,
                assetCreatedAtMillis = runCatching {
                    info.createdAt.toInstant(TimeZone.UTC).toEpochMilliseconds()
                }.getOrNull(),
                changelogAsset = info
            )
        }

    /**
     * Downloads the latest version regardless if there is a new update available.
     */
    open suspend fun downloadLatest(
        onProgress: PatchBundleDownloadProgress? = null,
        beforeDownload: suspend () -> Unit = {},
    ): PatchBundleDownloadResult {
        val generation = releaseCredentialGeneration()
        val info = fetchLatestReleaseInfo()
        return download(info, onProgress, beforeDownload, generation)
    }

    open suspend fun update(
        onProgress: PatchBundleDownloadProgress? = null,
        beforeDownload: suspend () -> Unit = {},
    ): PatchBundleDownloadResult? = withContext(Dispatchers.IO) {
        val generation = releaseCredentialGeneration()
        val info = fetchLatestReleaseInfo()
        if (!isUpdateAvailable(info)) return@withContext null
        download(info, onProgress, beforeDownload, generation)
    }

    val isVersionPinned: Boolean get() = this is JsonPatchBundle && useSpecificVersion
    val updatesAutomatically: Boolean get() = autoUpdate && !isVersionPinned

    // Notification discovery must not change the artifact selected for download.
    open suspend fun fetchAvailableUpdateInfo(refresh: Boolean = false): ReVancedAsset =
        fetchLatestReleaseInfo(refresh)

    fun isUpdateAvailable(info: ReVancedAsset, forNotification: Boolean = false): Boolean =
        !isDiscoveryDowngrade(info) && isRemoteBundleVersionUpdate(
            latestVersion = info.version,
            installedVersion = installedVersionSignatureInternal.takeIf { hasInstalled() },
            manifestVersion = if (forNotification && isVersionPinned &&
                !installedVersionSignatureInternal.isNullOrBlank()
            ) null else version.takeIf { hasInstalled() },
            preventDowngrade = (this is JsonPatchBundle && useLatest && !useSpecificVersion) ||
                (forNotification && isVersionPinned),
            pinnedVersion = isVersionPinned && !forNotification,
        )

    // A changed URL or digest is not permission to roll back a moving Latest selection.
    protected fun isDiscoveryDowngrade(info: ReVancedAsset): Boolean {
        if (!hasInstalled() || isVersionPinned) return false
        val url = endpoint.toHttpUrlOrNull() ?: return false
        if (!ExternalBundlesEndpoints.isExternalBundlesHost(url.host) ||
            !url.queryParameter("version").equals("latest", true)) return false
        val icon = registryBundleIconSource(endpoint) ?: return false
        val channel = icon.prerelease
        val current = installedVersionSignatureInternal?.takeIf { it.isNotBlank() } ?: version ?: return false
        // An explicit switch between stable and preview stays permitted; inside the
        // installed channel a withdrawal must not roll the version backwards.
        if (channel != null && isBundlePrereleaseTag(current) != channel) return false
        return (compareBundleVersions(info.version, current) ?: 0) < 0
    }

    internal open suspend fun releaseCredentialGeneration(): String? = null

    protected suspend fun checkReleaseCredential(generation: String?) {
        if (generation != releaseCredentialGeneration()) throw IOException("GitLab credentials changed. Retry the request.")
    }

    suspend fun fetchLatestReleaseInfo(refresh: Boolean = false): ReVancedAsset {
        val key = "$uid|${latestInfoCacheIdentity()}"
        val generation = releaseCredentialGeneration()
        val now = System.currentTimeMillis()
        val request = Any()
        val cached = synchronized(changelogCache) {
            changelogCache[key]?.takeIf {
                !refresh && it.generation == generation && now - it.timestamp in 0..CHANGELOG_CACHE_TTL
            } ?: run {
                pendingChangelogs.getOrPut(key) { mutableListOf() }.add(request)
                null
            }
        }
        if (cached != null) {
            checkReleaseCredential(generation)
            return cached.asset
        }

        // A definitive answer supersedes older in-flight reads, even when the
        // channel is empty. A failed or cancelled request supersedes nothing.
        suspend fun publish(asset: ReVancedAsset?) {
            checkReleaseCredential(generation)
            synchronized(changelogCache) {
                val pending = pendingChangelogs[key] ?: return
                val position = pending.indexOf(request)
                if (position < 0) return
                pending.subList(0, position + 1).clear()
                if (asset == null) changelogCache.remove(key)
                else changelogCache[key] = CachedChangelog(asset, now, generation)
                publishedReleases[key] = PublishedRelease(asset, generation, now)
            }
        }
        try {
            val asset = try {
                getLatestInfo(generation, refresh)
            } catch (empty: NoAvailableBundleException) {
                publish(null)
                throw empty
            }
            publish(asset)
            return asset
        } finally {
            synchronized(changelogCache) {
                pendingChangelogs[key]?.let { pending ->
                    pending.remove(request)
                    if (pending.isEmpty()) pendingChangelogs.remove(key)
                }
            }
        }
    }

    protected fun isGitLabChangelog(asset: ReVancedAsset) =
        this is JsonPatchBundle && bundleManifestSource(endpoint).gitLabProjectForPin(asset) != null

    protected fun allowsUpstreamNotes(asset: ReVancedAsset) =
        asset.gitLabNotesGeneration == "" && endpoint == endpoint.bundleEndpointForExport()

    // UpmAPI can use the user's GitHub token. Never use it for a GitLab source or mark its private replies public.
    protected fun publicGitHubRepository(asset: ReVancedAsset): String? {
        if (!allowsUpstreamNotes(asset)) return null
        val page = checkedGitHubReleasePage(asset.pageUrl, asset.version)
        val download = asset.downloadUrl.takeIf { link ->
            val uri = runCatching { java.net.URI(link) }.getOrNull() ?: return@takeIf false
            uri.scheme == "https" && uri.port in setOf(-1, 443) && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null
        }
        return inferGitHubRepoUrl(page, download)
    }

    protected fun gitHubReleasesUrl(repository: String) =
        "https://api.github.com/repos/${repository.removePrefix("https://github.com/")}/releases"

    suspend fun fetchLatestChangelog(forAvailableUpdate: Boolean = false): PatchBundleChangelogResult {
        // A backup can keep anonymous notes even after its temporary download link expires.
        // Reading them must not renew the link or cache a redacted asset for installation.
        if (!forAvailableUpdate && this is JsonPatchBundle && useSpecificVersion) {
            val pin = selectedVersion
            if (pin != null && pin.downloadUrl.isBlank() && pin.gitLabAssetKey != null &&
                pin.gitLabNotesGeneration == "" && pin.description.isNotBlank()
            ) return PatchBundleChangelogResult(pin)
        }
        // Update discovery ignores an install pin. Show the notes for the release being
        // advertised; an empty version pin must not prevent reading a channel's notes.
        val asset = if (forAvailableUpdate || (this is JsonPatchBundle && useSpecificVersion && selectedVersion == null)) {
            fetchAvailableUpdateInfo()
        } else fetchLatestReleaseInfo()
        val fallback = PatchBundleChangelogResult(asset)
        if (this is GitHubPullRequestBundle) return fallback
        val release = try {
            if (isGitLabChangelog(asset)) {
                val repo = publicGitHubRepository(asset) ?: return fallback
                val tag = URLEncoder.encode(asset.version, StandardCharsets.UTF_8.name()).replace("+", "%20")
                http.request<GitHubRelease> { url("${gitHubReleasesUrl(repo)}/tags/$tag") }
                    .getOrNull()?.takeIf { it.tagName == asset.version && !it.draft }
            } else {
                val repo = inferGitHubRepoUrl(asset.pageUrl, asset.downloadUrl, endpoint) ?: return fallback
                val releaseApi: UpmAPI by inject()
                releaseApi.getRepositoryReleaseByTag(repo, asset.version).getOrNull()
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return fallback
        val body = release.body?.takeIf { it.isNotBlank() } ?: return fallback
        return PatchBundleChangelogResult(asset.copy(description = body), hasReleaseBody = true)
    }

    suspend fun fetchHistoricalChangelogEntries(
        limit: Int = DEFAULT_CHANGELOG_HISTORY_LIMIT
    ): List<PatchBundleChangelogEntry> {
        val generation = releaseCredentialGeneration()
        val key = "$uid|$limit|${historicalInfoCacheIdentity()}"
        val now = System.currentTimeMillis()
        val cached = changelogHistoryCacheMutex.withLock {
            changelogHistoryCache[key]?.takeIf { it.generation == generation && now - it.timestamp <= CHANGELOG_CACHE_TTL }
        }
        if (cached != null) {
            checkReleaseCredential(generation)
            return cached.entries
        }

        val entries = getHistoricalChangelogEntries(limit)
        checkReleaseCredential(generation)
        changelogHistoryCacheMutex.withLock {
            changelogHistoryCache[key] = CachedChangelogHistory(entries, now, generation)
        }
        return entries
    }

    protected open suspend fun latestInfoCacheIdentity(): String = endpoint

    protected open suspend fun latestPublicationCacheIdentity(): String = latestInfoCacheIdentity()

    protected open suspend fun historicalInfoCacheIdentity(): String = latestInfoCacheIdentity()

    protected open suspend fun getHistoricalChangelogEntries(limit: Int): List<PatchBundleChangelogEntry> =
        emptyList()

    suspend fun changelogHistoryIdentity(): String {
        val identity = historicalInfoCacheIdentity()
        return releaseCredentialGeneration()?.let { "$identity|credential=$it" } ?: identity
    }

    protected suspend fun fetchGitHubChangelogHistory(
        limit: Int,
        prerelease: Boolean? = null,
        vararg candidates: String?
    ): List<PatchBundleChangelogEntry> {
        val repoUrl = inferGitHubRepoUrl(*candidates) ?: return emptyList()
        val api: UpmAPI by inject()
        return api.getRepositoryReleaseHistory(repoUrl, prerelease = prerelease, limit = limit)
            .getOrThrow()
            .map { release -> release.toChangelogEntry(repoUrl) }
    }

    protected fun inferGitHubRepoUrl(vararg candidates: String?): String? =
        candidates.asSequence()
            .mapNotNull(::parseGitHubRepoUrl)
            .firstOrNull()

    private fun parseGitHubRepoUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val parsed = runCatching { Url(trimmed) }.getOrNull() ?: return null
        val host = parsed.host.lowercase()
        val segments = parsed.encodedPath.trim('/').split('/').filter { it.isNotBlank() }
        if (segments.size < 2) return null

        val ownerRepo = when {
            host == "github.com" -> segments[0] to segments[1]
            host == "raw.githubusercontent.com" -> segments[0] to segments[1]
            host == "api.github.com" -> {
                val reposIndex = segments.indexOf("repos")
                if (reposIndex < 0 || segments.size <= reposIndex + 2) return null
                segments[reposIndex + 1] to segments[reposIndex + 2]
            }
            else -> return null
        }

        val owner = ownerRepo.first.removeSuffix(".git")
        val repo = ownerRepo.second.removeSuffix(".git")
        if (owner.isBlank() || repo.isBlank()) return null
        return "https://github.com/$owner/$repo"
    }

    data class PublishedRelease(val asset: ReVancedAsset?, val generation: String?, val timestamp: Long)

    /** Stream key used by a fetch; capture before the network call for non-suspending revalidation. */
    suspend fun latestPublicationKey(): String = "$uid|${latestPublicationCacheIdentity()}"

    /** Newest answer published by a completed lookup on this release stream, including withdrawals. */
    fun latestPublishedRelease(publicationKey: String): PublishedRelease? =
        synchronized(changelogCache) { publishedReleases[publicationKey] }

    suspend fun latestPublishedRelease(): PublishedRelease? = latestPublishedRelease(latestPublicationKey())

    companion object {
        const val updateFailMsg = "Failed to update patches"
        private const val CHANGELOG_CACHE_TTL = 10 * 60 * 1000L
        private const val DEFAULT_CHANGELOG_HISTORY_LIMIT =
            PreferencesManager.DEFAULT_BUNDLE_CHANGELOG_FETCH_LIMIT
        private val changelogCache = mutableMapOf<String, CachedChangelog>()
        private val publishedReleases = mutableMapOf<String, PublishedRelease>()
        private val pendingChangelogs = mutableMapOf<String, MutableList<Any>>()
        private val changelogHistoryCacheMutex = Mutex()
        private val changelogHistoryCache = mutableMapOf<String, CachedChangelogHistory>()
    }

    val installedVersionSignature: String? get() = installedVersionSignatureInternal

    protected fun normalizeVersionForCompare(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val noPrefix = trimmed.removePrefix("v").removePrefix("V")
        val noBuild = noPrefix.substringBefore('+')
        return noBuild.ifBlank { null }
    }

    protected fun validateDownloadedPatchBundle(file: File, fileNameHint: String) {
        val length = runCatching { file.length() }.getOrDefault(0L)
        if (length < 8L) {
            runCatching { file.delete() }
            throw IOException("Downloading patch bundle produced an empty or truncated patch bundle (size=$length)")
        }

        val isReseamBundle = ReseamBundleFormat.isBundle(file)
        require(!directory.resolve("reseam-signer").exists() || isReseamBundle) {
            "A pinned Reseam source must provide a signed Reseam bundle."
        }
        if (ReseamBundleFormat.isCandidate(file, fileNameHint)) {
            // Verify signatures and signer continuity before replacing an installed bundle.
            ReseamRuntimeBridge.loadMetadata(file.absolutePath)
            return
        }

        val manifestAttributes = runCatching {
            PatchBundle(file.absolutePath).manifestAttributes
        }.getOrNull()
        if (manifestAttributes == null) {
            throw IOException("Downloaded file is not a valid patch bundle archive")
        }

        JarFile(file).use { jar ->
            val entries = jar.entries()
            var hasDexEntry = false
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.name.endsWith(".dex", ignoreCase = true)) continue
                hasDexEntry = true
                if (entry.size <= 0L) {
                    throw IOException("Downloaded patch bundle contains empty dex entries")
                }
            }
            if (!hasDexEntry) {
                throw IOException("Downloaded patch bundle is missing dex entries")
            }
        }
    }
}

class JsonPatchBundle(
    name: String,
    uid: Int,
    displayName: String?,
    createdAt: Long?,
    updatedAt: Long?,
    installedVersionSignature: String?,
    error: Throwable?,
    directory: File,
    endpoint: String,
    autoUpdate: Boolean,
    searchUpdate: Boolean,
    lastNotifiedVersion: String?,
    enabled: Boolean,
    val usePrereleases: Boolean = false,
    val useLatest: Boolean = false,
    val useSpecificVersion: Boolean = false,
    val selectedVersion: ReVancedAsset? = null,
) : RemotePatchBundle(
    name,
    uid,
    displayName,
    createdAt,
    updatedAt,
    installedVersionSignature,
    error,
    directory,
    endpoint,
    autoUpdate,
    searchUpdate,
    lastNotifiedVersion,
    enabled
) {
    override val supportsHistoricalChangelog: Boolean = true
    private val releaseApi: UpmAPI by inject()
    val supportsPrereleases: Boolean = repositoryReleaseSource() != null
    val releaseChannel: RepositoryBundleReleaseChannel
        get() = when {
            useLatest -> RepositoryBundleReleaseChannel.LATEST
            usePrereleases -> RepositoryBundleReleaseChannel.PRERELEASE
            else -> RepositoryBundleReleaseChannel.RELEASE
        }

    override suspend fun update(
        onProgress: PatchBundleDownloadProgress?, beforeDownload: suspend () -> Unit,
    ): PatchBundleDownloadResult? {
        if (useSpecificVersion && selectedVersion == null) return null
        return super.update(onProgress, beforeDownload)
    }

    override suspend fun fetchAvailableUpdateInfo(refresh: Boolean): ReVancedAsset =
        if (useSpecificVersion) {
            withRepositorySettings(repositorySettings.copy(useSpecificVersion = false))
                .fetchLatestReleaseInfo(refresh)
        } else {
            fetchLatestReleaseInfo(refresh)
        }

    protected override suspend fun latestPublicationCacheIdentity(): String =
        if (useSpecificVersion) {
            withRepositorySettings(repositorySettings.copy(useSpecificVersion = false))
                .latestInfoCacheIdentity()
        } else {
            latestInfoCacheIdentity()
        }

    // A restored pin can name the exported manifest while this installation retains its signed URL.
    private fun ReVancedAsset.isManifestPin() = pageUrl == endpoint || pageUrl == endpoint.bundleEndpointForExport()

    private fun ReVancedAsset.hasGitLabNotes() =
        gitLabAssetKey != null || bundleManifestSource(endpoint).gitLabProjectForPin(this) != null

    private fun ReVancedAsset.withNotesOrigin(generation: String?) =
        if (hasGitLabNotes()) copy(gitLabNotesGeneration = generation) else this

    // Anonymous notes stay public. A missing origin is not proof of anonymous access.
    private fun ReVancedAsset.forCredential(generation: String?) = when {
        gitLabNotesGeneration == "" || gitLabNotesGeneration == generation.orEmpty() -> this
        hasGitLabNotes() -> copy(description = "", gitLabNotesGeneration = null)
        else -> this
    }

    override suspend fun getLatestInfo(generation: String?, refresh: Boolean) = withContext(Dispatchers.IO) {
        if (useSpecificVersion) {
            val pin = selectedVersion?.forCredential(generation) ?: error("Select a patch bundle version before updating.")
            if (pin.downloadUrl.isNotBlank()) {
                if (pin.isManifestPin() && pin.reseamPublicKey != null) {
                    return@withContext acceptReseamRelease(ReseamBundleIndex.Release(pin, pin.reseamPublicKey), generation)
                }
                return@withContext pin
            }
            return@withContext resolveGitLabPin(pin, generation)
                ?: error("The pinned GitLab asset is unavailable.")
        }
        latestUnpinnedRelease(generation).checkRegistryVersion(exactRegistryVersion())
    }

    // A failed credential read says nothing about whether the index exists. Only an
    // unavailable document can fall back to repository release discovery.
    private suspend fun manifestForDiscovery() = try {
        Result.success(bundleHttp.requestManifest(endpoint))
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: GitLabCredentialReadException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }

    private suspend fun latestUnpinnedRelease(generation: String?): ReVancedAsset {
        val releaseSource = configuredReleaseSource()
        val root = endpoint.trimEnd('/')
        val isRepositoryRoot = when (releaseSource) {
            is RepositoryReleaseSource.Forgejo -> releaseSource.isRepositoryRoot()
            is RepositoryReleaseSource.GitLab -> root.startsWith("${releaseSource.origin}/") &&
                root.toHttpUrlOrNull()?.let { url ->
                    url.query == null && url.fragment == null && url.pathSegments == releaseSource.repositoryPath.split('/')
                } == true
            else -> false
        }
        if (isRepositoryRoot) {
            return requestLatestRepositoryRelease(
                requireNotNull(releaseSource), preferredExtension = repositoryBundleExtension(),
                prerelease = when (releaseChannel) {
                    RepositoryBundleReleaseChannel.RELEASE -> false
                    RepositoryBundleReleaseChannel.PRERELEASE -> true
                    RepositoryBundleReleaseChannel.LATEST -> null
                }
            ) ?: throw NoAvailableBundleException("No compatible repository release asset found")
        }
        val document = manifestForDiscovery()
        val prerelease = when (releaseChannel) {
            RepositoryBundleReleaseChannel.RELEASE -> false
            RepositoryBundleReleaseChannel.PRERELEASE -> true
            RepositoryBundleReleaseChannel.LATEST -> null
        }
        // A Reseam index owns release selection and signer trust even when hosted on GitHub.
        // Parse and validate it outside the legacy repository fallback so errors cannot bypass it.
        document.getOrNull()?.let { manifest ->
            when (val selected = manifest.decode { ReseamBundleIndex.select(it, endpoint, prerelease) }) {
                null -> Unit // A legacy manifest still follows the repository rules below.
                is ReseamBundleIndex.Release ->
                    return acceptReseamRelease(selected, generation).withNotesOrigin(manifest.notesGeneration)
                is ReseamBundleIndex.EmptyChannel -> {
                    val signer = directory.resolve("reseam-signer")
                    require(!signer.exists() || signer.readText().trim().equals(selected.publicKey, ignoreCase = true)) {
                        "Reseam publisher key changed."
                    }
                    throw NoAvailableBundleException("Reseam index has no release in the selected channel.")
                }
            }
        }

        fun requestManifest(): ReVancedAsset {
            val manifest = document.getOrThrow()
            val asset = manifest.decode { http.json.decodeFromJsonElement<ReVancedAsset>(it) }
                .withNotesOrigin(manifest.notesGeneration)
            val project = bundleManifestSource(endpoint, releaseSource) as? RepositoryReleaseSource.GitLab ?: return asset
            // History and backups reuse the page, but only the download needs a signed URL.
            val page = project.checkedReleasePage(asset.pageUrl, asset.version)
                ?: if (allowsUpstreamNotes(asset)) checkedGitHubReleasePage(asset.pageUrl, asset.version) else null
            return asset.copy(pageUrl = page)
        }

        if (!supportsPrereleases || releaseSource == null ||
            (releaseSource is RepositoryReleaseSource.GitLab &&
                (releaseSource.origin == "https://gitlab.com" || endpoint.startsWith("${releaseSource.origin}/api/v4/projects/")) &&
                releaseChannel == RepositoryBundleReleaseChannel.RELEASE)
        ) {
            return requestManifest()
        }

        return resolveRepositoryBundleRelease(
            requestManifest = { requestManifest() },
            requestRelease = { manifest ->
                requestLatestRepositoryRelease(
                    source = releaseSource,
                    preferredExtension = repositoryBundleExtension(manifest),
                    prerelease = prerelease,
                ) ?: if (manifest != null && releaseChannel != RepositoryBundleReleaseChannel.RELEASE) {
                    throw NoAvailableBundleException("No compatible repository release asset found")
                } else null
            },
            fallbackToManifestWhenReleaseMissing =
                releaseChannel == RepositoryBundleReleaseChannel.RELEASE,
        )
    }

    override suspend fun getHistoricalChangelogEntries(limit: Int) = withContext(Dispatchers.IO) {
        val latest = runCatching { fetchLatestReleaseInfo() }.getOrNull()
        val prerelease = when (releaseChannel) {
            RepositoryBundleReleaseChannel.RELEASE -> false
            RepositoryBundleReleaseChannel.PRERELEASE -> true
            RepositoryBundleReleaseChannel.LATEST -> null
        }
        if (latest == null || !isGitLabChangelog(latest)) {
            return@withContext fetchGitHubChangelogHistory(limit, prerelease, latest?.pageUrl, latest?.downloadUrl, endpoint)
        }
        val repo = publicGitHubRepository(latest) ?: return@withContext emptyList()
        val target = limit.coerceAtLeast(1)
        val size = target.coerceIn(20, 100)
        val history = mutableListOf<PatchBundleChangelogEntry>()
        scanRepositoryReleasePages(size, prerelease, null, fetch = { page ->
            http.request<List<GitHubRelease>> { url("${gitHubReleasesUrl(repo)}?per_page=$size&page=$page") }
        }) { releases ->
            releases.take(target - history.size).mapTo(history) {
                it.toChangelogEntry(repo).copy(gitLabNotesPublic = true)
            }
            Unit.takeIf { history.size == target }
        }.getOrThrow()
        history.toList()
    }

    val releaseSelectionKey: String
        get() = "$endpoint|channel=${releaseChannel.name}|pin=$useSpecificVersion|" +
            "${selectedVersion?.version}|${selectedVersion?.downloadUrl}|${selectedVersion?.gitLabAssetKey}|" +
            "${selectedVersion?.reseamPublicKey}"

    override suspend fun releaseCredentialGeneration(): String? = when (val source = bundleManifestSource(endpoint)) {
        is RepositoryReleaseSource.GitLab -> bundleHttp.credentialGeneration(source.origin)
        is RepositoryReleaseSource.Forgejo ->
            if (source.isRepositoryRoot()) bundleHttp.credentialGeneration(source.origin) else null
        else -> null
    }

    override suspend fun latestInfoCacheIdentity(): String = withContext(Dispatchers.IO) {
        val key = if (replacingRepository) "$releaseSelectionKey|replacement" else releaseSelectionKey
        if (useSpecificVersion) "$key|notes=${selectedVersion?.gitLabNotesGeneration}" else key
    }

    override suspend fun historicalInfoCacheIdentity(): String =
        "$endpoint|history|channel=${releaseChannel.name}"

    override fun copy(
        error: Throwable?,
        name: String,
        displayName: String?,
        createdAt: Long?,
        updatedAt: Long?,
        autoUpdate: Boolean,
        searchUpdate: Boolean,
        lastNotifiedVersion: String?,
        enabled: Boolean
    ) = JsonPatchBundle(
        name,
        uid,
        displayName,
        createdAt,
        updatedAt,
        installedVersionSignature,
        error,
        directory,
        endpoint,
        autoUpdate,
        searchUpdate,
        lastNotifiedVersion,
        enabled,
        usePrereleases,
        useLatest,
        useSpecificVersion,
        selectedVersion,
    )

    fun withReleaseChannel(channel: RepositoryBundleReleaseChannel) = JsonPatchBundle(
        name,
        uid,
        displayName,
        createdAt,
        updatedAt,
        installedVersionSignature,
        error,
        directory,
        endpoint,
        autoUpdate,
        searchUpdate,
        lastNotifiedVersion,
        enabled,
        if (channel == RepositoryBundleReleaseChannel.LATEST) usePrereleases
        else channel == RepositoryBundleReleaseChannel.PRERELEASE,
        channel == RepositoryBundleReleaseChannel.LATEST,
        useSpecificVersion,
        selectedVersion,
    )

    val repositorySettings: RepositoryBundleSettings
        get() = RepositoryBundleSettings(usePrereleases, useLatest, useSpecificVersion, selectedVersion)

    // An endpoint edit keeps the installed archive until publication, even across a failed download
    // and reload. Remember its original repository, not a chain of failed replacement URLs.
    internal fun rememberInstalledRepository(previousEndpoint: String) {
        if (installedRepositoryKey.exists() || directory.resolve("reseam-signer").exists() ||
            !ReseamBundleFormat.isBundle(patchesFile)) return
        val previous = repositoryKey(previousEndpoint)
        if (!previous.contentEquals(repositoryKey(endpoint))) installedRepositoryKey.writeBytes(previous)
    }

    private fun repositoryKey(url: String): ByteArray {
        val repository = when (val source = RepositoryReleaseSourceParser.parse(url)) {
            is RepositoryReleaseSource.GitHub -> source.repositoryUrl
            is RepositoryReleaseSource.GitLab -> "${source.origin}/${source.repositoryPath}"
            is RepositoryReleaseSource.Forgejo -> source.asGitLab()?.webUrl ?: source.repositoryUrl
            null -> ""
        }
        return java.security.MessageDigest.getInstance("SHA-256").digest(repository.toByteArray())
    }

    private val replacingRepository: Boolean
        get() = installedRepositoryKey.isFile && installedRepositoryKey.length() == 32L &&
            !installedRepositoryKey.readBytes().contentEquals(repositoryKey(endpoint))

    fun withRepositorySettings(settings: RepositoryBundleSettings) = JsonPatchBundle(
        name, uid, displayName, createdAt, updatedAt, installedVersionSignature, error,
        directory, endpoint, autoUpdate, searchUpdate, lastNotifiedVersion, enabled,
        settings.usePrereleases, settings.useLatest, settings.useSpecificVersion, settings.selectedVersion,
    )

    private fun repositoryBundleExtension(manifest: ReVancedAsset? = null): String? = when {
        directory.resolve("reseam-signer").isFile -> "reseam"
        !replacingRepository && ReseamBundleFormat.isBundle(patchesFile) -> "reseam"
        else -> manifest?.downloadUrl?.patchBundleExtension()
    }

    /** All published stable and development releases with a usable bundle asset. */
    suspend fun fetchAvailableVersions(): List<ReVancedAsset> {
        val generation = releaseCredentialGeneration()
        val versions = loadAvailableVersions(generation)
        checkReleaseCredential(generation)
        return versions
    }

    private suspend fun loadAvailableVersions(generation: String?): List<ReVancedAsset> = withContext(Dispatchers.IO) {
        val document = manifestForDiscovery().getOrNull()
        document?.decode { ReseamBundleIndex.parseAll(it, endpoint) }?.let { releases ->
            return@withContext releases.map {
                acceptReseamRelease(it, generation).withNotesOrigin(document.notesGeneration)
            }.distinctBy { it.version }
        }
        val source = configuredReleaseSource() ?: error("This source has no release history.")
        val manifest = try {
            document?.decode { http.json.decodeFromJsonElement<ReVancedAsset>(it) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val preferredExtension = repositoryBundleExtension(manifest)
        suspend fun gitLabVersions(source: RepositoryReleaseSource.GitLab): List<ReVancedAsset> {
            val project = URLEncoder.encode(source.repositoryPath, StandardCharsets.UTF_8.name())
                .replace("+", "%20")
            val result = mutableListOf<ReVancedAsset>()
            val seenTags = mutableSetOf<String>()
            var page = 1
            while (true) {
                val batch = gitLabPage("${source.origin}/api/v4/projects/$project/releases?per_page=100&page=$page")
                val fresh = batch.filter { seenTags.add(it.first.tagName) }
                if (fresh.isEmpty()) break
                result += fresh.mapNotNull { (release, owner) ->
                    release.takeUnless { it.upcomingRelease }
                        ?.toPatchBundleAsset(source.repositoryPath, preferredExtension, source.origin)
                        ?.withNotesOrigin(owner)
                }
                page++
            }
            return result
        }
        val assets = when (source) {
            is RepositoryReleaseSource.GitHub -> releaseApi.getRepositoryReleaseHistory(
                source.repositoryUrl, prerelease = null, limit = Int.MAX_VALUE
            ).getOrThrow().mapNotNull {
                it.toPatchBundleAsset(source.repositoryUrl, preferredExtension)
            }
            is RepositoryReleaseSource.GitLab -> gitLabVersions(source)
            is RepositoryReleaseSource.Forgejo -> {
                val result = mutableListOf<ReVancedAsset>()
                val seenTags = mutableSetOf<String>()
                var page = 1
                while (true) {
                    val response = http.request<List<GitHubRelease>> {
                        url("${source.apiUrl}/releases?limit=50&page=$page")
                    }
                    if (page == 1 && source.isRepositoryRoot() && response is APIResponse.Error &&
                        response.error.code == HttpStatusCode.NotFound) {
                        result += gitLabVersions(requireNotNull(source.asGitLab()) { "Invalid GitLab project path" })
                        break
                    }
                    val batch = response.getOrThrow()
                    // Servers may cap page sizes. Continue until exhausted, and guard
                    // against servers that ignore the page parameter.
                    val unseen = batch.filter { seenTags.add(it.tagName) }
                    if (unseen.isEmpty()) break
                    result += unseen.filterNot { it.draft }.mapNotNull {
                        it.toPatchBundleAsset(source.repositoryUrl, preferredExtension)
                    }
                    page++
                }
                result
            }
        }
        assets.distinctBy { it.version }.sortedByDescending { it.createdAt }
    }

    private suspend fun acceptReseamRelease(reseam: ReseamBundleIndex.Release, generation: String?): ReVancedAsset {
        reseam.publicKey?.let { key ->
            require(key.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid Reseam publisher key." }
            val signer = directory.resolve("reseam-signer")
            if (signer.exists()) {
                require(signer.readText().trim().equals(key, ignoreCase = true)) {
                    "Reseam publisher key changed. Remove and import this source again if you trust the new key."
                }
            } else {
                // Trust is persisted before the caller checks whether it can cache the response.
                checkReleaseCredential(generation)
                directory.mkdirs()
                signer.writeText(key)
            }
        }
        return if (bundleManifestSource(endpoint) is RepositoryReleaseSource.GitLab) {
            reseam.asset.copy(reseamPublicKey = reseam.publicKey)
        } else reseam.asset
    }

    private fun repositoryReleaseSource(): RepositoryReleaseSource? =
        RepositoryReleaseSourceParser.parse(endpoint)

    private fun RepositoryReleaseSource.Forgejo.isRepositoryRoot() = endpoint.trimEnd('/') == repositoryUrl

    internal suspend fun configuredReleaseSource(): RepositoryReleaseSource? {
        val source = repositoryReleaseSource()
        // A two-part self-hosted repo URL is ambiguous until the user identifies their GitLab server.
        return if (source is RepositoryReleaseSource.Forgejo && source.isRepositoryRoot() &&
            bundleHttp.isConfiguredOrigin(source.origin)) {
            source.asGitLab()
        } else source
    }

    private suspend fun requestLatestRepositoryRelease(
        source: RepositoryReleaseSource,
        preferredExtension: String?,
        prerelease: Boolean?,
    ): ReVancedAsset? = when (source) {
        is RepositoryReleaseSource.GitHub -> releaseApi.findInRepositoryReleases(source.repositoryUrl, prerelease, 50) { page ->
            page.mapNotNull { it.toPatchBundleAsset(source.repositoryUrl, preferredExtension, requireTime = true) }
                .maxByOrNull { it.createdAt }
        }.getOrThrow()

        // Forgejo and Gitea use the same public release/asset fields as GitHub.
        // https://forgejo.org/docs/latest/user/api/usage/
        is RepositoryReleaseSource.Forgejo -> {
            val response = http.request<List<GitHubRelease>> {
                url("${source.apiUrl}/releases?limit=50")
            }
            // A repository root does not identify its server software. Try GitLab only if
            // the Forgejo endpoint is absent; authentication and network errors stay errors.
            if (source.isRepositoryRoot() && response is APIResponse.Error && response.error.code == HttpStatusCode.NotFound) {
                requestLatestRepositoryRelease(
                    requireNotNull(source.asGitLab()) { "Invalid GitLab project path" },
                    preferredExtension, prerelease
                )
            } else {
                firstPageWithBundle(response.getOrThrow(), GitHubRelease::tagName, next = { page ->
                    http.request<List<GitHubRelease>> { url("${source.apiUrl}/releases?limit=50&page=$page") }.getOrThrow()
                }) { release ->
                    release.takeIf { !it.draft && (prerelease == null || it.prerelease == prerelease) }
                        ?.toPatchBundleAsset(source.repositoryUrl, preferredExtension, requireTime = true)
                }
            }
        }

        is RepositoryReleaseSource.GitLab -> {
            findGitLabRelease(source) { release ->
                release.takeIf { !it.upcomingRelease && (prerelease == null || isBundlePrereleaseTag(it.tagName) == prerelease) }
                    ?.toPatchBundleAsset(source.repositoryPath, preferredExtension, source.origin, requireTime = true)
            }
        }
    }

    // Pages can differ: one may retry anonymously while another succeeds with the token.
    private suspend fun gitLabPage(url: String): List<Pair<GitLabRelease, String>> {
        val page = bundleHttp.requestMetadata<List<GitLabRelease>>(url)
        // Unlike a saved manifest URL, this API address has only our own paging parameters.
        return page.response.getOrThrow().map { it to page.credentialGeneration.orEmpty() }
    }

    private suspend fun findGitLabRelease(
        source: RepositoryReleaseSource.GitLab, select: (GitLabRelease) -> ReVancedAsset?,
    ): ReVancedAsset? {
        val project = URLEncoder.encode(source.repositoryPath, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val url = "${source.origin}/api/v4/projects/$project/releases?per_page=50"
        return firstPageWithBundle(gitLabPage(url), tag = { it.first.tagName },
            next = { page -> gitLabPage("$url&page=$page") },
            asset = { (release, owner) -> select(release)?.withNotesOrigin(owner) })
    }

    private suspend fun resolveGitLabPin(pin: ReVancedAsset, generation: String?): ReVancedAsset? {
        val key = pin.gitLabAssetKey ?: return null
        val manifest = pin.isManifestPin()
        val source = if (manifest) bundleManifestSource(endpoint) else repositoryReleaseSource()
        val project = when (source) {
            is RepositoryReleaseSource.GitLab -> source
            // A two-component self-hosted root can have been identified by the original credentials.
            is RepositoryReleaseSource.Forgejo -> source.takeIf { it.isRepositoryRoot() }?.asGitLab() ?: return null
            else -> return null
        }
        if (manifest) {
            val document = bundleHttp.requestManifest(endpoint)
            val releases = document.decode { ReseamBundleIndex.parseAll(it, endpoint) }
            return releases?.singleOrNull {
                it.asset.version == pin.version && gitLabUrlKey(it.asset.downloadUrl) == key
            }?.let { release ->
                require(pin.reseamPublicKey == null || pin.reseamPublicKey.equals(release.publicKey, ignoreCase = true)) {
                    "Reseam publisher key changed."
                }
                acceptReseamRelease(release, generation).withNotesOrigin(document.notesGeneration)
            }
        }
        return findGitLabRelease(project) { release ->
            if (release.tagName != pin.version || release.upcomingRelease) return@findGitLabRelease null
            release.toPatchBundleAsset(project.repositoryPath, null, project.origin, key)
                ?: error("The pinned GitLab asset is missing or ambiguous.")
        }
    }

    /** A server can cap page size, or fill a page with prereleases or unrelated assets. */
    private suspend fun <R> firstPageWithBundle(
        first: List<R>, tag: (R) -> String, next: suspend (Int) -> List<R>, asset: (R) -> ReVancedAsset?,
    ): ReVancedAsset? {
        val seen = mutableSetOf<String>()
        var batch = first
        var page = 1
        while (true) {
            val fresh = batch.filter { seen.add(tag(it)) }
            if (batch.isEmpty()) return null
            if (fresh.isEmpty()) throw NoSuchElementException("Repository release feed repeated a page")
            fresh.mapNotNull(asset).maxByOrNull { it.createdAt }?.let { return it }
            batch = next(++page)
        }
    }

    private fun GitHubRelease.toPatchBundleAsset(
        repositoryUrl: String,
        preferredExtension: String?,
        requireTime: Boolean = false,
    ): ReVancedAsset? {
        require(!requireTime || hasAssetList) { "Missing repository release assets." }
        val asset = assets.selectGitHubPatchBundleAsset(preferredExtension) ?: return null
        val created = (publishedAt ?: createdAt).releaseTime(requireTime) ?: return null
        return ReVancedAsset(
            downloadUrl = asset.downloadUrl,
            createdAt = created,
            signatureDownloadUrl = assets.findGitHubSignatureUrl(asset.name),
            pageUrl = repositoryReleasePage(repositoryUrl.removeSuffix("/"), tagName),
            description = body?.ifBlank { name.orEmpty() } ?: name.orEmpty(),
            version = tagName
        )
    }

    private fun GitLabRelease.toPatchBundleAsset(
        repositoryPath: String,
        preferredExtension: String?,
        origin: String = "https://gitlab.com",
        pinnedKey: String? = null,
        requireTime: Boolean = false,
    ): ReVancedAsset? {
        val assetLinks = assets.links ?: if (requireTime) error("Missing GitLab release links.") else return null
        val linksToCheck = if (pinnedKey == null) assetLinks else {
            val match = assetLinks.singleOrNull { link ->
                if (pinnedKey.startsWith("url:")) gitLabUrlKey(link.resolvedGitLabUrl(origin)) == pinnedKey
                else gitLabAssetKey("name", link.name) == pinnedKey
            } ?: return null
            listOf(match)
        }
        val asset = linksToCheck.selectGitLabPatchBundleAsset(preferredExtension) ?: return null
        val created = (releasedAt ?: createdAt).releaseTime(requireTime) ?: return null
        val project = RepositoryReleaseSource.GitLab(repositoryPath, origin)
        val download = asset.resolvedGitLabUrl(origin)
        return ReVancedAsset(
            downloadUrl = download,
            gitLabAssetKey = gitLabAssetKey("name", asset.name),
            createdAt = created,
            signatureDownloadUrl = assetLinks.findGitLabSignatureUrl(asset.name, origin),
            // Changelog entries also persist this field, independently of the installed-page record.
            pageUrl = project.checkedReleasePage(links?.self, tagName)
                ?: project.webUrl?.let { repositoryReleasePage(it, tagName, project) }
                ?: project.checkedReleasePage(download, tagName),
            description = description?.ifBlank { name.orEmpty() } ?: name.orEmpty(),
            version = tagName
        )
    }

    private fun List<GitHubAsset>.selectGitHubPatchBundleAsset(
        preferredExtension: String?
    ): GitHubAsset? {
        val matching = filter { asset ->
            val extension = asset.name.patchBundleExtension() ?: asset.downloadUrl.patchBundleExtension()
            extension != null && (preferredExtension == null || extension == preferredExtension)
        }
        val usable = matching.firstOrNull { it.downloadUrl.isNotBlank() }
        if (usable == null && matching.isNotEmpty()) error("Release asset URL is missing.")
        return usable
    }

    private fun List<GitLabReleaseLink>.selectGitLabPatchBundleAsset(
        preferredExtension: String?
    ): GitLabReleaseLink? {
        val matching = filter { link ->
            val extension = link.name.patchBundleExtension() ?: link.resolvedGitLabUrl().patchBundleExtension()
            extension != null && (preferredExtension == null || extension == preferredExtension)
        }
        val usable = matching.firstOrNull { link ->
            val raw = link.directAssetUrl?.takeUnless { it.isBlank() } ?: link.url
            val path = runCatching { java.net.URI(raw).rawPath }.getOrNull()
            !path.isNullOrBlank() && path.trim('/').isNotBlank()
        }
        if (usable == null && matching.isNotEmpty()) error("Release asset URL is missing.")
        return usable
    }

    private fun List<GitHubAsset>.findGitHubSignatureUrl(assetName: String): String? {
        val candidates = signatureNames(assetName)
        return firstOrNull { it.name in candidates }?.downloadUrl
    }

    private fun List<GitLabReleaseLink>.findGitLabSignatureUrl(
        assetName: String, origin: String = "https://gitlab.com"
    ): String? {
        val candidates = signatureNames(assetName)
        return firstOrNull { it.name in candidates }?.resolvedGitLabUrl(origin)
    }

    private fun signatureNames(assetName: String): Set<String> {
        val base = assetName.substringBeforeLast('.', assetName)
        return setOf("$assetName.sig", "$assetName.asc", "$base.sig", "$base.asc")
    }

    private fun GitLabReleaseLink.resolvedGitLabUrl(origin: String = "https://gitlab.com"): String {
        val raw = directAssetUrl?.takeUnless { it.isBlank() } ?: url
        return runCatching { java.net.URI("$origin/").resolve(raw).toString() }.getOrDefault(raw)
    }

    private fun String.patchBundleExtension(): String? {
        val parts = toHttpUrlOrNull()?.pathSegments
        val fileName = when {
            parts == null -> substringBefore('?').substringBefore('#')
            // The GitLab Files API encodes the entire file path in the segment before /raw.
            parts.size == 8 && parts.take(3) == listOf("api", "v4", "projects") &&
                parts[3].isNotBlank() && parts.subList(4, 6) == listOf("repository", "files") &&
                parts.last() == "raw" -> parts[6]
            else -> parts.last()
        }
        return fileName.substringAfterLast('.', "")
            .lowercase()
            .takeIf { it == "rvp" || it == "mpp" || it == "reseam" }
    }

    // History can skip an undated row. A latest check cannot infer withdrawal or a rollback from it.
    private fun String?.releaseTime(required: Boolean): LocalDateTime? {
        val time = this?.let { runCatching { Instant.parse(it).toLocalDateTime(TimeZone.UTC) }.getOrNull() }
        if (time == null && required) throw IOException("Missing or invalid repository release timestamp")
        return time
    }

}

// PR #35: https://github.com/Jman-Github/Universal-Patch-Manager/pull/35
class GitHubPullRequestBundle(
    name: String,
    uid: Int,
    displayName: String?,
    createdAt: Long?,
    updatedAt: Long?,
    installedVersionSignature: String?,
    error: Throwable?,
    directory: File,
    endpoint: String,
    autoUpdate: Boolean,
    searchUpdate: Boolean,
    lastNotifiedVersion: String?,
    enabled: Boolean
) : RemotePatchBundle(
    name,
    uid,
    displayName,
    createdAt,
    updatedAt,
    installedVersionSignature,
    error,
    directory,
    endpoint,
    autoUpdate,
    searchUpdate,
    lastNotifiedVersion,
    enabled
) {

    private val api: UpmAPI by inject()

    override suspend fun getLatestInfo(generation: String?, refresh: Boolean) = withContext(Dispatchers.IO) {
        val (owner, repo, prNumber) = endpoint.split("/").let { parts ->
            Triple(parts[3], parts[4], parts[6])
        }

        api.getAssetFromPullRequest(owner, repo, prNumber)
    }

    override suspend fun download(
        info: ReVancedAsset,
        onProgress: PatchBundleDownloadProgress?,
        beforeDownload: suspend () -> Unit,
        generation: String?,
    ) = withContext(Dispatchers.IO) {
        val prefs: PreferencesManager by inject()
        val gitHubPat = prefs.gitHubPat.get().also {
            if (it.isBlank()) throw RuntimeException("PAT is required.")
        }

        val customHttpClient = HttpClient(OkHttp) {
            engine {
                config {
                    // Force HTTP/1.1 to avoid HTTP/2 PROTOCOL_ERROR stream resets when fetching
                    // PR artifacts from GitHub.
                    protocols(listOf(Protocol.HTTP_1_1))
                    followRedirects(true)
                    followSslRedirects(true)
                }
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 10_000
                requestTimeoutMillis = 5 * 60_000
            }
        }

        val staged = stagingFile()
        try {
            with(customHttpClient) {
                beforeDownload()
                prepareGet {
                    url(info.downloadUrl)
                    header("Authorization", "Bearer $gitHubPat")
                }.execute { httpResponse ->
                    staged.outputStream().use { patchOutput ->
                        ZipInputStream(httpResponse.bodyAsChannel().toInputStream()).use { zis ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var copiedBytes = 0L
                            var lastReportedBytes = 0L
                            var lastReportedAt = 0L
                            var extractedTotal: Long? = null

                            var entry = zis.nextEntry
                            while (entry != null) {
                                val entryName = entry.name.lowercase()
                                if (!entry.isDirectory && (entryName.endsWith(".rvp") || entryName.endsWith(".mpp") || entryName.endsWith(".reseam"))) {
                                    extractedTotal = entry.size.takeIf { it > 0 }
                                    while (true) {
                                        val read = zis.read(buffer)
                                        if (read == -1) break
                                        patchOutput.write(buffer, 0, read)
                                        copiedBytes += read.toLong()
                                        val now = System.currentTimeMillis()
                                        if (copiedBytes - lastReportedBytes >= 64 * 1024 || now - lastReportedAt >= 200) {
                                            lastReportedBytes = copiedBytes
                                            lastReportedAt = now
                                            onProgress?.invoke(copiedBytes, extractedTotal)
                                        }
                                    }
                                    break
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }

                            if (copiedBytes <= 0L) {
                                throw IOException("No .rvp, .mpp or .reseam file found in the pull request artifact.")
                            }
                            onProgress?.invoke(copiedBytes, extractedTotal)
                        }
                    }
                }
            }
            validateDownloadedPatchBundle(staged, info.downloadUrl)
            publishBundle(staged)
        } finally {
            staged.delete()
            runCatching { customHttpClient.close() }
        }

        PatchBundleDownloadResult(
            versionSignature = info.version,
            assetCreatedAtMillis = runCatching {
                info.createdAt.toInstant(TimeZone.UTC).toEpochMilliseconds()
            }.getOrNull(),
            changelogAsset = info
        )
    }

    override fun copy(
        error: Throwable?,
        name: String,
        displayName: String?,
        createdAt: Long?,
        updatedAt: Long?,
        autoUpdate: Boolean,
        searchUpdate: Boolean,
        lastNotifiedVersion: String?,
        enabled: Boolean
    ) = GitHubPullRequestBundle(
        name,
        uid,
        displayName,
        createdAt,
        updatedAt,
        installedVersionSignature,
        error,
        directory,
        endpoint,
        autoUpdate,
        searchUpdate,
        lastNotifiedVersion,
        enabled
    )
}

class ExternalGraphqlPatchBundle(
    name: String,
    uid: Int,
    displayName: String?,
    createdAt: Long?,
    updatedAt: Long?,
    installedVersionSignature: String?,
    error: Throwable?,
    directory: File,
    endpoint: String,
    autoUpdate: Boolean,
    searchUpdate: Boolean,
    lastNotifiedVersion: String?,
    enabled: Boolean,
    private var metadata: ExternalBundleMetadata
) : RemotePatchBundle(
    name,
    uid,
    displayName,
    createdAt,
    updatedAt,
    installedVersionSignature,
    error,
    directory,
    endpoint,
    autoUpdate,
    searchUpdate,
    lastNotifiedVersion,
    enabled
) {
    private val api: ExternalBundlesApi by inject()
    private val officialApi: UpmAPI by inject()
    override val supportsHistoricalChangelog: Boolean = true
    private val installedArtifactUrlFile = directory.resolve("installed_artifact_url")
    // Older imports did not record a pending endpoint. Only resume their snapshot
    // when the saved source and channel still match and no install ever succeeded.
    private fun initialSelectionMatches(): Boolean? {
        if (metadata.bundleId <= 0 || hasInstalled() || readInstalledArtifactUrl() != null) return null
        metadata.pendingDiscoveryEndpoint?.let { return it == endpoint }
        if (metadata.resolvedFromLookup || metadata.numericMigration != null || metadata.sourceUrl.isNullOrBlank()) return null
        // Legacy reloads could copy the sidecar version into an empty Room row. An
        // untouched import still has its original timestamps and no installed URL.
        val seededOnReload = createdAt != null && createdAt == updatedAt &&
            installedVersionSignature == metadata.version
        if (!installedVersionSignature.isNullOrBlank() && !seededOnReload) return null
        val selected = registryBundleIconSource(endpoint) ?: return null
        return selected.sourceUrl.trimEnd('/') == metadata.sourceUrl?.trimEnd('/') &&
            selected.prerelease == metadata.isPrerelease
    }

    // A candidate channel shares storage with the currently selected release.
    private var deferSelectionWrite = false
    private data class EndpointMetadata(
        val owner: String?,
        val repo: String?,
        val prerelease: Boolean?,
        val hasExplicitChannel: Boolean,
        val isLatestApiEndpoint: Boolean
    )
    private data class HistorySource(
        val owner: String,
        val repo: String,
        val repoUrl: String?,
        val sourceUrl: String?
    )

    override suspend fun getLatestInfo(generation: String?, refresh: Boolean): ReVancedAsset = withContext(Dispatchers.IO) {
        val registryEndpoint = externalBundlesHost() == ExternalBundlesEndpoints.REGISTRY_HOST
        val selectionMatches = if (registryEndpoint && !deferSelectionWrite) initialSelectionMatches() else null
        if (selectionMatches == false) deferSelectionWrite = true
        val requestedVersion = exactRegistryVersion()
        // An exact legacy tag stays pinned when its endpoint moves to the registry.
        if (requestedVersion != null) {
            val asset = http.request<ReVancedAsset> { url(endpoint) }.getOrThrow()
                .checkRegistryVersion(requestedVersion)
            if (metadata.downloadUrl != asset.downloadUrl || metadata.version != asset.version) {
                metadata = metadata.copy(
                    downloadUrl = safeArtifactUrl(asset.downloadUrl) ?: metadata.downloadUrl,
                    signatureDownloadUrl = asset.signatureDownloadUrl,
                    version = asset.version.ifBlank { metadata.version },
                    fileHash = asset.fileHash,
                    createdAt = asset.createdAt.toString(),
                    description = asset.description.ifBlank { metadata.description }
                )
                if (!deferSelectionWrite) ExternalBundleMetadataStore.write(directory, metadata)
            }
            return@withContext asset
        }
        // Discovery already supplied the selected artifact, including historical releases.
        // A migrated source has no registry ID yet and must resolve its source/channel first.
        // A blocked first download can resume after a restart. A channel change has a
        // different endpoint, and an already installed release follows normal refreshes.
        if (registryEndpoint && metadata.bundleId > 0 && !hasInstalled() &&
            !deferSelectionWrite && (selectionMatches == true ||
                (!refresh && !metadata.resolvedFromLookup && readInstalledArtifactUrl() == null))) {
            return@withContext snapshotToAsset(null)
        }
        val endpointMetadata = parseEndpointMetadata()
        val owner = endpointMetadata.owner?.trim().takeIf { !it.isNullOrBlank() }
            ?: metadata.ownerName?.trim().takeIf { !it.isNullOrBlank() }
            ?: ""
        val repo = endpointMetadata.repo?.trim().takeIf { !it.isNullOrBlank() }
            ?: metadata.repoName?.trim().takeIf { !it.isNullOrBlank() }
            ?: ""
        val prerelease = if (endpointMetadata.hasExplicitChannel) {
            endpointMetadata.prerelease
        } else {
            metadata.isPrerelease ?: endpointMetadata.prerelease
        }
        val trackLatestAcrossChannels = prerelease == null
        // Source and channel identify a moving release. Its old numeric ID is not a fallback.
        if (registryEndpoint) {
            val source = registryBundleIconSource(endpoint, metadata.sourceUrl, owner, repo,
                metadata.isPrerelease, metadata.downloadUrl)
            val latest = if (source != null) {
                api.getLatestBundleForSource(source.sourceUrl, source.prerelease, forceRefresh = refresh)
                    .getOrThrow()
            } else {
                check(metadata.bundleId > 0 && !endpointMetadata.isLatestApiEndpoint)
                api.getBundleById(metadata.bundleId, ExternalBundlesEndpoints.REGISTRY_HOST, refresh).getOrThrow()
            } ?: throw NoAvailableBundleException("No bundle is available for the selected release channel")
            val updated = metadataFromSnapshot(latest, source?.let { it.prerelease == null } ?: trackLatestAcrossChannels)
            if (!deferSelectionWrite) ExternalBundleMetadataStore.write(directory, updated)
            metadata = updated
            return@withContext snapshotToAsset(latest)
        }
        val (endpointAsset, latestFromServices) = coroutineScope {
            val endpointDeferred = async {
                if (externalBundlesHost() != ExternalBundlesEndpoints.REGISTRY_HOST &&
                    endpointMetadata.hasExplicitChannel && endpointMetadata.isLatestApiEndpoint) {
                    withTimeoutOrNull(ExternalBundlesEndpoints.HOST_QUERY_TIMEOUT_MS) {
                        http.request<ReVancedAsset> { url(endpoint) }.getOrNull()
                    }
                } else {
                    null
                }
            }
            val latestDeferred = async {
                findLatestExternalSnapshot(owner, repo, prerelease)
            }
            endpointDeferred.await() to latestDeferred.await()
        }
        if (endpointAsset != null) {
            val latestCreatedAt = latestFromServices?.let { parseInstant(it.createdAt) }
            val endpointCreatedAt = endpointAsset.createdAt.toInstant(TimeZone.UTC)
            if (latestFromServices != null && latestCreatedAt != null && latestCreatedAt > endpointCreatedAt) {
                metadata = metadataFromSnapshot(
                    snapshot = latestFromServices,
                    preserveChannelSelection = trackLatestAcrossChannels
                )
                ExternalBundleMetadataStore.write(directory, metadata)
                return@withContext snapshotToAsset(latestFromServices)
            }

            val endpointHost = externalBundlesHost()
            val matchingServiceSnapshot = latestFromServices
                ?.takeIf {
                    it.version.trim() == endpointAsset.version.trim() &&
                        it.apiHost.equals(endpointHost, ignoreCase = true)
                }
            if (
                matchingServiceSnapshot != null &&
                snapshotArtifactDiffers(endpointAsset, matchingServiceSnapshot)
            ) {
                metadata = metadataFromSnapshot(
                    snapshot = matchingServiceSnapshot,
                    preserveChannelSelection = trackLatestAcrossChannels
                )
                ExternalBundleMetadataStore.write(directory, metadata)
                return@withContext snapshotToAsset(matchingServiceSnapshot)
            }

            metadata = metadata.copy(
                downloadUrl = endpointAsset.downloadUrl,
                signatureDownloadUrl = endpointAsset.signatureDownloadUrl,
                version = endpointAsset.version,
                fileHash = endpointAsset.fileHash ?: matchingServiceSnapshot
                    ?.takeIf { it.downloadUrl?.trim() == endpointAsset.downloadUrl.trim() }?.fileHash,
                createdAt = endpointAsset.createdAt.toString(),
                description = endpointAsset.description.ifBlank { metadata.description },
                ownerName = owner.takeIf { it.isNotBlank() } ?: metadata.ownerName,
                repoName = repo.takeIf { it.isNotBlank() } ?: metadata.repoName,
                isPrerelease = prerelease
            )
            ExternalBundleMetadataStore.write(directory, metadata)
            val endpointFileHash = matchingServiceSnapshot
                ?.takeIf {
                    it.downloadUrl?.trim().orEmpty() == endpointAsset.downloadUrl.trim()
                }
                ?.fileHash
            return@withContext endpointAsset.copy(
                fileHash = endpointAsset.fileHash ?: endpointFileHash
            )
        }
        if (owner.equals("ReVanced", ignoreCase = true) && repo.equals("revanced-patches", ignoreCase = true)) {
            val officialAsset = if (prerelease == null) {
                val latestRelease = officialApi.getPatchesUpdate(prerelease = false).getOrNull()
                val latestPrerelease = officialApi.getPatchesUpdate(prerelease = true).getOrNull()
                pickNewestOfficialAsset(latestRelease, latestPrerelease)
            } else {
                officialApi.getPatchesUpdate(prerelease = prerelease).getOrNull()
            }
            if (officialAsset != null) {
                metadata = metadata.copy(
                    downloadUrl = officialAsset.downloadUrl,
                    signatureDownloadUrl = officialAsset.signatureDownloadUrl,
                    version = officialAsset.version,
                    fileHash = officialAsset.fileHash ?: latestFromServices?.takeIf {
                        it.version.trim() == officialAsset.version.trim() &&
                            it.downloadUrl?.trim() == officialAsset.downloadUrl.trim()
                    }?.fileHash,
                    createdAt = officialAsset.createdAt.toString(),
                    description = officialAsset.description.ifBlank { metadata.description },
                    isPrerelease = prerelease
                )
                ExternalBundleMetadataStore.write(directory, metadata)
                val officialFileHash = latestFromServices
                    ?.takeIf {
                        it.version.trim() == officialAsset.version.trim() &&
                            it.downloadUrl?.trim().orEmpty() == officialAsset.downloadUrl.trim()
                    }
                    ?.fileHash
                return@withContext officialAsset.copy(
                    fileHash = officialAsset.fileHash ?: officialFileHash
                )
            }
        }
        val latest = latestFromServices
            ?: metadata.bundleId.takeIf { it > 0 }?.let {
                api.getBundleById(it, metadata.apiHost ?: externalBundlesHost()).getOrNull()
            }
        if (latest != null) {
            metadata = metadataFromSnapshot(
                snapshot = latest,
                preserveChannelSelection = trackLatestAcrossChannels
            )
            ExternalBundleMetadataStore.write(directory, metadata)
        }
        snapshotToAsset(latest)
    }

    protected override suspend fun download(
        info: ReVancedAsset,
        onProgress: PatchBundleDownloadProgress?,
        beforeDownload: suspend () -> Unit,
        generation: String?,
    ): PatchBundleDownloadResult {
        val result = super.download(info, onProgress, beforeDownload, generation)
        writeInstalledArtifactUrl(info.downloadUrl)
        if (metadata.pendingDiscoveryEndpoint != null || deferSelectionWrite) {
            metadata = metadata.copy(pendingDiscoveryEndpoint = null)
            deferSelectionWrite = false
            // The archive is already published. A failed marker cleanup must not
            // prevent the repository from committing its installed version.
            runCatching { ExternalBundleMetadataStore.write(directory, metadata) }
        }
        return result
    }

    fun artifactDiffers(info: ReVancedAsset, installedSha256: String?): Boolean {
        if (isDiscoveryDowngrade(info)) return false
        val expectedSha256 = artifactSha256(info)
        if (expectedSha256 != null) {
            val installed = installedSha256?.trim()?.lowercase(Locale.US)
            return installed != expectedSha256
        }

        val expectedUrl = info.downloadUrl.trim()
        if (expectedUrl.isBlank()) return false
        return readInstalledArtifactUrl() != expectedUrl
    }

    fun artifactSha256(info: ReVancedAsset): String? =
        normalizeSha256FileHash(info.fileHash)

    fun artifactNotificationIdentity(info: ReVancedAsset): String? =
        artifactSha256(info)?.let { "sha256:$it" }
            ?: info.downloadUrl.trim().takeIf { it.isNotBlank() }?.let { "url:$it" }

    private fun readInstalledArtifactUrl(): String? =
        runCatching { installedArtifactUrlFile.readText().trim() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    private fun writeInstalledArtifactUrl(url: String) {
        val normalized = url.trim()
        if (normalized.isBlank()) return
        runCatching { installedArtifactUrlFile.writeText(normalized) }
    }

    private fun snapshotArtifactDiffers(
        endpointAsset: ReVancedAsset,
        snapshot: ExternalBundleSnapshot
    ): Boolean {
        val endpointHash = endpointAsset.fileHash?.trim().orEmpty()
        val snapshotHash = snapshot.fileHash?.trim().orEmpty()
        if (
            endpointHash.isNotBlank() &&
            snapshotHash.isNotBlank() &&
            endpointHash != snapshotHash
        ) {
            return true
        }

        val snapshotDownloadUrl = snapshot.downloadUrl?.trim().orEmpty()
        return snapshotDownloadUrl.isNotBlank() &&
            endpointAsset.downloadUrl.trim() != snapshotDownloadUrl
    }

    private suspend fun findLatestExternalSnapshot(
        owner: String,
        repo: String,
        prerelease: Boolean?
    ): ExternalBundleSnapshot? {
        val sourceUrl = metadata.sourceUrl ?: runCatching {
            Url(endpoint).parameters["source_url"]
        }.getOrNull()
        if (!sourceUrl.isNullOrBlank()) {
            return api.getLatestBundleForSource(sourceUrl, prerelease).getOrNull()
        }
        if (owner.isBlank() || repo.isBlank()) return null
        return if (prerelease != null) {
            api.getLatestBundle(owner, repo, prerelease).getOrNull()
        } else {
            api.getLatestBundleAny(owner, repo).getOrNull()
                ?: run {
                    val latestRelease = api.getLatestBundle(owner, repo, prerelease = false).getOrNull()
                    val latestPrerelease = api.getLatestBundle(owner, repo, prerelease = true).getOrNull()
                    pickLatestSnapshot(latestRelease, latestPrerelease)
                }
        }
    }

    override suspend fun getHistoricalChangelogEntries(limit: Int) = withContext(Dispatchers.IO) {
        val endpointMetadata = parseEndpointMetadata()
        val historySource = resolveHistorySource(endpointMetadata)
        val prerelease = if (endpointMetadata.hasExplicitChannel) {
            endpointMetadata.prerelease
        } else {
            metadata.isPrerelease ?: endpointMetadata.prerelease
        }
        val history = fetchExternalHistory(
            source = historySource,
            prerelease = prerelease,
            limit = limit
        )
        // Prefer complete release notes without crossing the selected channel.
        // Optional GitHub backfilling must not discard successfully fetched service history.
        val githubHistory = try {
            fetchGitHubChangelogHistory(
                limit,
                prerelease,
                historySource.repoUrl,
                historySource.sourceUrl,
                endpoint,
                metadata.downloadUrl
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (history.isEmpty()) throw error
            emptyList()
        }
        mergePatchBundleChangelogs(history, githubHistory, limit)
    }

    override suspend fun historicalInfoCacheIdentity(): String {
        val endpointMetadata = parseEndpointMetadata()
        val owner = endpointMetadata.owner?.trim().takeIf { !it.isNullOrBlank() }
            ?: metadata.ownerName?.trim().takeIf { !it.isNullOrBlank() }
            ?: ""
        val repo = endpointMetadata.repo?.trim().takeIf { !it.isNullOrBlank() }
            ?: metadata.repoName?.trim().takeIf { !it.isNullOrBlank() }
            ?: ""
        val prerelease = if (endpointMetadata.hasExplicitChannel) {
            endpointMetadata.prerelease
        } else {
            metadata.isPrerelease ?: endpointMetadata.prerelease
        }
        return "$endpoint|history|owner=$owner|repo=$repo|prerelease=$prerelease"
    }

    override fun copy(
        error: Throwable?,
        name: String,
        displayName: String?,
        createdAt: Long?,
        updatedAt: Long?,
        autoUpdate: Boolean,
        searchUpdate: Boolean,
        lastNotifiedVersion: String?,
        enabled: Boolean
    ) = ExternalGraphqlPatchBundle(
        name,
        uid,
        displayName,
        createdAt,
        updatedAt,
        installedVersionSignature,
        error,
        directory,
        endpoint,
        autoUpdate,
        searchUpdate,
        lastNotifiedVersion,
        enabled,
        metadata
    )

    private fun metadataFromSnapshot(
        snapshot: ExternalBundleSnapshot,
        preserveChannelSelection: Boolean
    ) = ExternalBundleMetadata(
        bundleId = snapshot.bundleId,
        downloadUrl = requireNotNull(safeArtifactUrl(snapshot.downloadUrl)) {
            "External bundle metadata did not contain a downloadable artifact URL"
        },
        signatureDownloadUrl = snapshot.signatureDownloadUrl,
        version = snapshot.version.also { require(it.isNotBlank()) { "Missing bundle version" } },
        createdAt = snapshot.createdAt.takeIf(String::isNotBlank),
        description = snapshot.description,
        ownerName = snapshot.ownerName.takeIf { it.isNotBlank() } ?: metadata.ownerName,
        repoName = snapshot.repoName.takeIf { it.isNotBlank() } ?: metadata.repoName,
        isPrerelease = if (preserveChannelSelection) null else snapshot.isPrerelease,
        iconUrl = snapshot.iconUrl ?: metadata.iconUrl,
        ownerAvatarUrl = snapshot.ownerAvatarUrl ?: metadata.ownerAvatarUrl,
        sourceUrl = snapshot.sourceUrl.ifBlank { metadata.sourceUrl },
        apiHost = snapshot.apiHost,
        fileHash = snapshot.fileHash,
        resolvedFromLookup = true
    ).also {
        check(!snapshot.isBundleV3) {
            "This bundle format is not supported"
        }
    }

    private fun snapshotToAsset(snapshot: ExternalBundleSnapshot?): ReVancedAsset {
        val downloadUrl = safeArtifactUrl(snapshot?.downloadUrl)
            ?: safeArtifactUrl(metadata.downloadUrl)
            ?: throw IllegalStateException("External bundle metadata did not contain a downloadable artifact URL")
        val signatureUrl = snapshot?.signatureDownloadUrl ?: metadata.signatureDownloadUrl
        val version = snapshot?.version?.ifBlank { null } ?: metadata.version
        val description = snapshot?.description ?: metadata.description ?: ""
        val createdAtRaw = snapshot?.createdAt ?: metadata.createdAt
        val createdAt = parseCreatedAt(createdAtRaw)

        return ReVancedAsset(
            downloadUrl = downloadUrl,
            createdAt = createdAt,
            signatureDownloadUrl = signatureUrl,
            pageUrl = snapshot?.sourceUrl ?: metadata.sourceUrl,
            description = description,
            version = version,
            fileHash = if (snapshot != null) snapshot.fileHash else metadata.fileHash
        )
    }

    private fun ExternalBundleSnapshot.toChangelogEntry(): PatchBundleChangelogEntry {
        val repoUrl = when {
            ownerName.isNotBlank() && repoName.isNotBlank() ->
                "https://github.com/$ownerName/$repoName"
            else -> inferGitHubRepoUrl(sourceUrl)
        }
        val pageUrl = when {
            !repoUrl.isNullOrBlank() && version.isNotBlank() ->
                "${repoUrl.removeSuffix("/")}/releases/tag/$version"
            sourceUrl.isNotBlank() -> sourceUrl
            else -> null
        }
        return PatchBundleChangelogEntry(
            version = version,
            description = description?.takeIf { it.isNotBlank() } ?: version,
            publishedAtMillis = parseInstant(createdAt)?.toEpochMilliseconds(),
            pageUrl = pageUrl
        )
    }

    private suspend fun resolveHistorySource(endpointMetadata: EndpointMetadata): HistorySource {
        val endpointOwner = endpointMetadata.owner?.trim().takeIf { !it.isNullOrBlank() }
        val endpointRepo = endpointMetadata.repo?.trim().takeIf { !it.isNullOrBlank() }
        val metadataOwner = metadata.ownerName?.trim().takeIf { !it.isNullOrBlank() }
        val metadataRepo = metadata.repoName?.trim().takeIf { !it.isNullOrBlank() }
        val snapshot = metadata.bundleId.takeIf { it > 0 }?.let { bundleId ->
            api.getBundleById(bundleId, externalBundlesHost()).getOrNull()
        }
        val snapshotOwner = snapshot?.ownerName?.trim().takeIf { !it.isNullOrBlank() }
        val snapshotRepo = snapshot?.repoName?.trim().takeIf { !it.isNullOrBlank() }
        val owner = endpointOwner ?: metadataOwner ?: snapshotOwner ?: ""
        val repo = endpointRepo ?: metadataRepo ?: snapshotRepo ?: ""
        val sourceUrl = snapshot?.sourceUrl?.trim()?.takeIf { it.isNotBlank() }
        val repoUrl = when {
            owner.isNotBlank() && repo.isNotBlank() -> "https://github.com/$owner/$repo"
            else -> inferGitHubRepoUrl(sourceUrl, endpoint, metadata.downloadUrl)
        }

        if (snapshot != null && (metadata.ownerName.isNullOrBlank() || metadata.repoName.isNullOrBlank())) {
            metadata = metadata.copy(
                ownerName = snapshotOwner ?: metadata.ownerName,
                repoName = snapshotRepo ?: metadata.repoName
            )
            if (!deferSelectionWrite) ExternalBundleMetadataStore.write(directory, metadata)
        }

        return HistorySource(
            owner = owner,
            repo = repo,
            repoUrl = repoUrl,
            sourceUrl = sourceUrl
        )
    }

    private suspend fun fetchExternalHistory(
        source: HistorySource,
        prerelease: Boolean?,
        limit: Int
    ): List<PatchBundleChangelogEntry> {
        if (source.owner.isBlank() || source.repo.isBlank()) return emptyList()
        return api.getBundleHistory(source.owner, source.repo, prerelease = prerelease, limit = limit, sourceUrl = metadata.sourceUrl)
            .getOrNull()
            .orEmpty()
            .map { snapshot -> snapshot.toChangelogEntry() }
    }

    private fun parseEndpointMetadata(): EndpointMetadata {
        val candidates = listOfNotNull(endpoint, metadata.downloadUrl)
        for (candidate in candidates) {
            val parsed = runCatching { Url(candidate) }.getOrNull() ?: continue
            val segments = parsed.encodedPath.trim('/').split('/').filter { it.isNotBlank() }
            if (parsed.encodedPath.equals(ExternalBundlesEndpoints.V3_BUNDLE_PATH, ignoreCase = true)) {
                val sourceUrl = parsed.parameters["source_url"]
                val source = sourceUrl?.let { runCatching { Url(it) }.getOrNull() }
                val sourceSegments = source?.encodedPath
                    ?.trim('/')
                    ?.split('/')
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                val (hasExplicitChannel, prerelease) = when (parsed.parameters["channel"]?.lowercase()) {
                    "any" -> true to null
                    "stable" -> true to false
                    "prerelease" -> true to true
                    else -> false to null
                }
                return EndpointMetadata(
                    owner = sourceSegments.dropLast(1).joinToString("/").takeIf { it.isNotBlank() },
                    repo = sourceSegments.lastOrNull(),
                    prerelease = prerelease,
                    hasExplicitChannel = hasExplicitChannel,
                    isLatestApiEndpoint = parsed.parameters["version"].equals("latest", ignoreCase = true)
                )
            }
            if (segments.size >= 5 &&
                segments[0].equals("api", ignoreCase = true) &&
                (segments[1].equals("v1", ignoreCase = true) || segments[1].equals("v2", ignoreCase = true)) &&
                segments[2].equals("bundle", ignoreCase = true)
            ) {
                val owner = segments[3]
                val repo = segments[4]
                val (hasExplicitChannel, prerelease) = if (segments[1].equals("v2", ignoreCase = true)) {
                    when (parsed.parameters["channel"]?.lowercase()) {
                        "any" -> true to null
                        "stable" -> true to false
                        "prerelease" -> true to true
                        else -> false to null
                    }
                } else {
                    when (parsed.parameters["prerelease"]?.lowercase()) {
                        "true" -> true to true
                        "false" -> true to false
                        else -> false to null
                    }
                }
                return EndpointMetadata(
                    owner = owner,
                    repo = repo,
                    prerelease = prerelease,
                    hasExplicitChannel = hasExplicitChannel,
                    isLatestApiEndpoint = segments[1].equals("v2", ignoreCase = true) &&
                        segments.getOrNull(5).equals("latest", ignoreCase = true)
                )
            }
        }
        return EndpointMetadata(
            owner = null,
            repo = null,
            prerelease = null,
            hasExplicitChannel = false,
            isLatestApiEndpoint = false
        )
    }

    private fun externalBundlesHost(): String {
        for (candidate in listOfNotNull(endpoint, metadata.downloadUrl)) {
            val host = runCatching { Url(candidate).host }.getOrNull() ?: continue
            if (ExternalBundlesEndpoints.isExternalBundlesHost(host)) return host
        }
        return ExternalBundlesEndpoints.STABLE_HOST
    }

    private fun safeArtifactUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (isExternalBundleApiEndpoint(trimmed)) return null
        return trimmed
    }

    private fun isExternalBundleApiEndpoint(raw: String): Boolean {
        val parsed = runCatching { Url(raw) }.getOrNull() ?: return false
        val host = parsed.host.lowercase()
        val isExternalBundlesHost = ExternalBundlesEndpoints.isExternalBundlesHost(host)
        if (!isExternalBundlesHost) return false
        val pathNoQuery = parsed.encodedPath.substringBefore('?').substringBefore('#')
        return ExternalBundlesEndpoints.isBundleApiPath(pathNoQuery)
    }

    private fun parseCreatedAt(raw: String?): LocalDateTime {
        val trimmed = raw?.trim().orEmpty()
        return runCatching { parseReleaseTimestamp(trimmed) }
            .getOrElse { Clock.System.now().toLocalDateTime(TimeZone.UTC) }
    }

    private fun pickLatestSnapshot(
        release: ExternalBundleSnapshot?,
        prerelease: ExternalBundleSnapshot?
    ): ExternalBundleSnapshot? {
        if (release == null) return prerelease
        if (prerelease == null) return release

        val releaseInstant = snapshotInstant(release)
        val prereleaseInstant = snapshotInstant(prerelease)
        if (releaseInstant == null && prereleaseInstant == null) return prerelease
        if (releaseInstant == null) return prerelease
        if (prereleaseInstant == null) return release
        return if (prereleaseInstant > releaseInstant) prerelease else release
    }

    private fun snapshotInstant(snapshot: ExternalBundleSnapshot): Instant? =
        parseInstant(snapshot.repoPushedAt)
            ?: parseInstant(snapshot.lastRefreshedAt)
            ?: parseInstant(snapshot.createdAt)

    private fun parseInstant(raw: String?): Instant? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching { Instant.parse(trimmed) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(trimmed).toInstant(TimeZone.UTC) }.getOrNull()
    }

    private fun pickNewestOfficialAsset(
        release: ReVancedAsset?,
        prerelease: ReVancedAsset?
    ): ReVancedAsset? {
        if (release == null) return prerelease
        if (prerelease == null) return release
        return if (prerelease.createdAt > release.createdAt) prerelease else release
    }
}

private data class CachedChangelog(val asset: ReVancedAsset, val timestamp: Long, val generation: String?)
private data class CachedChangelogHistory(
    val entries: List<PatchBundleChangelogEntry>,
    val timestamp: Long,
    val generation: String?
)
