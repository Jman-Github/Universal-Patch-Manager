package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.domain.manager.GitLabCredentialReadException
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.repository.BundleChangelogStore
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
import app.universal.patch.manager.network.utils.transform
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
    val hasReleaseBody: Boolean = false,
    val provisional: Boolean = false,
    val discoveryOrigin: DiscoveryChangelogOrigin? = null
) {
    internal fun matchesSource(source: RemotePatchBundle): Boolean {
        if (source !is ExternalGraphqlPatchBundle) return true
        val origin = discoveryOrigin ?: return false
        if (source.hasAmbiguousPublisher()) return false
        val current = source.changelogOrigin()
        // Partial names can resolve a summary, but cannot authorize a GitHub body.
        if (hasReleaseBody && (!origin.hasNames || origin.forge != "github.com" ||
                !current.hasNames || current.forge != origin.forge)) return false
        return origin.matches(current)
    }
}

// Numeric sidecars may identify the forge before they identify both repository names.
// Keep the original evidence on warm reads, including when a later lookup fills in gaps.
data class DiscoveryChangelogOrigin(
    val owner: String,
    val repo: String,
    val prerelease: Boolean?,
    val forge: String?,
    val pendingPath: String? = null,
    val registrySource: String? = null
) {
    val hasNames get() = owner.isNotBlank() && repo.isNotBlank()

    val repositoryKey get() = repo.discoveryRepositoryKey()

    // Fold only validated GitHub components. Keep registry requests and other forges literal.
    private val githubNames get() = forge == "github.com" &&
        (owner.isBlank() || owner.matches(Regex("[A-Za-z0-9-]+"))) &&
        (repo.isBlank() || repo.discoveryRepositoryName()?.endsWith(".git", ignoreCase = true) == false)
    val ownerKey get() = if (githubNames) owner.lowercase() else owner
    val repoKey get() = if (githubNames) repositoryKey.lowercase() else repositoryKey

    private fun acceptsPath(other: DiscoveryChangelogOrigin): Boolean = when {
        pendingPath == null -> true
        other.hasNames -> pendingPath == "${other.ownerKey}/${other.repoKey}"
        else -> pendingPath == other.pendingPath
    }

    fun matches(other: DiscoveryChangelogOrigin): Boolean {
        val github = githubNames && other.githubNames
        return acceptsPath(other) && other.acceptsPath(this) &&
            (forge == null || other.forge == null || forge == other.forge) &&
            registrySource == other.registrySource &&
            (owner.isBlank() || other.owner.isBlank() || owner.equals(other.owner, ignoreCase = github)) &&
            (repo.isBlank() || other.repo.isBlank() || repositoryKey.equals(other.repositoryKey, ignoreCase = github)) &&
            prerelease == other.prerelease
    }
}

// Only a single clone suffix on a valid repository component identifies an alias.
private fun String.discoveryRepositoryName(): String? = removeSuffix(".git").takeIf {
    it.matches(Regex("[A-Za-z0-9_.-]+")) && it != "." && it != ".." && !it.endsWith(".git")
}

private fun String.discoveryRepositoryKey(): String = discoveryRepositoryName() ?: this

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
    protected var discoveryOwner = ExternalBundleMetadataStore.owner(directory)
    internal fun ownsDiscoveryMetadata() = discoveryOwner === ExternalBundleMetadataStore.owner(directory)

    protected val http: HttpService by inject()
    internal val bundleHttp: BundleHttp by inject()
    open val supportsHistoricalChangelog: Boolean = false

    protected abstract suspend fun getLatestInfo(generation: String?, refresh: Boolean): ReVancedAsset

    // A repeated selector identifies neither a release nor a history stream.
    protected val ambiguousRegistrySelection = registryBundleQuery(endpoint)?.ambiguous == true

    protected fun exactRegistryVersion(): String? {
        // The manifest pins the same tag before and after the Discovery sidecar is written.
        // A unique tag still binds the response when other parameters prevent migration.
        discoveryManifestEndpoint(endpoint)?.version?.takeUnless { it.equals("latest", true) }?.let { return it }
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
                publishDownload(tempFile, info)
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

    internal fun legacyPin(legacyEndpoint: String, settings: RepositoryBundleSettings) = JsonPatchBundle(
        name, uid, displayName, createdAt, updatedAt, installedVersionSignature, error,
        directory, legacyEndpoint, autoUpdate, searchUpdate, lastNotifiedVersion, enabled,
        settings.usePrereleases, settings.useLatest, settings.useSpecificVersion, settings.selectedVersion
    )

    protected val installedArtifactUrlFile = directory.resolve("installed_artifact_url")
    private data class StagedDownload(val file: File, val url: String?, val gitLabRelease: String?)
    private var stagedDownload: StagedDownload? = null
    internal val stagedReleaseFile: File get() = checkNotNull(stagedDownload).file
    protected var stagingSelection = false

    // Never attach staging state to a live source shared with other callers.
    internal var importBaseline: RemotePatchBundle? = null
        private set
    private var importSettings: RepositoryBundleSettings? = null
    private var importMetadata: ExternalBundleMetadata? = null
    // A legacy GraphQL source can be pinned at its legacy endpoint or at the proven registry target.
    internal val pinsDiscoveryBundle: Boolean
        get() = this is JsonPatchBundle && useSpecificVersion &&
            (importBaseline is ExternalGraphqlPatchBundle ||
                (importBaseline is JsonPatchBundle && importMetadata != null))
    internal val movesDiscoveryEndpoint: Boolean
        get() = this is JsonPatchBundle && useSpecificVersion && importBaseline?.endpoint != endpoint
    internal val reversingMigration: Boolean
        get() = this is JsonPatchBundle && useSpecificVersion &&
            importBaseline?.let { it.endpoint != endpoint && legacyDiscoveryEndpoint(endpoint) != null &&
                registryBundleQuery(it.endpoint) != null } == true

    internal fun stageImportedSelection(active: RemotePatchBundle): RemotePatchBundle = copy().also { candidate ->
        candidate.importBaseline = active
        candidate.importSettings = (active as? JsonPatchBundle)?.repositorySettings
            ?: RepositoryBundleSettingsStore.read(directory)
        val retained = ExternalBundleMetadataStore.read(directory)
        val retainedJson = active is JsonPatchBundle && retained != null
        if (candidate is JsonPatchBundle) {
            val pinnedImport = candidate.useSpecificVersion && candidate.selectedVersion != null &&
                (active is ExternalGraphqlPatchBundle || candidate.reversingMigration)
            if (retainedJson || pinnedImport) {
                // Verify the saved publisher and handoff before downloading, then again under the file locks.
                candidate.importMetadata = retained
                if (active is ExternalGraphqlPatchBundle || (retainedJson && candidate.useSpecificVersion)) {
                    check(candidate.importMetadata != null)
                }
                candidate.validateSelection(candidate.repositorySettings)
            }
        }
        when (candidate) {
            is ExternalGraphqlPatchBundle -> candidate.stageReleaseSelection(endpoint)
            is JsonPatchBundle -> candidate.stagingSelection = true
            else -> error("Unexpected imported release source")
        }
    }

    protected open fun publishDownload(file: File, info: ReVancedAsset) {
        val release = (this as? JsonPatchBundle)?.gitLabReleaseRecord(info)
        if (stagingSelection) {
            check(stagedDownload == null)
            val trackUrl = this is ExternalGraphqlPatchBundle || pinsDiscoveryBundle || reversingMigration
            stagedDownload = StagedDownload(file, info.downloadUrl.takeIf { trackUrl }, release)
        } else publishBundle(file, release)
    }

    protected open fun validateSelection(settings: RepositoryBundleSettings) {
        check(this is JsonPatchBundle && repositorySettings == settings)
        val active = importBaseline
        val store = ExternalBundleMetadataStore
        val saved = store.read(directory)
        val pinned = useSpecificVersion && selectedVersion != null
        val migratedMarker = reversingMigration && saved == null && active != null &&
            store.matchesMigration(directory, uid, endpoint, active.endpoint)
        val proven = active != null &&
            (store.retainsLegacySelection(directory, uid, active.endpoint, saved) || migratedMarker)
        val discoveryPin = pinned && (active is ExternalGraphqlPatchBundle || reversingMigration ||
            (active is JsonPatchBundle && (proven || importMetadata != null)))
        if (discoveryPin) {
            check(active != null && active.ownsDiscoveryMetadata() && proven &&
                store.sameSelection(importMetadata, saved))
            check((importMetadata != null || migratedMarker) && (saved != null || migratedMarker))
            if (endpoint != active.endpoint) {
                check(store.matchesMigration(directory, uid, active.endpoint, endpoint) ||
                    store.matchesMigration(directory, uid, endpoint, active.endpoint))
            }
        } else check(saved == null)
    }

    protected open fun publishSelectionMetadata(previous: ExternalBundleMetadata?) {
        // Keep ownership until Room decides. Rollback can still restore the original sidecar.
        val active = importBaseline ?: return
        val retained = isVersionPinned && (this as? JsonPatchBundle)?.selectedVersion != null &&
            importMetadata != null
        if (reversingMigration) {
            Files.delete(directory.resolve(ExternalBundleMetadataStore.FILE_NAME).toPath())
            ExternalBundleMetadataStore.read(directory)
        } else if (active.endpoint != endpoint && active !is ExternalGraphqlPatchBundle && !retained) {
            ExternalBundleMetadataStore.writeMigration(directory, null, uid, active.endpoint, endpoint)
        }
    }

    internal fun discardReleaseSelection() {
        val file = stagedDownload?.file ?: return
        stagedDownload = null
        runCatching { file.setWritable(true, true) }
        runCatching { file.delete() }
    }

    protected fun requireDiscoveryOwner() {
        if (!ownsDiscoveryMetadata()) throw IOException("Discovery endpoint changed during lookup")
    }

    internal suspend fun commitReleaseSelection(
        settings: RepositoryBundleSettings,
        rolledBack: suspend () -> Boolean,
        onDurableChange: () -> Unit,
        onUnresolved: (suspend () -> Unit) -> Unit = {},
        withChangelogLock: suspend (block: suspend () -> Unit) -> Unit = { block -> block() },
        transaction: suspend (publish: () -> Unit) -> Unit
    ) {
        var reversedHistory: Pair<String, String>? = null
        if (reversingMigration) {
            reversedHistory = try {
                importBaseline?.changelogHistoryIdentity()?.let { previous ->
                    this.changelogHistoryIdentity().let { current -> previous to current }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        var published: SelectionBackup? = null
        try {
            transaction { published = publishSelection(settings) }
            published?.resolve(false, reversedHistory, withChangelogLock)
        } catch (failure: Throwable) {
            published?.let { backup ->
                // A failed read is not evidence of rollback. Retry once, then keep both
                // versions until the repository can read the durable row again.
                val decision = runCatching { rolledBack() }.recoverCatching { rolledBack() }
                runCatching {
                    val readFailure = decision.exceptionOrNull()
                    if (readFailure == null) {
                        val reverted = decision.getOrThrow()
                        if (!reverted) onDurableChange()
                        backup.resolve(reverted, reversedHistory, withChangelogLock)
                    } else {
                        onUnresolved { backup.resolve(rolledBack(), reversedHistory, withChangelogLock) }
                        failure.addSuppressed(readFailure)
                    }
                }.onFailure(failure::addSuppressed)
            }
            throw failure
        } finally {
            discardReleaseSelection()
        }
    }

    private fun <T> withSelectionLocks(block: () -> T): T = synchronized(ExternalBundleMetadataStore) {
        synchronized(RepositoryBundleSettingsStore) { withPublicationLock(block) }
    }

    // Only these files participate in a selection publication. History changes after Room commits.
    private inner class SelectionBackup {
        private val store = ExternalBundleMetadataStore
        private val metadataFile = directory.resolve(ExternalBundleMetadataStore.FILE_NAME)
        private val sidecars = listOf(
            metadataFile, directory.resolve(RepositoryBundleSettingsStore.FILE_NAME),
            installedArtifactUrlFile, installedRepositoryKey, installedGitLabReleaseFile, signingPin
        )
        private fun snapshot() = sidecars.associateWith { it.takeIf(File::isFile)?.readBytes() }
        private val previous = snapshot()
        private val previousMetadata = store.read(directory)
        private val reversalProven = reversingMigration && importBaseline?.let { active ->
            store.matchesMigration(directory, uid, endpoint, active.endpoint)
        } == true
        // Unresolved backups must not age out with abandoned download staging files.
        private val archive = if (patchesFile.isFile) File.createTempFile("selection-", ".bak", directory) else null
        private var replaced = false
        private var published: Map<File, ByteArray?>? = null
        private var publishedMetadata: ExternalBundleMetadata? = null
        private var archiveKey: Any? = null

        private fun currentArchiveKey() = Files.readAttributes(
            patchesFile.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
        ).fileKey() ?: checkNotNull(patchesFile.sha256OrNull())

        fun publish(settings: RepositoryBundleSettings, download: StagedDownload) {
            archive?.let { backup ->
                patchesFile.inputStream().use { input -> backup.outputStream().use { input.copyTo(it) } }
                if (!patchesFile.canWrite() && !backup.setReadOnly()) throw IOException("Could not protect archive backup")
            }
            RepositoryBundleSettingsStore.withSelection(directory, settings) {
                publishSelectionMetadata(previousMetadata)
                try {
                    publishBundle(download.file, download.gitLabRelease)
                } finally {
                    // Pinning can fail after the atomic archive move.
                    replaced = !download.file.exists()
                }
                download.url?.let { installedArtifactUrlFile.writeText(it.trim()) }
            }
            archiveKey = currentArchiveKey()
            publishedMetadata = store.read(directory)
            published = snapshot()
        }

        suspend fun resolve(
            rolledBack: Boolean,
            reversedHistory: Pair<String, String>? = null,
            withChangelogLock: suspend (block: suspend () -> Unit) -> Unit = { block -> block() }
        ) {
            if (rolledBack) rollback()
            else if (reversingMigration) withContext(kotlinx.coroutines.NonCancellable) {
                withChangelogLock {
                    synchronized(store) {
                        // Retire old registry writers only after the legacy pin is durable.
                        if (ownsDiscoveryMetadata() && !metadataFile.exists()) {
                            if (reversalProven && reversedHistory != null) {
                                runCatching {
                                    BundleChangelogStore(directory).handOffDiscoveryHistory(
                                        reversedHistory.first, reversedHistory.second
                                    )
                                }
                            }
                            store.clear(directory)
                            discoveryOwner = store.owner(directory)
                        }
                    }
                }
            }
            close()
        }

        fun rollback() = withSelectionLocks {
            if (!ownsDiscoveryMetadata()) return@withSelectionLocks
            val expected = published
            if (expected != null && (!patchesFile.isFile || currentArchiveKey() != archiveKey)) return@withSelectionLocks
            if (replaced) restore(patchesFile, archive)
            previous.forEach { (file, bytes) ->
                if (file.isDirectory) return@forEach
                val current = file.takeIf(File::isFile)?.readBytes()
                if (current.contentEquals(bytes)) return@forEach
                if (expected != null && !current.contentEquals(expected[file])) {
                    // Preserve an icon refresh without retaining the rejected channel.
                    if (file != metadataFile || publishedMetadata == null) return@forEach
                    val latest = store.read(directory)
                    if (!store.sameSelection(latest, publishedMetadata)) return@forEach
                    if (previousMetadata != null) {
                        store.write(directory, store.mergeIcons(previousMetadata, publishedMetadata, latest))
                        return@forEach
                    }
                    // The first sidecar has no prior selection to receive the icons.
                    // Restore its original bytes or absence like any other owned file.
                }
                val temporary = bytes?.let { stagingFile() }
                try {
                    if (bytes != null) checkNotNull(temporary).writeBytes(bytes)
                    restore(file, temporary)
                } finally {
                    temporary?.delete()
                }
            }
            store.read(directory) // Refresh the migration index from the restored bytes.
            Unit
        }

        private fun restore(file: File, backup: File?) {
            // Windows forbids replacing a read-only destination, even with an atomic move.
            val unlocked = File.separatorChar == '\\' && file == patchesFile && file.setWritable(true, true)
            try {
                if (backup == null) Files.deleteIfExists(file.toPath())
                else Files.move(backup.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (failure: Throwable) {
                if (unlocked) file.setReadOnly()
                throw failure
            }
        }

        fun close() {
            archive?.let { runCatching { it.setWritable(true, true); it.delete() } }
        }
    }

    private fun publishSelection(settings: RepositoryBundleSettings): SelectionBackup = withSelectionLocks {
        requireDiscoveryOwner()
        importBaseline?.let { active ->
            check(active.ownsDiscoveryMetadata() && RepositoryBundleSettingsStore.read(directory) == importSettings)
        }
        validateSelection(settings)
        val backup = SelectionBackup()
        try {
            backup.publish(settings, checkNotNull(stagedDownload))
            backup
        } catch (failure: Throwable) {
            runCatching { backup.rollback() }.onFailure(failure::addSuppressed)
            backup.close()
            throw failure
        }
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

    suspend fun fetchLatestReleaseInfo(refresh: Boolean = false): ReVancedAsset =
        readLatestRelease(refresh, forChangelog = false).asset

    // The download cache is shared across instances, including before a numeric source
    // resolves. Keep the notes tied to the identity that actually supplied the asset.
    internal suspend fun fetchLatestChangelogAsset(): PatchBundleChangelogResult {
        if (this is ExternalGraphqlPatchBundle) resolveNumericForge()
        return readLatestRelease(refresh = false, forChangelog = true)
    }

    private suspend fun readLatestRelease(refresh: Boolean, forChangelog: Boolean): PatchBundleChangelogResult {
        val key = "$uid|${latestInfoCacheIdentity()}"
        val generation = releaseCredentialGeneration()
        val now = System.currentTimeMillis()
        val request = Any()
        val discovery = this as? ExternalGraphqlPatchBundle
        val unresolved = discovery?.mayResolveHistoryIdentity() == true
        val origin = discovery?.changelogOrigin()
        val cached = synchronized(changelogCache) {
            changelogCache[key]?.takeIf {
                !refresh && it.generation == generation && now - it.timestamp in 0..CHANGELOG_CACHE_TTL &&
                    (origin == null || it.discoveryOrigin?.matches(origin) == true)
            } ?: run {
                pendingChangelogs.getOrPut(key) { mutableListOf() }.add(request)
                null
            }
        }
        if (cached != null) {
            checkReleaseCredential(generation)
            // An incomplete reader cannot weaken the evidence held by the publisher.
            val provisional = cached.provisional || (forChangelog && unresolved)
            return PatchBundleChangelogResult(
                cached.asset,
                provisional = provisional,
                discoveryOrigin = cached.discoveryOrigin
            )
        }

        // A definitive answer supersedes older in-flight reads, even when the
        // channel is empty. A failed or cancelled request supersedes nothing.
        suspend fun publish(
            asset: ReVancedAsset?, discoveryOrigin: DiscoveryChangelogOrigin? = null, provisional: Boolean = false
        ) {
            checkReleaseCredential(generation)
            synchronized(changelogCache) {
                val pending = pendingChangelogs[key] ?: return
                val position = pending.indexOf(request)
                if (position < 0) return
                pending.subList(0, position + 1).clear()
                if (asset == null) changelogCache.remove(key)
                else changelogCache[key] = CachedChangelog(asset, now, generation, discoveryOrigin, provisional)
                publishedReleases[key] = PublishedRelease(asset, generation, now)
            }
        }
        try {
            val result = try {
                discovery?.latestDiscoveryRelease(refresh) ?: PatchBundleChangelogResult(getLatestInfo(generation, refresh))
            } catch (empty: NoAvailableBundleException) {
                publish(null)
                throw empty
            }
            publish(result.asset, result.discoveryOrigin, result.provisional)
            return result
        } finally {
            synchronized(changelogCache) {
                pendingChangelogs[key]?.let { pending ->
                    pending.remove(request)
                    if (pending.isEmpty()) pendingChangelogs.remove(key)
                }
            }
        }
    }

    // Downloads return the asset without the changelog result. Only the exact published
    // asset can vouch for a same-tag replacement after a slow download or a cache swap.
    internal suspend fun cachedDiscoveryChangelog(asset: ReVancedAsset): PatchBundleChangelogResult? {
        val key = "$uid|${latestInfoCacheIdentity()}"
        val cached = synchronized(changelogCache) { changelogCache[key] }
        if (cached == null || cached.asset !== asset) return null
        if (this is ExternalGraphqlPatchBundle && cached.discoveryOrigin?.matches(changelogOrigin()) != true) return null
        return PatchBundleChangelogResult(asset, provisional = cached.provisional, discoveryOrigin = cached.discoveryOrigin)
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

    // A backup can keep anonymous notes even after its temporary download link expires.
    // Reading them must not renew the link or cache a redacted asset for installation.
    internal fun restoredChangelogPin(): ReVancedAsset? {
        if (this !is JsonPatchBundle || !useSpecificVersion) return null
        return selectedVersion?.takeIf { pin ->
            pin.downloadUrl.isBlank() && pin.gitLabAssetKey != null &&
                pin.gitLabNotesGeneration == "" && pin.description.isNotBlank()
        }
    }

    suspend fun fetchLatestChangelog(forAvailableUpdate: Boolean = false): PatchBundleChangelogResult {
        if (!forAvailableUpdate) restoredChangelogPin()?.let { return PatchBundleChangelogResult(it) }
        // Update discovery ignores an install pin. Show the notes for the release being
        // advertised; an empty version pin must not prevent reading a channel's notes.
        val fallback = if (this !is ExternalGraphqlPatchBundle &&
            (forAvailableUpdate || (this is JsonPatchBundle && useSpecificVersion && selectedVersion == null))
        ) {
            PatchBundleChangelogResult(fetchAvailableUpdateInfo())
        } else fetchLatestChangelogAsset()
        val asset = fallback.asset
        if (this is GitHubPullRequestBundle) return fallback
        val discoveryOrigin = (this as? ExternalGraphqlPatchBundle)?.changelogOrigin()
        val discoveryRepo = if (this is ExternalGraphqlPatchBundle && discoveryOrigin != null) {
            if (fallback.discoveryOrigin?.matches(discoveryOrigin) != true) return fetchLatestChangelogAsset()
            discoveryChangelogRepository(discoveryOrigin)
        } else null
        val release = try {
            if (isGitLabChangelog(asset)) {
                val repo = publicGitHubRepository(asset) ?: return fallback
                val tag = URLEncoder.encode(asset.version, StandardCharsets.UTF_8.name()).replace("+", "%20")
                http.request<GitHubRelease> { url("${gitHubReleasesUrl(repo)}/tags/$tag") }
                    .getOrNull()?.takeIf { it.tagName == asset.version && !it.draft }
            } else {
                val repo = if (this is ExternalGraphqlPatchBundle) {
                    discoveryRepo
                } else {
                    inferGitHubRepoUrl(asset.pageUrl, asset.downloadUrl, endpoint)
                } ?: return fallback
                val releaseApi: UpmAPI by inject()
                releaseApi.getRepositoryReleaseByTag(repo, asset.version).getOrNull()
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return fallback
        val channel = if (this is JsonPatchBundle) {
            // Only an explicit Discovery selector constrains a JSON manifest's tag lookup.
            when (registryHistoryChannel(endpoint)) {
                RepositoryBundleReleaseChannel.RELEASE -> false
                RepositoryBundleReleaseChannel.PRERELEASE -> true
                RepositoryBundleReleaseChannel.LATEST, null -> null
            }
        } else discoveryOrigin?.prerelease
        if (channel != null && release.prerelease != channel) return fallback
        val body = release.body?.takeIf { it.isNotBlank() } ?: return fallback
        // A catalog manifest may only have a publisher root after stripping a mirror.
        // Record the verified tag now. Old root-only rows still cannot prove their origin.
        val publisher = if (this is JsonPatchBundle) {
            registryJsonPublisher(endpoint)?.sourceUrl?.let(::registryGitHubKey)
        } else null
        if ((discoveryOrigin != null || publisher != null) &&
            (release.draft || release.tagName != asset.version)
        ) return fallback
        val page = when {
            publisher != null ->
                checkedGitHubReleasePage(gitHubReleasePage(publisher, asset.version), asset.version) ?: return fallback
            fallback.provisional && discoveryRepo != null -> gitHubReleasePage(discoveryRepo, release.tagName)
            else -> asset.pageUrl
        }
        val result = PatchBundleChangelogResult(
            asset.copy(description = body, pageUrl = page), hasReleaseBody = true, discoveryOrigin = discoveryOrigin
        )
        // A forced refresh can replace the numeric publisher while the tag request is in flight.
        return if (result.matchesSource(this)) result else fetchLatestChangelogAsset()
    }

    suspend fun fetchHistoricalChangelogEntries(
        limit: Int = DEFAULT_CHANGELOG_HISTORY_LIMIT
    ): List<PatchBundleChangelogEntry> = fetchScopedHistory(limit)?.entries.orEmpty()

    internal data class FetchedHistory(val identity: String, val entries: List<PatchBundleChangelogEntry>)

    internal suspend fun fetchScopedHistory(limit: Int): FetchedHistory? {
        val generation = releaseCredentialGeneration()
        val identity = historicalInfoCacheIdentity()
        val key = "$uid|$limit|$identity"
        val now = System.currentTimeMillis()
        val cached = changelogHistoryCacheMutex.withLock {
            changelogHistoryCache[key]?.takeIf { it.generation == generation && now - it.timestamp <= CHANGELOG_CACHE_TTL }
        }
        val fetched = when {
            cached != null -> FetchedHistory(identity, cached.entries)
            this is ExternalGraphqlPatchBundle -> getDiscoveryHistory(limit) ?: return null
            else -> FetchedHistory(identity, getHistoricalChangelogEntries(limit))
        }
        // A numeric lookup may have resolved the source. Never cache its rows under
        // the provisional key, or relabel a late response after a forced refresh.
        val current = historicalInfoCacheIdentity()
        checkReleaseCredential(generation)
        if (this is ExternalGraphqlPatchBundle && (mayResolveHistoryIdentity() || fetched.identity != current)) return null
        if (cached == null && fetched.identity == identity && identity == current) {
            changelogHistoryCacheMutex.withLock {
                changelogHistoryCache[key] = CachedChangelogHistory(fetched.entries, now, generation)
            }
            if (this is ExternalGraphqlPatchBundle && fetched.identity != historicalInfoCacheIdentity()) return null
        }
        return fetched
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

    protected fun inferGitHubRepoUrl(vararg candidates: String?): String? {
        // A catalog manifest can open without a Discovery sidecar. Its explicit publisher
        // still owns the notes, even when both asset links point to a GitHub mirror.
        if (this is JsonPatchBundle) {
            discoveryManifestEndpoint(endpoint)?.let { publisher ->
                // A numeric ID has no publisher until Discovery resolves it.
                return publisher.sourceUrl?.let(::registryGitHubKey)
            }
            val url = endpoint.toHttpUrlOrNull()
            if (url != null && ExternalBundlesEndpoints.isExternalBundlesHost(url.host) &&
                url.encodedPath.trimEnd('/').isDiscoveryV3Path()
            ) {
                return url.queryParameterValues("source_url").singleOrNull()?.trim()?.let(::registryGitHubKey)
            }
        }
        return candidates.firstNotNullOfOrNull(::parseGitHubRepoUrl)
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

        requireBundleDex(file, "Downloaded patch bundle")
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
        check(!ambiguousRegistrySelection) { "Ambiguous registry bundle selection" }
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
            val publisher = registryJsonPublisher(endpoint)
            if (publisher != null && publisher.isForeignGitHubPage(asset.pageUrl)) {
                // Keep the registry description, not the mirror link, even if tag lookup fails.
                return asset.copy(pageUrl = publisher.sourceUrl)
            }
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

    // Use the catalog selector both before and after migration, even without a settings file.
    private val historyChannel: RepositoryBundleReleaseChannel by lazy {
        registryHistoryChannel(endpoint) ?: releaseChannel
    }

    override suspend fun getHistoricalChangelogEntries(limit: Int) = withContext(Dispatchers.IO) {
        if (ambiguousRegistrySelection) return@withContext emptyList()
        val latest = runCatching { fetchLatestReleaseInfo() }.getOrNull()
        val prerelease = when (historyChannel) {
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
        "$endpoint|history|channel=${historyChannel.name}"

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
    ).also { it.discoveryOwner = discoveryOwner }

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
    ).also { it.discoveryOwner = discoveryOwner }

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

private fun registryHistoryChannel(endpoint: String): RepositoryBundleReleaseChannel? {
    val query = registryBundleQuery(endpoint)
    if (query == null) {
        val legacy = discoveryManifestEndpoint(endpoint) ?: return null
        if (!legacy.hasChannel || legacy.sourceUrl?.let(::registryGitHubKey) == null) return null
        return when (legacy.prerelease) {
            true -> RepositoryBundleReleaseChannel.PRERELEASE
            false -> RepositoryBundleReleaseChannel.RELEASE
            null -> RepositoryBundleReleaseChannel.LATEST
        }
    }
    // The channel binds history even without a version. Repeated selectors never do.
    val url = java.net.URI(endpoint.trim())
    if (!url.scheme.equals("https", true) || (url.port != -1 && url.port != 443) ||
        url.userInfo != null || !url.rawPath.trimEnd('/').isDiscoveryV3Path() ||
        query.ambiguous || query["source_url"]?.trim()?.let(::registryGitHubKey) == null
    ) return null
    return when (query["channel"]?.trim()?.lowercase()) {
        "stable", "release" -> RepositoryBundleReleaseChannel.RELEASE
        "prerelease", "dev" -> RepositoryBundleReleaseChannel.PRERELEASE
        "any", "latest" -> RepositoryBundleReleaseChannel.LATEST
        else -> null
    }
}

// The sidecar is the commit point. Until the first Discovery write, the same file can
// still serve the JSON reader if metadata publication fails or the process stops.
internal fun ExternalBundleMetadata.hydratedJsonHistory(
    endpoint: String, previous: String, identity: String, entries: List<PatchBundleChangelogEntry>
): List<PatchBundleChangelogEntry> {
    val channel = registryHistoryChannel(endpoint) ?: return emptyList()
    if (previous != "$endpoint|history|channel=${channel.name}") return emptyList()
    val selected = registryBundleIconSource(endpoint) ?: return emptyList()
    val publisher = registryGitHubKey(selected.sourceUrl) ?: return emptyList()
    if (sourceUrl?.let(::registryGitHubKey) != publisher || isPrerelease != selected.prerelease) return emptyList()
    val path = java.net.URI(selected.sourceUrl).rawPath.trim('/')
    val owner = path.substringBefore('/')
    val repo = path.substringAfter('/')
    val origin = DiscoveryChangelogOrigin(owner, repo, selected.prerelease, "github.com")
    if (!origin.matches(origin.copy(owner = ownerName.orEmpty(), repo = repoName.orEmpty()))) return emptyList()
    if (identity != historyIdentity(endpoint, origin, named = true, verified = false) &&
        identity != historyIdentity(endpoint, origin, named = true, verified = true)
    ) return emptyList()
    return entries.verifiedGitHubHistory(publisher)
}

internal fun migratedJsonHistory(
    previous: String, entries: List<PatchBundleChangelogEntry>
): Pair<String, List<PatchBundleChangelogEntry>>? {
    val endpoint = previous.substringBeforeLast("|history|channel=", missingDelimiterValue = "")
    val legacy = legacyDiscoveryEndpoint(endpoint) ?: return null
    // JSON readers use the named GitHub path. Only matching release pages can cross
    // to that exact target. Numeric IDs still need a sidecar to identify the forge.
    if (legacy.bundleId != null) return null
    val target = discoveryRegistryMigration(legacy) ?: return null
    val channel = registryHistoryChannel(endpoint) ?: return null
    if (registryHistoryChannel(target.endpoint) != channel) return null
    val suffix = "|history|channel=${channel.name}"
    if (previous != endpoint + suffix) return null
    val publisher = registryGitHubKey(target.sourceUrl) ?: return null
    return target.endpoint + suffix to entries.verifiedGitHubHistory(publisher)
}

private fun List<PatchBundleChangelogEntry>.verifiedGitHubHistory(publisher: String): List<PatchBundleChangelogEntry> {
    return filter { entry ->
        val page = checkedGitHubReleasePage(entry.pageUrl, entry.version)
        entry.gitLabNotesPublic == null && page != null &&
            registryGitHubKey(page.substringBefore("/releases/tag/")) == publisher
    }
}

// Named v1/v2 paths get a default GitHub URL from the parser, not an explicit forge.
internal val LegacyDiscoveryEndpoint.requiresMigrationMarker: Boolean
    get() = bundleId != null || repositoryPath != null

private fun gitHubRepositoryUrl(owner: String, repo: String): String? {
    val name = repo.discoveryRepositoryName() ?: return null
    if (!owner.matches(Regex("[A-Za-z0-9-]+"))) return null
    return "https://github.com/$owner/$name"
}

// Match the registry's scheme, case and clone aliases only for a single GitHub repository.
// Nested paths and ambiguous clone suffixes must not select a different repository.
private fun registryGitHubKey(url: String): String? {
    val match = Regex("(?i:https?://github\\.com)/([A-Za-z0-9-]+)/([^/]+)/?").matchEntire(url) ?: return null
    val (owner, repo) = match.destructured
    val name = repo.discoveryRepositoryName() ?: return null
    if (name.endsWith(".git", ignoreCase = true)) return null
    return "https://github.com/$owner/$name".lowercase()
}

// Legacy JSON history keys name the manifest and channel, not the repository
// used for a release lookup. A GitHub download mirror could supply those rows.
// A catalog with an unresolved ID must reject every GitHub page. Ordinary
// manifests have no catalog scope and can still infer a repository from assets.
internal class RegistryJsonPublisher(val sourceUrl: String?)

internal fun registryJsonPublisher(endpoint: String): RegistryJsonPublisher? {
    discoveryManifestEndpoint(endpoint)?.let { return RegistryJsonPublisher(it.sourceUrl) }
    return registryBundleIconSource(endpoint)?.let { RegistryJsonPublisher(it.sourceUrl) }
}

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

// The old by-tag lookup kept the original page, including root, raw and API URLs.
// Use the same parser before a saved release body can outrank the publisher's notes.
internal fun RegistryJsonPublisher.isForeignGitHubPage(page: String?): Boolean {
    val repo = parseGitHubRepoUrl(page) ?: return false
    // The parser already removed one clone suffix.
    if (repo.endsWith(".git", ignoreCase = true)) return true
    val key = registryGitHubKey(repo) ?: return true
    return key != sourceUrl?.let(::registryGitHubKey)
}

private val githubReleasePage = Regex("""((?i:https?://github\.com)/[^/]+/[^/]+)/releases/.+""")

private fun repositoryPath(url: String): String? =
    runCatching { java.net.URI(url).rawPath?.trim('/')?.removeSuffix(".git") }.getOrNull()

private fun matchesRepository(url: String, owner: String, repo: String): Boolean {
    if (otherForge(url) != null) return repositoryPath(url) == "$owner/${repo.removeSuffix(".git")}"
    val key = registryGitHubKey(url) ?: return false
    return key == gitHubRepositoryUrl(owner, repo)?.lowercase()
}

// Hostless v1/v2 pairs historically use GitHub. An explicit URL identifies its
// own forge, even when a repository with the same path exists on GitHub.
private fun otherForge(url: String?): String? {
    if (url.isNullOrBlank()) return null
    val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return "invalid"
    if (uri.host == null || uri.scheme?.lowercase() !in listOf("http", "https") || uri.rawUserInfo != null ||
        uri.rawQuery != null || uri.rawFragment != null || uri.rawPath.isNullOrBlank()) return "invalid"
    // Registry aliases allow a scheme change, but an explicit port is part of the publisher.
    return uri.rawAuthority.lowercase().takeUnless { it == "github.com" }
}

private fun historyIdentity(
    endpoint: String, origin: DiscoveryChangelogOrigin, named: Boolean, verified: Boolean
): String {
    val (owner, _, prerelease, forge) = origin
    val suffix = if (forge == "github.com") "" else "|forge=${forge ?: "unknown"}"
    // A registry-only pair cannot identify which GitHub path supplied the rows.
    val scope = when {
        !verified -> ""
        origin.registrySource != null -> "|verifiedPath|source=${origin.registrySource}"
        else -> "|verifiedPath"
    }
    // Named endpoints already pin the literal repository in the URL. Keep the
    // pre-upgrade spelling for their unscoped history, including a clone suffix.
    val ownerKey = if (named) owner else origin.ownerKey
    val repo = when {
        !named -> origin.repoKey
        !verified && suffix.isEmpty() -> origin.repo
        else -> origin.repositoryKey
    }
    return "$endpoint|history|owner=$ownerKey|repo=$repo|prerelease=$prerelease$suffix$scope"
}

private val ExternalBundleSnapshot.hasRepositoryNames: Boolean
    get() = ownerName.isNotBlank() && repoName.isNotBlank()

// Complete names can replace the saved pair, but cannot contradict their own URL.
// Registry-only names have no direct GitHub target. Their catalog URL is the key.
private fun ExternalBundleSnapshot.hasConflictingRepositoryPath(): Boolean {
    if (!hasRepositoryNames) return false
    val url = sourceUrl.trim()
    val owner = ownerName.trim()
    val repo = repoName.trim()
    val forge = otherForge(url)
    if (forge == null && gitHubRepositoryUrl(owner, repo) == null) return registryGitHubKey(url) == null
    return forge == "invalid" || !matchesRepository(url, owner, repo)
}

// Only a complete ID response can rename the repository. Check each saved name
// against the URL and the response without persisting a pair assembled from both.
internal fun ExternalBundleSnapshot.conflictsWithSavedRepository(saved: ExternalBundleMetadata?): Boolean {
    if (hasRepositoryNames) return hasConflictingRepositoryPath()
    if (saved == null) return false
    val owner = saved.ownerName.orEmpty().trim()
    val repo = saved.repoName.orEmpty().trim()
    val previous = saved.sourceUrl.orEmpty().trim()
    if (owner.isEmpty() && repo.isEmpty() && previous.isEmpty()) return false
    if (owner.isNotEmpty() && repo.isNotEmpty()) return conflictsWithRepository(owner, repo, previous)

    // A partial reply cannot fill a missing name from a new path and then validate itself.
    val path = repositoryPath(previous.ifEmpty { sourceUrl.trim() }) ?: return true
    if ('/' !in path) return true
    val expectedOwner = owner.ifEmpty { path.substringBeforeLast('/') }
    val expectedRepo = repo.ifEmpty { path.substringAfterLast('/') }
    return (previous.isNotEmpty() && !matchesRepository(previous, expectedOwner, expectedRepo)) ||
        conflictsWithRepository(expectedOwner, expectedRepo, previous)
}

internal fun ExternalBundleSnapshot.conflictsWithRepository(owner: String, repo: String, previousUrl: String?): Boolean {
    val url = sourceUrl.trim().ifBlank { previousUrl?.trim().orEmpty() }
    val forge = otherForge(url) ?: "github.com"
    val expected = DiscoveryChangelogOrigin(owner, repo, null, forge)
    val partial = expected.copy(owner = ownerName.trim(), repo = repoName.trim())
    return !expected.matches(partial) || forge == "invalid" || !matchesRepository(url, owner, repo) ||
        (!previousUrl.isNullOrBlank() && otherForge(previousUrl) != otherForge(url))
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
    @Volatile private var metadata: ExternalBundleMetadata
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

    private data class Publication(
        val active: ExternalBundleMetadata,
        val saved: ExternalBundleMetadata?
    )

    private var deferredSelection: Publication? = null

    // Settings candidates share the active bundle's directory. Keep their lookups private
    // until the repository commits the download, even when a release is already installed.
    private var selectionBaseline: SelectionBaseline? = null

    private data class SelectionBaseline(val activeEndpoint: String, val metadata: ExternalBundleMetadata)

    // A history lookup can rename a numeric publisher without changing its Room endpoint.
    // Validate the URL chosen by settings both before downloading and under the publication lock.
    private fun requireSelectionPublisher(activeEndpoint: String, saved: ExternalBundleMetadata?) {
        val active = registryReleaseSource(activeEndpoint, saved?.sourceUrl, saved?.ownerName, saved?.repoName)
        val selected = registryBundleIconSource(endpoint)?.sourceUrl
        if (active == null || selected == null || !sameDiscoveryRepository(active.sourceUrl, selected)) throw IOException("Discovery publisher changed during selection")
    }

    internal fun stageReleaseSelection(activeEndpoint: String) {
        requireSelectionPublisher(activeEndpoint, metadata)
        selectionBaseline = SelectionBaseline(activeEndpoint, metadata)
        stagingSelection = true
        deferSelectionWrite = true
    }

    override fun validateSelection(settings: RepositoryBundleSettings) {
        val saved = ExternalBundleMetadataStore.read(directory)
        if (importBaseline != null) check(saved == null)
        requireSelectionPublisher(checkNotNull(selectionBaseline).activeEndpoint, if (importBaseline != null) metadata else saved)
    }

    override fun publishSelectionMetadata(previous: ExternalBundleMetadata?) {
        val selected = metadata.copy(pendingDiscoveryEndpoint = null)
        val baseline = checkNotNull(selectionBaseline).metadata
        val active = importBaseline
        if (active != null && active.endpoint != endpoint) {
            ExternalBundleMetadataStore.writeMigration(directory, selected, uid, active.endpoint, endpoint)
        } else {
            ExternalBundleMetadataStore.write(directory, ExternalBundleMetadataStore.mergeIcons(selected, baseline, previous))
        }
    }

    override fun publishDownload(file: File, info: ReVancedAsset) {
        if (stagingSelection) return super.publishDownload(file, info)
        synchronized(ExternalBundleMetadataStore) {
            requireDiscoveryOwner()
            super.publishDownload(file, info)
            writeInstalledArtifactUrl(info.downloadUrl)
        }
    }

    private fun publication() = synchronized(ExternalBundleMetadataStore) {
        deferredSelection?.copy(active = metadata) ?: Publication(metadata, ExternalBundleMetadataStore.read(directory))
    }

    private fun publishMetadata(expected: Publication, value: ExternalBundleMetadata) {
        synchronized(ExternalBundleMetadataStore) {
            requireDiscoveryOwner()
            val store = ExternalBundleMetadataStore
            if (selectionBaseline != null) {
                metadata = value
                return
            }
            // A migrated endpoint may still complete for its original caller, but
            // cannot write over the migration, even before the DAO update finishes.
            if (store.migrationTarget(directory, uid, endpoint) != null) {
                metadata = value
                return
            }
            val current = store.read(directory)
            if (!store.sameSelection(metadata, expected.active)) {
                throw IOException("Discovery selection changed during lookup")
            }
            // An equivalent instance can finish the same resolution first.
            if (current != null && store.sameSelection(current, value)) {
                metadata = current
                return
            }
            // A retry on an obsolete instance cannot adopt a newer saved selection.
            // Only an explicit endpoint can repair a previously conflicting URL.
            val baseline = if (parseEndpointMetadata().sourceUrl != null) {
                expected.active.copy(sourceUrl = current?.sourceUrl)
            } else expected.active
            if (!store.sameSelection(current, expected.saved) ||
                (current != null && deferredSelection == null && !store.sameSelection(current, baseline))
            ) {
                throw IOException("Discovery selection changed during lookup")
            }
            val updated = store.mergeIcons(value, expected.active, current)
            if (updated.resolvedFromLookup) markHistoryScope(current)
            if (deferSelectionWrite) {
                deferredSelection = expected
                metadata = updated
            } else {
                store.write(directory, updated)
                deferredSelection = null
                metadata = store.read(directory) ?: updated
            }
        }
    }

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
        val isLatestApiEndpoint: Boolean,
        val sourceUrl: String? = null
    )
    private data class HistorySource(
        val owner: String,
        val repo: String,
        val sourceUrl: String,
        val repoUrl: String?,
        val prerelease: Boolean?,
        val identity: String
    )

    override suspend fun getLatestInfo(generation: String?, refresh: Boolean): ReVancedAsset =
        latestDiscoveryRelease(refresh).asset

    // Capture the notes and their evidence under the same lock as metadata publication.
    // A forced refresh can replace the sidecar before the caller resumes from IO.
    private fun discoveryRelease(
        expected: Publication, updated: ExternalBundleMetadata? = null, asset: () -> ReVancedAsset
    ): PatchBundleChangelogResult = synchronized(ExternalBundleMetadataStore) {
        if (updated != null) publishMetadata(expected, updated)
        val value = asset()
        PatchBundleChangelogResult(value, provisional = hasProvisionalSummary(value), discoveryOrigin = changelogOrigin())
    }

    private data class CatalogReleaseId(val host: String, val id: Int)

    private fun ExternalBundleMetadata.catalogReleaseId(): CatalogReleaseId? {
        if (bundleId <= 0) return null
        // A source refresh can save a registry release before the legacy endpoint migrates.
        // Without a saved catalog, only the original numeric endpoint identifies a release.
        apiHost?.takeIf(ExternalBundlesEndpoints::isExternalBundlesHost)?.let {
            return CatalogReleaseId(it.lowercase(), bundleId)
        }
        val original = discoveryManifestEndpoint(endpoint)
        if (original?.bundleId != null) return CatalogReleaseId(original.host, original.bundleId)
        return CatalogReleaseId(externalBundlesHost(), bundleId)
    }

    private fun ExternalBundleSnapshot.matchesChannel(prerelease: Boolean?) =
        prerelease == null || isPrerelease == prerelease

    // The cache predicate does not reject a fresh ID response for its caller.
    private fun ExternalBundleSnapshot.requireChannel(prerelease: Boolean?) {
        if (!matchesChannel(prerelease)) throw IOException("Discovery release does not match the selected channel")
    }

    private fun ReVancedAsset.releaseDescription(
        saved: ExternalBundleMetadata, publisher: String?, prerelease: Boolean?
    ): String? {
        if (description.isNotBlank()) return description
        // A legacy GET may omit notes. A matching tag alone does not identify the release.
        if (publisher == null || !sameDiscoveryRepository(saved.sourceUrl, publisher) ||
            numericDiscoverySource(publisher, saved.ownerName, saved.repoName) == null ||
            saved.isPrerelease != prerelease || version.isBlank() || version != saved.version ||
            downloadUrl != saved.downloadUrl || fileHash != saved.fileHash
        ) return null
        return saved.description
    }

    internal suspend fun latestDiscoveryRelease(refresh: Boolean): PatchBundleChangelogResult = withContext(Dispatchers.IO) {
        val expected = publication()
        check(!hasAmbiguousPublisher(expected.active)) { "Ambiguous registry bundle selection" }
        val registryEndpoint = externalBundlesHost() == ExternalBundlesEndpoints.REGISTRY_HOST
        val selectionMatches = if (registryEndpoint && !deferSelectionWrite) initialSelectionMatches() else null
        if (selectionMatches == false) deferSelectionWrite = true
        val requestedVersion = exactRegistryVersion()
        if (requestedVersion != null) {
            val asset = http.request<ReVancedAsset> { url(endpoint) }.getOrThrow()
                .checkRegistryVersion(requestedVersion)
            val updated = if (metadata.downloadUrl != asset.downloadUrl || metadata.version != asset.version) {
                metadata.copy(
                    downloadUrl = safeArtifactUrl(asset.downloadUrl) ?: metadata.downloadUrl,
                    signatureDownloadUrl = asset.signatureDownloadUrl,
                    version = asset.version.ifBlank { metadata.version },
                    fileHash = asset.fileHash,
                    createdAt = asset.createdAt.toString(),
                    description = asset.description.takeIf { it.isNotBlank() }
                )
            } else null
            return@withContext discoveryRelease(expected, updated) { asset }
        }
        val endpointMetadata = parseEndpointMetadata()
        // Discovery already supplied the selected artifact, including historical releases.
        // A migrated source has no registry ID yet and must resolve its source/channel first.
        // A blocked first download can resume after a restart. A channel change has a
        // different endpoint, and an already installed release follows normal refreshes.
        if (registryEndpoint && metadata.bundleId > 0 && !hasInstalled() &&
            !deferSelectionWrite && (selectionMatches == true ||
                (!refresh && !metadata.resolvedFromLookup && readInstalledArtifactUrl() == null))) {
            // A pending marker proves the endpoint, not the release channel. The
            // channel still applies when only the sidecar identifies the publisher.
            val origin = changelogOrigin()
            val channel = endpointMetadata.prerelease.takeIf { endpointMetadata.hasExplicitChannel }
            val publisherMatches = endpointMetadata.owner == null || !staleHistorySource(origin)
            if (publisherMatches && (channel == null || channel == metadata.isPrerelease)) {
                return@withContext discoveryRelease(expected) { snapshotToAsset(null) }
            }
        }
        val (owner, repo) = repositoryNames(endpointMetadata.owner, endpointMetadata.repo)
        val prerelease = if (endpointMetadata.hasExplicitChannel) {
            endpointMetadata.prerelease
        } else {
            expected.active.isPrerelease ?: endpointMetadata.prerelease
        }
        val trackLatestAcrossChannels = prerelease == null
        // A named endpoint pins its publisher even before migration. An ID can select
        // a release but only a numeric endpoint can follow a repository rename.
        val explicit = endpointMetadata.takeIf { !it.owner.isNullOrBlank() && !it.repo.isNullOrBlank() }
            ?.copy(sourceUrl = discoverySourceUrl(endpointMetadata) ?: gitHubRepositoryUrl(owner, repo))
        // A named ID fallback must match the source query even when the channel came
        // from settings. An explicit any still overrides the saved preference.
        val selectedChannel = if (explicit == null) expected.active.isPrerelease else prerelease
        fun accepts(snapshot: ExternalBundleSnapshot) = snapshot.matchesChannel(selectedChannel) &&
            if (explicit != null) !snapshot.conflictsWithRepository(owner, repo, explicit.sourceUrl)
            else !snapshot.conflictsWithSavedRepository(expected.active)
        // Source and channel identify a moving release. Its old numeric ID is not a fallback.
        if (registryEndpoint) {
            // Repository names alone do not establish the forge. An artifact may be mirrored.
            val saved = expected.active
            val source = registryReleaseSource(endpoint, saved.sourceUrl, saved.ownerName, saved.repoName, saved.isPrerelease)
            // A source lookup is bound to the requested path. Only an ID lookup can confirm a rename.
            val publisher = explicit ?: source?.let {
                val path = java.net.URI(it.sourceUrl).rawPath.trim('/')
                endpointMetadata.copy(owner = path.substringBeforeLast('/'), repo = path.substringAfterLast('/'),
                    sourceUrl = it.sourceUrl)
            }
            val latest = if (source != null) {
                val target = requireNotNull(publisher)
                api.getBundleForSource(source.sourceUrl, source.prerelease, forceRefresh = refresh) { snapshot ->
                    !snapshot.conflictsWithRepository(requireNotNull(target.owner), requireNotNull(target.repo), source.sourceUrl)
                }.getOrThrow()
            } else {
                check(!endpointMetadata.isLatestApiEndpoint)
                val release = checkNotNull(expected.active.catalogReleaseId())
                api.getBundleById(release.id, release.host, refresh, ::accepts)
                    .getOrThrow()?.also { it.requireChannel(selectedChannel) }
            } ?: throw NoAvailableBundleException("No bundle is available for the selected release channel")
            val updated = metadataFromSnapshot(
                latest, source?.let { it.prerelease == null } ?: trackLatestAcrossChannels, publisher
            )
            return@withContext discoveryRelease(expected, updated) { snapshotToAsset(latest) }
        }
        // A failed migration can leave a numeric endpoint with a stale repository URL.
        // Only the original catalog ID can resolve a conflict or confirm a rename.
        val legacy = legacyDiscoveryEndpoint(endpoint)
        val saved = expected.active
        val sourceUrl = if (legacy?.bundleId != null) {
            numericDiscoverySource(saved.sourceUrl, saved.ownerName, saved.repoName)
        } else saved.sourceUrl
        if (legacy?.bundleId != null && sourceUrl == null) {
            fun acceptsId(row: ExternalBundleSnapshot) = accepts(row) &&
                numericDiscoverySource(row.sourceUrl, row.ownerName, row.repoName) != null
            val snapshot = api.getBundleById(legacy.bundleId, legacy.host, forceRefresh = true, cacheRelease = ::acceptsId)
                .getOrThrow() ?: throw IOException("Missing Discovery source URL")
            snapshot.requireChannel(selectedChannel)
            if (!acceptsId(snapshot)) throw IOException("Discovery source does not match repository")
            val updated = metadataFromSnapshot(snapshot, preserveChannelSelection = selectedChannel == null)
            return@withContext discoveryRelease(expected, updated) { snapshotToAsset(snapshot) }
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
                if (explicit != null) {
                    val publisher = explicit.sourceUrl ?: throw IOException("Invalid Discovery publisher")
                    api.getBundleForSource(publisher, prerelease, cacheRelease = ::accepts).getOrNull()
                        ?.also { if (!accepts(it)) throw IOException("Discovery source does not match repository") }
                } else findLatestExternalSnapshot(sourceUrl, owner, repo, prerelease, refresh, ::accepts)
            }
            endpointDeferred.await() to latestDeferred.await()
        }
        if (endpointAsset != null) {
            val latestCreatedAt = latestFromServices?.let { parseInstant(it.createdAt) }
            val endpointCreatedAt = endpointAsset.createdAt.toInstant(TimeZone.UTC)
            if (latestFromServices != null && latestCreatedAt != null && latestCreatedAt > endpointCreatedAt) {
                val updated = metadataFromSnapshot(
                    snapshot = latestFromServices,
                    preserveChannelSelection = trackLatestAcrossChannels,
                    explicit = explicit
                )
                return@withContext discoveryRelease(expected, updated) { snapshotToAsset(latestFromServices) }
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
                val updated = metadataFromSnapshot(
                    snapshot = matchingServiceSnapshot,
                    preserveChannelSelection = trackLatestAcrossChannels,
                    explicit = explicit
                )
                return@withContext discoveryRelease(expected, updated) { snapshotToAsset(matchingServiceSnapshot) }
            }

            val updated = metadata.copy(
                downloadUrl = endpointAsset.downloadUrl,
                signatureDownloadUrl = endpointAsset.signatureDownloadUrl,
                version = endpointAsset.version,
                fileHash = endpointAsset.fileHash ?: matchingServiceSnapshot
                    ?.takeIf { it.downloadUrl?.trim() == endpointAsset.downloadUrl.trim() }?.fileHash,
                createdAt = endpointAsset.createdAt.toString(),
                description = endpointAsset.releaseDescription(saved, explicit?.sourceUrl, prerelease),
                ownerName = owner.takeIf { it.isNotBlank() } ?: metadata.ownerName,
                repoName = repo.takeIf { it.isNotBlank() } ?: metadata.repoName,
                isPrerelease = prerelease
            )
            val endpointFileHash = matchingServiceSnapshot
                ?.takeIf {
                    it.downloadUrl?.trim().orEmpty() == endpointAsset.downloadUrl.trim()
                }
                ?.fileHash
            return@withContext discoveryRelease(expected, updated) {
                endpointAsset.copy(
                    fileHash = endpointAsset.fileHash ?: endpointFileHash
                )
            }
        }
        val publisher = explicit?.sourceUrl ?: sourceUrl
        if (publisher?.let(::registryGitHubKey) == "https://github.com/revanced/revanced-patches" &&
            matchesRepository(publisher, owner, repo)
        ) {
            val officialAsset = if (prerelease == null) {
                val latestRelease = officialApi.getPatchesUpdate(prerelease = false).getOrNull()
                val latestPrerelease = officialApi.getPatchesUpdate(prerelease = true).getOrNull()
                pickNewestOfficialAsset(latestRelease, latestPrerelease)
            } else {
                officialApi.getPatchesUpdate(prerelease = prerelease).getOrNull()
            }
            if (officialAsset != null) {
                val updated = metadata.copy(
                    downloadUrl = officialAsset.downloadUrl,
                    signatureDownloadUrl = officialAsset.signatureDownloadUrl,
                    version = officialAsset.version,
                    fileHash = officialAsset.fileHash ?: latestFromServices?.takeIf {
                        it.version.trim() == officialAsset.version.trim() &&
                            it.downloadUrl?.trim() == officialAsset.downloadUrl.trim()
                    }?.fileHash,
                    createdAt = officialAsset.createdAt.toString(),
                    description = officialAsset.releaseDescription(saved, publisher, prerelease),
                    isPrerelease = prerelease
                )
                val officialFileHash = latestFromServices
                    ?.takeIf {
                        it.version.trim() == officialAsset.version.trim() &&
                            it.downloadUrl?.trim().orEmpty() == officialAsset.downloadUrl.trim()
                    }
                    ?.fileHash
                return@withContext discoveryRelease(expected, updated) {
                    officialAsset.copy(
                        fileHash = officialAsset.fileHash ?: officialFileHash
                    )
                }
            }
        }
        val latest = latestFromServices
            ?: expected.active.catalogReleaseId()?.let { release ->
                api.getBundleById(release.id, release.host, cacheRelease = ::accepts).getOrNull()
                    ?.also { it.requireChannel(selectedChannel) }
            }
        if (latest == null && explicit?.hasExplicitChannel == true && prerelease != null &&
            expected.active.isPrerelease != prerelease
        ) throw IOException("No saved Discovery release for the selected channel")
        if (latest == null && explicit != null) {
            val savedUrl = metadata.sourceUrl
            if (!changelogOrigin().matchesSavedNames(metadata) || (savedUrl != null &&
                    (!matchesRepository(savedUrl, owner, repo) || otherForge(savedUrl) != otherForge(explicit.sourceUrl)))
            ) throw IOException("Discovery source does not match repository")
        }
        val updated = if (latest != null) {
            metadataFromSnapshot(
                snapshot = latest,
                preserveChannelSelection = trackLatestAcrossChannels,
                explicit = explicit
            )
        } else null
        discoveryRelease(expected, updated) { snapshotToAsset(latest) }
    }

    protected override suspend fun download(
        info: ReVancedAsset,
        onProgress: PatchBundleDownloadProgress?,
        beforeDownload: suspend () -> Unit,
        generation: String?,
    ): PatchBundleDownloadResult {
        val expected = publication()
        val result = super.download(info, onProgress, beforeDownload, generation)
        if (selectionBaseline == null && (metadata.pendingDiscoveryEndpoint != null || deferSelectionWrite)) {
            // The archive is already published. A failed marker cleanup must not
            // prevent the repository from committing its installed version.
            deferSelectionWrite = false
            runCatching { publishMetadata(expected, expected.active.copy(pendingDiscoveryEndpoint = null)) }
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
        savedSource: String?,
        owner: String,
        repo: String,
        prerelease: Boolean?,
        refresh: Boolean,
        accepts: (ExternalBundleSnapshot) -> Boolean
    ): ExternalBundleSnapshot? {
        val sourceUrl = savedSource ?: runCatching {
            Url(endpoint).parameters["source_url"]
        }.getOrNull()
        if (!sourceUrl.isNullOrBlank()) {
            // Unlike a lookup by ID, this request pins the repository even for a
            // numeric legacy endpoint. Reject contradictory names before caching.
            fun matchesSource(row: ExternalBundleSnapshot) = accepts(row) &&
                (!row.hasRepositoryNames || matchesRepository(sourceUrl, row.ownerName.trim(), row.repoName.trim()))
            return api.getBundleForSource(sourceUrl, prerelease, forceRefresh = refresh, cacheRelease = ::matchesSource)
                .getOrNull()?.also { if (!matchesSource(it)) throw IOException("Discovery source does not match repository") }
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

    internal suspend fun getDiscoveryHistory(limit: Int): FetchedHistory? = withContext(Dispatchers.IO) {
        val source = resolveHistorySource(parseEndpointMetadata()) ?: return@withContext null
        val entries = loadDiscoveryHistory(
            limit,
            registry = { fetchExternalHistory(source, source.prerelease, limit) },
            github = { fetchGitHubChangelogHistory(limit, source.prerelease, source.repoUrl) }
        )
        FetchedHistory(source.identity, entries)
    }

    // The selected artifact can come from a mirror, including on a warm cache hit.
    // Only the history owner and repository can identify the release for this tag.
    internal suspend fun resolveNumericForge() {
        val source = parseEndpointMetadata()
        // A pending import can return its selected asset without another registry read.
        // Confirm its incomplete origin before a generic dialog can display those notes.
        if ((needsNumericForge(source) && changelogOrigin().hasNames) ||
            (metadata.pendingDiscoveryEndpoint == endpoint && mayResolveHistoryIdentity())) {
            resolveHistorySource(source)
        }
    }

    internal fun discoveryChangelogRepository(origin: DiscoveryChangelogOrigin = changelogOrigin()): String? =
        if (origin.forge == "github.com") gitHubRepositoryUrl(origin.owner, origin.repo) else null

    internal fun mayResolveHistoryIdentity(): Boolean {
        if (metadata.bundleId <= 0) return false
        val origin = changelogOrigin()
        return !origin.hasNames || origin.forge == null
    }

    private fun discoveryGitHubUrl(owner: String, repo: String): String? {
        if (numericForge(parseEndpointMetadata()) != "github.com") return null
        return gitHubRepositoryUrl(owner, repo)
    }

    private fun needsNumericForge(source: EndpointMetadata) =
        metadata.bundleId > 0 && source.owner == null && metadata.sourceUrl.isNullOrBlank()

    private fun discoverySourceUrl(source: EndpointMetadata): String? {
        source.sourceUrl?.takeIf { it.isNotBlank() }?.let { return it }
        val saved = metadata.sourceUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        // Numeric IDs need the stored URL. Named v1/v2 endpoints only inherit a
        // saved forge for the same repository, as in discoveryRegistryMigration.
        if (source.owner == null || source.repo == null) return saved
        return saved.takeIf { matchesRepository(it, source.owner, source.repo) }
    }

    // Named v1/v2 endpoints retain their original GitHub semantics.
    private fun numericForge(source: EndpointMetadata): String? {
        if (needsNumericForge(source)) return null
        return otherForge(discoverySourceUrl(source)) ?: "github.com"
    }

    // Resolving history fills in a numeric sidecar's names, not its original notes.
    // A fresh registry snapshot sets resolvedFromLookup even when its tag is unchanged.
    internal fun hasProvisionalSummary(asset: ReVancedAsset): Boolean {
        if (mayResolveHistoryIdentity()) return true
        if (metadata.bundleId > 0 && !metadata.resolvedFromLookup && parseEndpointMetadata().owner == null) return true
        // A mirror page can contradict even a fully named publisher. Keep its summary
        // provisional for every reader, without demoting a matching registry asset.
        val page = asset.pageUrl?.takeIf { it.isNotBlank() } ?: return false
        val origin = changelogOrigin()
        // Registry-only names cannot form a GitHub path. Compare the publication
        // with the same validated source key used by the numeric ID lookup.
        if (origin.registrySource != null) {
            return !metadata.resolvedFromLookup || registryGitHubKey(page) != origin.registrySource
        }
        if (origin.forge == "github.com") {
            if (otherForge(page) != null) return true
            val repository = githubReleasePage.matchEntire(page)?.groupValues?.get(1) ?: page
            return !matchesRepository(repository, origin.owner, origin.repo)
        }
        val path = "${origin.owner}/${origin.repo.removeSuffix(".git")}"
        val actual = repositoryPath(page) ?: return true
        return (otherForge(page) ?: "github.com") != origin.forge ||
            (actual != path && !actual.startsWith("$path/releases/") && !actual.startsWith("$path/-/releases/"))
    }

    private fun repositoryNames(owner: String?, repo: String?): Pair<String, String> {
        if (!owner.isNullOrBlank() && !repo.isNullOrBlank()) return owner.trim() to repo.trim()
        return metadata.ownerName.orEmpty().trim() to metadata.repoName.orEmpty().trim()
    }

    internal fun hasAmbiguousPublisher(saved: ExternalBundleMetadata = metadata) =
        registryBundleQuery(endpoint)?.acceptsPublisher(saved.sourceUrl, saved.ownerName, saved.repoName) == false

    internal fun changelogOrigin(): DiscoveryChangelogOrigin {
        if (hasAmbiguousPublisher()) return DiscoveryChangelogOrigin("", "", null, null)
        val endpointMetadata = parseEndpointMetadata()
        val (owner, repo) = repositoryNames(endpointMetadata.owner, endpointMetadata.repo)
        val prerelease = if (endpointMetadata.hasExplicitChannel) {
            endpointMetadata.prerelease
        } else {
            metadata.isPrerelease ?: endpointMetadata.prerelease
        }
        // A numeric lookup can establish the publisher URL without returning either name.
        // Only legacy nameless sidecars without selection evidence may point at a mirror.
        val forge = numericForge(endpointMetadata)
        val knownNumericPath = metadata.bundleId > 0 && endpointMetadata.owner == null &&
            (metadata.resolvedFromLookup || owner.isNotBlank() || repo.isNotBlank())
        val pendingPath = if ((knownNumericPath || metadata.pendingDiscoveryEndpoint == endpoint) &&
            (owner.isBlank() || repo.isBlank())
        ) {
            metadata.sourceUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { url ->
                if (forge == "github.com") registryGitHubKey(url)?.removePrefix("https://github.com/") ?: url
                else repositoryPath(url)
            }
        } else null
        // Registry-only names cannot distinguish two GitHub paths for the same numeric ID.
        val registrySource = if (forge == "github.com" && endpointMetadata.owner == null &&
            owner.isNotBlank() && repo.isNotBlank() && discoveryGitHubUrl(owner, repo) == null
        ) metadata.sourceUrl?.trim()?.let { registryGitHubKey(it) ?: it } else null
        return DiscoveryChangelogOrigin(owner, repo, prerelease, forge, pendingPath, registrySource)
    }

    override suspend fun latestInfoCacheIdentity(): String {
        if (hasAmbiguousPublisher()) return "$endpoint|unresolvedPublisher"
        val origin = changelogOrigin()
        return when {
            origin.registrySource != null -> "$endpoint|source=${origin.registrySource}"
            // A resolved nameless row can share a named cache entry when matches() confirms its path.
            origin.pendingPath != null && (metadata.pendingDiscoveryEndpoint == endpoint ||
                origin.owner.isNotBlank() || origin.repo.isNotBlank()) -> "$endpoint|pending=${origin.pendingPath}"
            else -> endpoint
        }
    }

    private fun DiscoveryChangelogOrigin.matchesSavedNames(saved: ExternalBundleMetadata) = matches(copy(
        owner = saved.ownerName.orEmpty().trim(), repo = saved.repoName.orEmpty().trim()
    ))

    // Older history queries used the sidecar URL even for an explicit v3 source.
    private fun staleHistorySource(
        origin: DiscoveryChangelogOrigin, previous: ExternalBundleMetadata? = metadata
    ): Boolean {
        // Older named lookups could save an opposite-channel ID under the requested history key.
        // Imported settings alone do not invalidate history fetched for the endpoint.
        val manifest = discoveryManifestEndpoint(endpoint)
        val channel = previous?.takeIf { it.resolvedFromLookup }?.isPrerelease
        if (channel != null && origin.prerelease != null && channel != origin.prerelease &&
            manifest?.hasChannel == true
        ) return true
        // Older registry reads could cache a pending or unforced snapshot under
        // the requested channel. A named endpoint alone does not prove the asset matched.
        val parsed = parseEndpointMetadata()
        if (previous != null && parsed.hasExplicitChannel && parsed.prerelease != null &&
            parsed.prerelease != previous.isPrerelease
        ) {
            val pending = previous.pendingDiscoveryEndpoint
            if (parsed.owner == null) {
                if ((pending == endpoint || !previous.resolvedFromLookup) && registryBundleQuery(endpoint) != null) return true
            } else if (manifest?.host == ExternalBundlesEndpoints.REGISTRY_HOST && manifest.version.equals("latest", true)) {
                // Only a selected release can supply a summary, not an imported channel preference.
                val canResume = if (pending != null) pending == endpoint else !previous.resolvedFromLookup
                if (canResume && previous.bundleId > 0 && previous.isPrerelease != null) return true
            }
        }
        // A matching URL cannot clear a contradictory saved name. Numeric IDs can rename.
        if (parsed.owner != null && previous != null && !origin.matchesSavedNames(previous)) return true
        val saved = previous?.sourceUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val explicit = parsed.sourceUrl
        return origin.hasNames && (!matchesRepository(saved, origin.owner, origin.repo) ||
            (explicit != null && otherForge(saved) != otherForge(explicit)))
    }

    private val verifiedHistoryPath = directory.resolve("changelog_history_verified_path")

    override suspend fun historicalInfoCacheIdentity(): String {
        val marked = withContext(Dispatchers.IO) { verifiedHistoryPath.isFile }
        val origin = changelogOrigin()
        val verified = marked || staleHistorySource(origin)
        return historyIdentity(endpoint, origin, parseEndpointMetadata().owner != null, verified)
    }

    internal fun migratedHistoryIdentity(target: String, saved: ExternalBundleMetadata): String? {
        val origin = changelogOrigin()
        val selected = registryBundleIconSource(target) ?: return null
        if (!origin.hasNames || origin.prerelease != selected.prerelease || staleHistorySource(origin)) return null
        val forge = otherForge(selected.sourceUrl) ?: "github.com"
        val previous = saved.sourceUrl?.trim()?.takeIf { it.isNotEmpty() } ?: run {
            // Only a v3 endpoint pins the forge and repository without a saved URL.
            val legacy = legacyDiscoveryEndpoint(endpoint) ?: return null
            if (legacy.requiresMigrationMarker || legacy.prerelease != selected.prerelease) return null
            legacy.sourceUrl ?: return null
        }
        if (origin.forge != forge || (otherForge(previous) ?: "github.com") != forge) return null
        when {
            forge == "github.com" -> {
                val key = registryGitHubKey(selected.sourceUrl) ?: return null
                if (gitHubRepositoryUrl(origin.owner, origin.repo)?.lowercase() != key ||
                    registryGitHubKey(previous) != key) return null
            }
            forge == "gitlab.com" || forge.startsWith("gitlab.com:") -> {
                // Only an explicit GitLab scope can vouch for the old rows. Keep path case literal.
                // An explicit endpoint channel can fill a missing sidecar value, never override a conflict.
                val channel = saved.isPrerelease ?: parseEndpointMetadata().prerelease
                if (channel != selected.prerelease ||
                    !matchesRepository(previous, origin.owner, origin.repo) ||
                    !matchesRepository(selected.sourceUrl, origin.owner, origin.repo)) return null
            }
            else -> return null
        }
        val parsed = parseEndpointMetadata(target)
        val migrated = DiscoveryChangelogOrigin(
            parsed.owner ?: return null, parsed.repo ?: return null, parsed.prerelease, forge
        )
        if (!parsed.hasExplicitChannel || !origin.matches(migrated)) return null
        return historyIdentity(target, migrated, named = true, verified = verifiedHistoryPath.isFile)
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
    ).also { it.discoveryOwner = discoveryOwner }

    private fun metadataFromSnapshot(
        snapshot: ExternalBundleSnapshot,
        preserveChannelSelection: Boolean,
        explicit: EndpointMetadata? = null
    ): ExternalBundleMetadata {
        val saved = metadata
        val conflict = if (explicit != null) {
            snapshot.conflictsWithRepository(requireNotNull(explicit.owner), requireNotNull(explicit.repo), explicit.sourceUrl)
        } else snapshot.conflictsWithSavedRepository(saved)
        if (conflict) {
            throw IOException("Discovery source does not match repository")
        }
        return ExternalBundleMetadata(
            bundleId = snapshot.bundleId,
            downloadUrl = requireNotNull(safeArtifactUrl(snapshot.downloadUrl)) {
                "External bundle metadata did not contain a downloadable artifact URL"
            },
            signatureDownloadUrl = snapshot.signatureDownloadUrl,
            version = snapshot.version.also { require(it.isNotBlank()) { "Missing bundle version" } },
            createdAt = snapshot.createdAt.takeIf(String::isNotBlank),
            description = snapshot.description,
            ownerName = if (snapshot.hasRepositoryNames) snapshot.ownerName.trim() else explicit?.owner ?: saved.ownerName,
            repoName = if (snapshot.hasRepositoryNames) snapshot.repoName.trim() else explicit?.repo ?: saved.repoName,
            isPrerelease = if (preserveChannelSelection) null else snapshot.isPrerelease,
            iconUrl = snapshot.iconUrl ?: saved.iconUrl,
            ownerAvatarUrl = snapshot.ownerAvatarUrl ?: saved.ownerAvatarUrl,
            sourceUrl = snapshot.sourceUrl.ifBlank { explicit?.sourceUrl ?: saved.sourceUrl },
            apiHost = snapshot.apiHost,
            fileHash = snapshot.fileHash,
            resolvedFromLookup = true
        ).also {
            check(!snapshot.isBundleV3) {
                "This bundle format is not supported"
            }
        }
    }

    // A lookup can outlive the sidecar it started with. Preserve either conflict
    // before a repair erases the evidence a cold reader needs to reject old rows.
    internal suspend fun preserveHistoryScope(previous: ExternalBundleMetadata? = null) = withContext(Dispatchers.IO) {
        synchronized(ExternalBundleMetadataStore) {
            if (ownsDiscoveryMetadata()) markHistoryScope(previous ?: ExternalBundleMetadataStore.read(directory))
        }
    }

    private fun markHistoryScope(saved: ExternalBundleMetadata?) {
        val origin = changelogOrigin()
        if (staleHistorySource(origin) || staleHistorySource(origin, saved)) {
            check(verifiedHistoryPath.createNewFile() || verifiedHistoryPath.isFile)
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

    private fun ExternalBundleSnapshot.toChangelogEntry(historyRepoUrl: String?): PatchBundleChangelogEntry {
        val repoUrl = when {
            otherForge(sourceUrl) != null -> null
            hasRepositoryNames && historyRepoUrl != null -> gitHubRepositoryUrl(ownerName.trim(), repoName.trim())
            else -> historyRepoUrl
        }
        val pageUrl = when {
            !repoUrl.isNullOrBlank() && version.isNotBlank() ->
                gitHubReleasePage(repoUrl, version)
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

    // A genuine catalog miss can use the normal cache. An incomplete row must
    // not suppress a corrected ID response, even after reopening the bundle.
    @Volatile private var emptyHistoryLookupId: CatalogReleaseId? = null

    private suspend fun resolveHistorySource(endpointMetadata: EndpointMetadata): HistorySource? {
        val expected = withContext(Dispatchers.IO) { publication() }
        if (hasAmbiguousPublisher(expected.active)) return null
        val release = expected.active.catalogReleaseId()
        val lookup = release?.let { key ->
            // Do not let a cached partial response block a retry after rejecting its identity.
            val current = changelogOrigin()
            val refresh = when {
                !current.hasNames -> expected.active.pendingDiscoveryEndpoint == endpoint || emptyHistoryLookupId != key
                else -> current.forge == null
            }
            val saved = discoverySourceUrl(endpointMetadata)
            api.getBundleById(key.id, key.host, forceRefresh = refresh) { snapshot ->
                when {
                    !snapshot.matchesChannel(current.prerelease) || snapshot.hasConflictingRepositoryPath() -> false
                    !current.hasNames || current.forge == null -> {
                        val needsNames = !current.hasNames || expected.active.pendingDiscoveryEndpoint == endpoint
                        snapshot.sourceUrl.isNotBlank() && otherForge(snapshot.sourceUrl) != "invalid" &&
                            (snapshot.hasRepositoryNames || (!needsNames &&
                                !snapshot.conflictsWithRepository(current.owner, current.repo, saved)))
                    }
                    current.registrySource != null -> snapshot.confirmsRegistrySource(
                        current.registrySource, current.owner, current.repo
                    )
                    endpointMetadata.owner == null && current.forge != "github.com" && saved != null &&
                        !matchesRepository(saved, current.owner, current.repo) ->
                        snapshot.confirmsHistoryPath(saved, current.owner, current.repo)
                    else -> true
                }
            }
        }
        // A download mirror cannot establish the history identity or hide a failed ID lookup.
        val origin = changelogOrigin()
        val missingNames = metadata.bundleId > 0 && !origin.hasNames
        val missingForge = origin.forge == null
        val snapshot = if (missingNames || missingForge) lookup?.getOrThrow() else lookup?.getOrNull()
        val sourceUrl = snapshot?.sourceUrl?.trim()?.takeIf { it.isNotBlank() }
        if (missingNames) emptyHistoryLookupId = if (snapshot == null) release else null
        if (missingNames && snapshot == null && metadata.pendingDiscoveryEndpoint != endpoint) return null
        if ((missingNames || (missingForge && metadata.pendingDiscoveryEndpoint == endpoint)) &&
            snapshot?.hasRepositoryNames != true
        ) throw IOException("Incomplete Discovery repository")
        if (missingNames || missingForge) {
            if (snapshot == null || sourceUrl == null) throw IOException("Missing Discovery source URL")
            snapshot.requireChannel(origin.prerelease)
            if (otherForge(sourceUrl) == "invalid") throw IOException("Invalid Discovery source URL")
            val owner = if (snapshot.hasRepositoryNames) snapshot.ownerName.trim() else origin.owner
            val repo = if (snapshot.hasRepositoryNames) snapshot.repoName.trim() else origin.repo
            val resolved = DiscoveryChangelogOrigin(owner, repo, origin.prerelease, otherForge(sourceUrl) ?: "github.com")
            // A partial response may supply the missing forge, but cannot rename the repository.
            if (snapshot.hasConflictingRepositoryPath() ||
                (!snapshot.hasRepositoryNames && snapshot.conflictsWithRepository(owner, repo, metadata.sourceUrl))
            ) {
                throw IOException("Discovery source does not match repository")
            }
            // A different release or publisher must replace the artifact along with the names.
            val updated = if (snapshot.bundleId != expected.active.bundleId || !origin.matches(resolved)) {
                metadataFromSnapshot(snapshot, preserveChannelSelection = origin.prerelease == null).copy(
                    sourceUrl = sourceUrl,
                    pendingDiscoveryEndpoint = metadata.pendingDiscoveryEndpoint,
                    numericMigration = metadata.numericMigration
                )
            } else {
                metadata.copy(ownerName = owner, repoName = repo, sourceUrl = sourceUrl)
            }
            withContext(Dispatchers.IO) { publishMetadata(expected, updated) }
        }

        // Snapshot the query and its cache key together, before either provider can suspend.
        return withContext(Dispatchers.IO) {
            synchronized(ExternalBundleMetadataStore) { historySource(endpointMetadata, snapshot) }
        }
    }

    private fun ExternalBundleSnapshot.confirmsRegistrySource(saved: String, owner: String, repo: String): Boolean {
        val key = registryGitHubKey(saved) ?: return false
        return registryGitHubKey(sourceUrl.trim()) == key && ownerName.trim() == owner &&
            repoName.trim().discoveryRepositoryKey() == repo.discoveryRepositoryKey()
    }

    private fun ExternalBundleSnapshot.confirmsHistoryPath(saved: String, owner: String, repo: String): Boolean =
        sourceUrl.isNotBlank() && !conflictsWithRepository(owner, repo, saved)

    private fun historySource(endpointMetadata: EndpointMetadata, snapshot: ExternalBundleSnapshot?): HistorySource? {
        val sourceUrl = snapshot?.sourceUrl?.trim()?.takeIf { it.isNotBlank() }
        val (owner, repo) = repositoryNames(endpointMetadata.owner, endpointMetadata.repo)
        if (owner.isBlank() || repo.isBlank()) return null
        val github = discoveryGitHubUrl(owner, repo)
        // A registry URL overrides the names. Use the same GitHub target as the
        // release requests. Never infer another forge from a download mirror.
        val saved = discoverySourceUrl(endpointMetadata)
        val registrySource = when {
            // Registry filters include the supplied spelling and its lowercase form.
            // Preserve a matching catalog URL without changing the direct provider.
            github != null -> saved?.takeIf { registryGitHubKey(it) == github.lowercase() } ?: github
            saved == null || otherForge(saved) == "invalid" -> throw IOException("Invalid Discovery source URL")
            endpointMetadata.owner != null -> saved
            // A numeric lookup can confirm a registry URL even when the names cannot
            // form a GitHub repository. Require the same evidence after sidecar reload.
            otherForge(saved) == null -> {
                if (sourceUrl == null || !snapshot.confirmsRegistrySource(saved, owner, repo)) {
                    throw IOException("Discovery source does not match repository")
                }
                sourceUrl
            }
            matchesRepository(saved, owner, repo) -> saved
            sourceUrl != null && snapshot.confirmsHistoryPath(saved, owner, repo) -> sourceUrl
            else -> throw IOException("Discovery source does not match repository")
        }
        val origin = changelogOrigin()
        val verified = staleHistorySource(origin) || verifiedHistoryPath.isFile
        val identity = historyIdentity(endpoint, origin, endpointMetadata.owner != null, verified)
        return HistorySource(owner, repo, registrySource, github, origin.prerelease, identity)
    }

    private suspend fun fetchExternalHistory(
        source: HistorySource,
        prerelease: Boolean?,
        limit: Int
    ): APIResponse<List<PatchBundleChangelogEntry>> {
        return api.getBundleHistory(
            source.owner, source.repo, prerelease = prerelease, limit = limit, sourceUrl = source.sourceUrl
        ).transform { rows -> rows.map { it.toChangelogEntry(source.repoUrl) } }
    }

    private fun parseEndpointMetadata(endpoint: String = this.endpoint): EndpointMetadata {
        // A mirror can serve artifacts under a catalog-shaped path without owning the repository.
        runCatching { Url(endpoint) }.getOrNull()?.let { parsed ->
            val segments = parsed.encodedPath.trim('/').split('/').filter { it.isNotBlank() }
            val legacyHost = parsed.host.equals(ExternalBundlesEndpoints.STABLE_HOST, true) ||
                parsed.host.equals(ExternalBundlesEndpoints.DEV_HOST, true)
            val manifest = discoveryManifestEndpoint(endpoint)
            val (hasExplicitChannel, prerelease) = if (legacyHost || manifest?.repositoryPath != null) {
                // Named v1 latest defaults to stable on every catalog. Invalid selectors have no default.
                (manifest?.hasChannel == true) to manifest?.prerelease
            } else if (segments.getOrNull(1).equals("v1", true)) {
                val value = parsed.parameters.getAll("prerelease")?.singleOrNull()?.lowercase()?.toBooleanStrictOrNull()
                (value != null) to value
            } else {
                when (parsed.parameters.getAll("channel")?.singleOrNull()?.trim()?.lowercase()) {
                    "any", "latest" -> true to null
                    "stable", "release" -> true to false
                    "prerelease", "dev" -> true to true
                    else -> false to null
                }
            }
            if (parsed.encodedPath.isDiscoveryV3Path()) {
                val sourceUrl = parsed.parameters.getAll("source_url")?.singleOrNull()
                val source = sourceUrl?.let { runCatching { Url(it) }.getOrNull() }
                val sourceSegments = source?.encodedPath
                    ?.trim('/')
                    ?.split('/')
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                return EndpointMetadata(
                    sourceUrl = sourceUrl,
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

internal suspend fun loadDiscoveryHistory(
    limit: Int,
    registry: suspend () -> APIResponse<List<PatchBundleChangelogEntry>>,
    github: suspend () -> List<PatchBundleChangelogEntry>
): List<PatchBundleChangelogEntry> {
    // Only cache an empty history if neither source failed.
    var registryFailure: Exception? = null
    val history = try {
        registry().getOrThrow()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        registryFailure = error
        emptyList()
    }
    val backfill = try {
        github()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (history.isEmpty()) throw error
        emptyList()
    }
    if (backfill.isEmpty() && registryFailure != null) throw registryFailure
    return mergePatchBundleChangelogs(history, backfill, limit)
}

private data class CachedChangelog(
    val asset: ReVancedAsset,
    val timestamp: Long,
    val generation: String?,
    val discoveryOrigin: DiscoveryChangelogOrigin?,
    val provisional: Boolean
)
private data class CachedChangelogHistory(
    val entries: List<PatchBundleChangelogEntry>,
    val timestamp: Long,
    val generation: String?
)
