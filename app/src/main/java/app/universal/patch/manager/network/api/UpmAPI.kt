package app.universal.patch.manager.network.api

import android.net.Uri
import android.os.Build
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.network.dto.*
import app.universal.patch.manager.network.service.HttpService
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.network.utils.APIFailure
import app.universal.patch.manager.network.utils.getOrThrow
import app.universal.patch.manager.network.utils.transform
import app.universal.patch.manager.BuildConfig
import app.universal.patch.manager.util.managerReleaseRequiresMigration
import app.universal.patch.manager.util.parseManagerReleaseAssetName
import app.universal.patch.manager.util.pickManagerReleaseAssetName
import io.ktor.client.request.header
import io.ktor.client.request.url
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.runCatching

class UpmAPI(
    private val client: HttpService,
    private val prefs: PreferencesManager
) {
    private data class RepoConfig(
        val owner: String,
        val name: String,
        val apiBase: String,
        val htmlUrl: String,
    )

    private fun repoConfig(): RepoConfig = parseRepoUrl(MANAGER_REPO_URL)

    private fun parseRepoUrl(raw: String): RepoConfig {
        val trimmed = raw.removeSuffix("/")
        return when {
            trimmed.startsWith("https://github.com/") -> {
                val repoPath = trimmed.removePrefix("https://github.com/").removeSuffix(".git")
                val parts = repoPath.split("/").filter { it.isNotBlank() }
                require(parts.size >= 2) { "Invalid GitHub repository URL: $raw" }
                val owner = parts[0]
                val name = parts[1]
                RepoConfig(
                    owner = owner,
                    name = name,
                    apiBase = "https://api.github.com/repos/$owner/$name",
                    htmlUrl = "https://github.com/$owner/$name"
                )
            }

            trimmed.startsWith("https://api.github.com/") -> {
                val repoPath = trimmed.removePrefix("https://api.github.com/").trim('/').removeSuffix(".git")
                val parts = repoPath.split("/").filter { it.isNotBlank() }
                val reposIndex = parts.indexOf("repos")
                val owner = parts.getOrNull(reposIndex + 1) ?: throw IllegalArgumentException("Invalid GitHub API URL: $raw")
                val name = parts.getOrNull(reposIndex + 2) ?: throw IllegalArgumentException("Invalid GitHub API URL: $raw")
                RepoConfig(
                    owner = owner,
                    name = name,
                    apiBase = "https://api.github.com/repos/$owner/$name",
                    htmlUrl = "https://github.com/$owner/$name"
                )
            }

            else -> throw IllegalArgumentException("Unsupported repository URL: $raw")
        }
    }

    private suspend inline fun <reified T> githubRequest(
        config: RepoConfig, path: String, noinline beforeRequest: (suspend () -> Unit)? = null
    ): APIResponse<T> {
        val normalizedPath = path.trimStart('/')
        val pat = prefs.gitHubPat.get()
        return client.request(sensitive = pat.isNotBlank(), beforeRequest = beforeRequest) {
            pat.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") }
            url("${config.apiBase}/$normalizedPath")
        }
    }

    private suspend fun apiUrl(): String = prefs.api.get().trim().removeSuffix("/")

    private suspend inline fun <reified T> apiRequest(
        route: String,
        version: String = "v4"
    ): APIResponse<T> {
        val normalizedRoute = route.trimStart('/')
        val baseUrl = apiUrl()
        return client.request {
            url("$baseUrl/$version/$normalizedRoute")
        }
    }

    private suspend inline fun <reified T> apiRequestWithFallback(
        vararg attempts: suspend () -> APIResponse<T>
    ): APIResponse<T> {
        var lastResponse: APIResponse<T>? = null
        attempts.forEach { attempt ->
            val response = attempt()
            if (response is APIResponse.Success) {
                return response
            }
            lastResponse = response
        }

        return lastResponse ?: APIResponse.Failure(
            APIFailure(IllegalStateException("No API request attempts were configured"), null)
        )
    }

    private suspend fun fetchReleaseAsset(
        config: RepoConfig,
        includePrerelease: Boolean,
        matcher: (GitHubAsset) -> Boolean,
        pickAsset: (List<GitHubAsset>) -> GitHubAsset? = { assets ->
            assets.firstOrNull()
        },
        publishedAfter: Instant? = null
    ): APIResponse<ReVancedAsset> = findManagerReleaseAsset(
        includePrerelease = includePrerelease,
        publishedAfterMillis = publishedAfter?.toEpochMilliseconds(),
        fetch = { path -> githubRequest(config, path) },
    ) { release ->
        pickAsset(release.assets.filter(matcher))?.let { asset -> mapReleaseToAsset(config, release, asset) }
    }

    private fun mapReleaseToAsset(
        config: RepoConfig,
        release: GitHubRelease,
        asset: GitHubAsset
    ): ReVancedAsset {
        val timestamp = release.publishedAt ?: release.createdAt
        require(timestamp != null) { "Release ${release.tagName} does not contain a timestamp" }
        val createdAt = Instant.parse(timestamp).toLocalDateTime(TimeZone.UTC)
        val signatureUrl = findSignatureUrl(release, asset)
        val description = release.body?.ifBlank { release.name.orEmpty() } ?: release.name.orEmpty()

        return ReVancedAsset(
            downloadUrl = asset.downloadUrl,
            createdAt = createdAt,
            signatureDownloadUrl = signatureUrl,
            pageUrl = "${config.htmlUrl}/releases/tag/${release.tagName}",
            description = description,
            version = release.tagName
        )
    }

    private fun findSignatureUrl(release: GitHubRelease, asset: GitHubAsset): String? {
        val base = asset.name.substringBeforeLast('.', asset.name)
        val candidates = listOf(
            "${asset.name}.sig",
            "${asset.name}.asc",
            "$base.sig",
            "$base.asc"
        )
        return release.assets.firstOrNull { it.name in candidates }?.downloadUrl
    }

    private fun isManagerAsset(asset: GitHubAsset): Boolean =
        parseManagerReleaseAssetName(asset.name) != null

    private fun pickManagerAsset(assets: List<GitHubAsset>): GitHubAsset? {
        val name = pickManagerReleaseAssetName(assets.map { it.name }, Build.SUPPORTED_ABIS.toList())
            ?: return null
        return assets.firstOrNull { it.name == name }
    }

    suspend fun getLatestAppInfo(
        publishedAfter: Instant? = null,
        prereleases: Boolean? = null,
    ): APIResponse<ReVancedAsset> {
        val config = repoConfig()
        val includePrerelease = prereleases ?: prefs.useManagerPrereleasesForVersion(BuildConfig.VERSION_NAME)
        return fetchReleaseAsset(config, includePrerelease, ::isManagerAsset, ::pickManagerAsset, publishedAfter)
    }

    suspend fun getAppUpdate(prereleases: Boolean? = null): ReVancedAsset? {
        // PR and release builds now use separate storage profiles.
        return getLatestAppInfo(prereleases = prereleases)
            .getOrThrow()
            .takeIf {
                BuildConfig.IS_PR_TEST_BUILD ||
                    managerReleaseRequiresMigration(BuildConfig.APPLICATION_ID, it.downloadUrl) ||
                    isManagerVersionUpdate(BuildConfig.VERSION_NAME, it.version)
            }
    }

    suspend fun getPatchesUpdate(prerelease: Boolean): APIResponse<ReVancedAsset> {
        val currentRoute = if (prerelease) "patches/prerelease" else "patches"
        val legacyRoute = "patches?prerelease=$prerelease"

        return apiRequestWithFallback(
            { apiRequest(currentRoute, version = "v5") },
            { apiRequest(legacyRoute, version = "v5") },
            { apiRequest(legacyRoute, version = "v4") }
        )
    }

    suspend fun getAnnouncements(): APIResponse<List<ReVancedAnnouncement>> =
        apiRequest("announcements", version = "v5")

    suspend fun getAnnouncementTags(): APIResponse<List<ReVancedAnnouncementTag>> =
        apiRequest("announcements/tags")

    suspend fun getRepositoryReleaseHistory(
        repoUrl: String,
        prerelease: Boolean? = null,
        limit: Int = 20,
        tagPrefix: String? = null,
        beforeRequest: (suspend () -> Unit)? = null
    ): APIResponse<List<GitHubRelease>> {
        val target = limit.coerceAtLeast(1)
        val history = mutableListOf<GitHubRelease>()
        return findInRepositoryReleases(repoUrl, prerelease, target.coerceIn(20, 100), tagPrefix, beforeRequest) { page ->
            history += page.take(target - history.size)
            Unit.takeIf { history.size == target }
        }.transform { history.toList() }
    }

    internal suspend fun <T : Any> findInRepositoryReleases(
        repoUrl: String, prerelease: Boolean?, pageSize: Int, tagPrefix: String? = null,
        beforeRequest: (suspend () -> Unit)? = null,
        select: suspend (List<GitHubRelease>) -> T?,
    ): APIResponse<T?> {
        val config = runCatching { parseRepoUrl(repoUrl) }
            .getOrElse { return APIResponse.Failure(APIFailure(it, null)) }
        return scanRepositoryReleasePages(pageSize, prerelease, tagPrefix, fetch = { page ->
            githubRequest(config, "releases?per_page=$pageSize&page=$page", beforeRequest)
        }, select = select)
    }

    // GitHub's latest download link follows the designated release, not list order.
    internal suspend fun getLatestRepositoryRelease(repoUrl: String): APIResponse<GitHubRelease> =
        githubRequest(parseRepoUrl(repoUrl), "releases/latest")

    suspend fun getRepositoryReleaseByTag(
        repoUrl: String,
        tag: String,
        beforeRequest: (suspend () -> Unit)? = null,
    ): APIResponse<GitHubRelease> {
        val config = runCatching { parseRepoUrl(repoUrl) }
            .getOrElse { return APIResponse.Failure(APIFailure(it, null)) }
        return githubRequest(config, "releases/tags/${Uri.encode(tag)}", beforeRequest)
    }

    suspend fun getContributors(): APIResponse<List<ReVancedGitRepository>> {
        val config = repoConfig()
        return when (val response = githubRequest<List<GitHubContributor>>(config, "contributors")) {
            is APIResponse.Success -> {
                val contributors = response.data.map {
                    ReVancedContributor(username = it.login, avatarUrl = it.avatarUrl)
                }
                APIResponse.Success(
                    listOf(
                        ReVancedGitRepository(
                            name = config.name,
                            url = config.htmlUrl,
                            contributors = contributors
                        )
                    )
                )
            }

            is APIResponse.Error -> APIResponse.Error(response.error)
            is APIResponse.Failure -> APIResponse.Failure(response.error)
        }
    }

    suspend fun getAssetFromPullRequest(owner: String, repo: String, pullRequestNumber: String): ReVancedAsset {
        suspend fun getPullWithRun(
            pullRequestNumber: String,
            config: RepoConfig
        ): GitHubActionRun {
            val pull = githubRequest<GitHubPullRequest>(config, "pulls/$pullRequestNumber")
                .successOrThrow("PR #$pullRequestNumber")

            val targetSha = pull.head.sha

            var page = 1
            while (true) {
                val actionsRuns = githubRequest<GitHubActionRuns>(
                    config,
                    "actions/runs?per_page=100&page=$page"
                ).successOrThrow("Workflow runs for PR #$pullRequestNumber (page $page)")

                val match = actionsRuns.workflowRuns.firstOrNull { it.headSha == targetSha }
                if (match != null) return match

                if (actionsRuns.workflowRuns.isEmpty())
                    throw Exception("No GitHub Actions run found for PR #$pullRequestNumber with SHA $targetSha")

                page++
            }
        }

        val config = RepoConfig(
            owner = owner,
            name = repo,
            apiBase = "https://api.github.com/repos/$owner/$repo",
            htmlUrl = "https://github.com/$owner/$repo"
        )

        val currentRun = getPullWithRun(pullRequestNumber, config)

        val artifacts = githubRequest<GitHubActionRunArtifacts>(
            config,
            "actions/runs/${currentRun.id}/artifacts"
        )
            .successOrThrow("PR artifacts for PR #$pullRequestNumber")
            .artifacts

        val artifact = artifacts.firstOrNull()
            ?: throw Exception("The lastest commit in this PR didn't have any artifacts. Did the GitHub action run correctly?")

        return ReVancedAsset(
            downloadUrl = artifact.archiveDownloadUrl,
            createdAt = Instant.parse(artifact.createdAt).toLocalDateTime(TimeZone.UTC),
            pageUrl = "${config.htmlUrl}/pull/$pullRequestNumber",
            description = currentRun.displayTitle,
            version = currentRun.headSha
        )
    }
}

fun <T> APIResponse<T>.successOrThrow(context: String): T {
    return when (this) {
        is APIResponse.Success -> data
        is APIResponse.Error -> throw Exception("Failed fetching $context: ${error.message}", error)
        is APIResponse.Failure -> throw Exception("Failed fetching $context: ${error.message}", error)
    }
}

private const val MANAGER_REPO_URL = "https://github.com/Jman-Github/Universal-Patch-Manager"
