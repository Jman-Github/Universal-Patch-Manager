package app.universal.patch.manager.network.api

import app.universal.patch.manager.network.dto.GitHubRelease
import app.universal.patch.manager.network.utils.APIFailure
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.util.isManagerReleaseAfter

private const val RELEASES_PER_PAGE = 30

private val managerVersionAffixes = Regex("^v|-(?:LITE|FULL)$", RegexOption.IGNORE_CASE)
private val managerReleaseVersion = Regex("""(\d{1,3})\.(\d{1,2})\.(\d{1,2})(?:-(dev)(?:\.(\d{1,3}))?)?""")

internal fun isManagerVersionUpdate(currentVersion: String, candidateVersion: String): Boolean {
    val current = currentVersion.replace(managerVersionAffixes, "")
    val candidate = candidateVersion.replace(managerVersionAffixes, "")
    if (candidate == current) return false

    // Android allows equal codes. For unfamiliar tags, keep the existing name comparison.
    val currentCode = managerReleaseCode(current) ?: return true
    val candidateCode = managerReleaseCode(candidate) ?: return true
    return candidateCode >= currentCode
}

// Match androidVersionCode in app/build.gradle.kts for the stable and dev tags we publish.
private fun managerReleaseCode(version: String): Int? {
    val (major, minor, patch, dev, number) = managerReleaseVersion.matchEntire(version)?.destructured ?: return null
    if (major.toInt() > 209) return null
    val ordinal = when {
        dev.isEmpty() -> 999
        number.isEmpty() -> 0
        else -> number.toInt().takeIf { it <= 998 } ?: return null
    }
    return (major.toInt() * 10_000_000 + minor.toInt() * 100_000 + patch.toInt() * 1_000 + ordinal)
        .takeIf { it > 0 }
}

internal suspend fun <T : Any> findManagerReleaseAsset(
    includePrerelease: Boolean,
    publishedAfterMillis: Long?,
    fetch: suspend (String) -> APIResponse<List<GitHubRelease>>,
    selectAsset: (GitHubRelease) -> T?,
): APIResponse<T> {
    val seenFullPages = mutableSetOf<List<String>>()
    var page = 1
    while (true) {
        val releases = when (val response = fetch("releases?per_page=$RELEASES_PER_PAGE&page=$page")) {
            is APIResponse.Success -> response.data
            is APIResponse.Error -> return APIResponse.Error(response.error)
            is APIResponse.Failure -> return APIResponse.Failure(response.error)
        }
        try {
            for (release in releases) {
                if (release.draft || (!includePrerelease && release.prerelease)) continue
                if (!isManagerReleaseAfter(release.publishedAt, publishedAfterMillis)) continue
                val asset = selectAsset(release) ?: continue
                return APIResponse.Success(asset)
            }
        } catch (e: Exception) {
            return APIResponse.Failure(APIFailure(e, null))
        }
        if (releases.size < RELEASES_PER_PAGE) break
        // A repeated page is not proof that no update exists. Surface the incomplete lookup.
        if (!seenFullPages.add(releases.map { it.tagName })) {
            return APIResponse.Failure(APIFailure(IllegalStateException("Manager release feed repeated a page"), null))
        }
        page++
    }
    val noMatch = IllegalStateException("No compatible manager release asset found for this device ABI")
    return APIResponse.Failure(APIFailure(noMatch, null))
}
