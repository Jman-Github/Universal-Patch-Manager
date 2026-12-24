package app.universal.patch.manager.network.api

import app.universal.patch.manager.network.dto.GitHubRelease
import app.universal.patch.manager.network.utils.APIFailure
import app.universal.patch.manager.network.utils.APIResponse

/** Page size controls request size, not how far back a compatible asset may be found. */
internal suspend fun <T : Any> scanRepositoryReleasePages(
    pageSize: Int, prerelease: Boolean?, tagPrefix: String?,
    fetch: suspend (Int) -> APIResponse<List<GitHubRelease>>,
    select: suspend (List<GitHubRelease>) -> T?,
): APIResponse<T?> {
    require(pageSize in 1..100)
    val seen = mutableSetOf<String>()
    var page = 1
    while (true) {
        val rows = when (val response = fetch(page)) {
            is APIResponse.Success -> response.data
            is APIResponse.Error -> return APIResponse.Error(response.error)
            is APIResponse.Failure -> return APIResponse.Failure(response.error)
        }
        val fresh = rows.filter { seen.add(it.tagName) }
        if (fresh.isEmpty() && rows.size >= pageSize) {
            return APIResponse.Failure(APIFailure(IllegalStateException("Repository release feed repeated a page"), null))
        }
        val eligible = fresh.filter { !it.draft && (prerelease == null || it.prerelease == prerelease) &&
            (tagPrefix == null || it.tagName.startsWith(tagPrefix)) }
        if (eligible.isNotEmpty()) select(eligible)?.let { return APIResponse.Success(it) }
        if (rows.size < pageSize) return APIResponse.Success(null)
        page++
    }
}
