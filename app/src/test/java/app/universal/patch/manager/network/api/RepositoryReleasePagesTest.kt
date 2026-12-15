package app.universal.patch.manager.network.api

import app.universal.patch.manager.network.dto.GitHubAsset
import app.universal.patch.manager.network.dto.GitHubRelease
import app.universal.patch.manager.network.utils.*
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class RepositoryReleasePagesTest {
    @Test fun unrelatedReleasesDoNotHideTheBundleOrFetchPastIt() = runBlocking {
        val bundle = GitHubAsset("patches.mpp", "bundle")
        val page1 = List(50) { GitHubRelease("stable-$it", assets = listOf(GitHubAsset("notes.txt", "notes"))) }
        val found = GitHubRelease("usable", assets = listOf(bundle))
        val pages = mutableListOf<Int>()
        val result = scanRepositoryReleasePages(50, false, null, fetch = { page ->
            pages += page
            APIResponse.Success(when (page) {
                1 -> page1
                2 -> listOf(found.copy(tagName = "draft", draft = true), found.copy(tagName = "preview", prerelease = true), found) + page1.take(47)
                else -> error("unnecessary page $page")
            })
        }) { rows -> rows.firstOrNull { bundle in it.assets }?.tagName }
        assertEquals("usable", result.getOrThrow())
        assertEquals(listOf(1, 2), pages)
    }

    @Test fun overlappingPagesDoNotDuplicateHistoryOrFilterOutOlderTags() = runBlocking {
        val labels = mutableListOf<String>()
        val pages = listOf(listOf("m-v3", "other", "m-v2"), listOf("m-v2", "m-v1"))
        val end = scanRepositoryReleasePages<Unit>(3, null, "m-v", fetch = { index ->
            APIResponse.Success(pages[index - 1].map { GitHubRelease(it) })
        }) { rows -> labels += rows.map { it.tagName }; null }
        assertNull(end.getOrThrow())
        assertEquals(listOf("m-v3", "m-v2", "m-v1"), labels)
    }

    @Test fun aCyclicFullFeedFailsEvenIfEveryReleaseIsFilteredOut() = runBlocking {
        val pages = mutableListOf<Int>()
        val result = scanRepositoryReleasePages<Unit>(2, false, null, fetch = { page ->
            pages += page
            check(page <= 3)
            APIResponse.Success(List(2) { GitHubRelease("preview-${page % 2}-$it", prerelease = true) })
        }) { error("no stable releases") }
        assertIs<APIResponse.Failure<Unit?>>(result)
        assertEquals(listOf(1, 2, 3), pages)
    }

    @Test fun aLaterHttpErrorIsNotExhaustion() = runBlocking {
        val failure = APIError(HttpStatusCode.Forbidden, "rate limited")
        val result = scanRepositoryReleasePages<Unit>(1, null, null, fetch = { page ->
            if (page == 1) APIResponse.Success(listOf(GitHubRelease("v1"))) else APIResponse.Error(failure)
        }) { null }
        assertSame(failure, assertIs<APIResponse.Error<Unit?>>(result).error)
    }
}
