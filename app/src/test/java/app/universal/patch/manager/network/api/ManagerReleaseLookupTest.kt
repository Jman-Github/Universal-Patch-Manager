package app.universal.patch.manager.network.api

import app.universal.patch.manager.network.dto.GitHubAsset
import app.universal.patch.manager.network.dto.GitHubRelease
import app.universal.patch.manager.network.utils.APIError
import app.universal.patch.manager.network.utils.APIFailure
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.network.utils.getOrThrow
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ManagerReleaseLookupTest {
    private val stable = GitHubRelease(
        tagName = "v1", publishedAt = "2025-01-01T00:00:00Z",
        assets = listOf(GitHubAsset("manager.apk", "fake-asset")),
    )
    private val preview = stable.copy(tagName = "v2-dev", prerelease = true)

    private class FakeReleases(val respond: (Int, Int) -> APIResponse<List<GitHubRelease>>) {
        val pages = mutableListOf<Int>()

        fun fetch(path: String): APIResponse<List<GitHubRelease>> {
            val match = requireNotNull(Regex("""releases\?per_page=(\d+)&page=(\d+)""").matchEntire(path))
            val (size, page) = match.destructured
            check(page.toInt() == pages.size + 1) { "Out-of-order page $page" }
            pages += page.toInt()
            return respond(page.toInt(), size.toInt())
        }
    }

    private suspend fun lookup(fake: FakeReleases, includePrerelease: Boolean = false) =
        findManagerReleaseAsset(includePrerelease, publishedAfterMillis = 0L, fetch = fake::fetch) { release ->
            release.assets.firstOrNull { it.name == "manager.apk" }?.let { release.tagName }
        }

    @Test
    fun stableAfterFullPageOfPrereleases() = runBlocking {
        val fake = FakeReleases { page, size ->
            APIResponse.Success(when (page) {
                1 -> List(size) { preview }
                2 -> listOf(stable.copy(draft = true, tagName = "draft"),
                    stable.copy(publishedAt = "1970-01-01T00:00:00Z", tagName = "old"),
                    stable.copy(assets = emptyList()), stable, stable.copy(tagName = "older"))
                else -> error("Unexpected page $page")
            })
        }
        assertEquals("v1", lookup(fake).getOrThrow())
        assertEquals(listOf(1, 2), fake.pages)
    }

    @Test
    fun olderStableOnPageTwoRemainsAvailableForChangelogsButIsNotAnUpdate() = runBlocking {
        val fake = FakeReleases { page, _ ->
            APIResponse.Success(when (page) {
                1 -> List(30) { preview.copy(tagName = "v2.0.0-dev.${30 - it}") }
                2 -> listOf(stable.copy(tagName = "v1.9.0"))
                else -> error("Unexpected page $page")
            })
        }
        val latest = findManagerReleaseAsset(false, null, fake::fetch) { it.tagName }.getOrThrow()
        assertEquals(listOf(1, 2), fake.pages)
        assertEquals("v1.9.0", latest)
        assertFalse(isManagerVersionUpdate("v2.0.0-dev.30", latest))
    }

    @Test
    fun managerUpdatesFollowAndroidReleaseOrder() {
        assertFalse(isManagerVersionUpdate("2.0.0-dev.30", "v2.0.0-dev.9"))
        assertFalse(isManagerVersionUpdate("2.0.0", "v2.0.0-dev.998"))
        assertTrue(isManagerVersionUpdate("2.0.0-dev.9", "v2.0.0-dev.30"))
        assertTrue(isManagerVersionUpdate("2.0.0-dev.30", "v2.0.0"))
        assertTrue(isManagerVersionUpdate("2.0.0", "v2.0.1-dev.1"))
        assertTrue(isManagerVersionUpdate("2.0.0-dev.0", "v2.0.0-dev"))
    }

    @Test
    fun legacyProfilesNormalizeAndUnknownVersionsKeepChangeDetection() {
        assertFalse(isManagerVersionUpdate("2.0.0-FULL", "v2.0.0-LITE"))
        assertFalse(isManagerVersionUpdate("2.0.0-dev.30-lite", "v1.9.0-FULL"))
        assertTrue(isManagerVersionUpdate("2.0.0-dev.30-LITE", "v2.0.0-FULL"))
        assertFalse(isManagerVersionUpdate("custom", "vcustom"))
        assertTrue(isManagerVersionUpdate("custom", "v1.9.0"))
        assertTrue(isManagerVersionUpdate("2.0.0", "nightly"))
        assertTrue(isManagerVersionUpdate("2.0.0", "v1.9.0-dev.999"))
    }

    @Test
    fun prereleaseChannelStopsAtFirstEligibleRelease() = runBlocking {
        val fake = FakeReleases { page, size ->
            check(page == 1) { "Unexpected page $page" }
            APIResponse.Success(List(size) { preview })
        }
        assertEquals("v2-dev", lookup(fake, includePrerelease = true).getOrThrow())
        assertEquals(listOf(1), fake.pages)
    }

    @Test
    fun shortOrEmptyFinalPageWithoutMatchReportsNoAsset() = runBlocking {
        for (lastPage in listOf(emptyList(), listOf(preview))) {
            val fake = FakeReleases { page, size ->
                APIResponse.Success(when (page) {
                    1 -> List(size) { preview }
                    2 -> lastPage
                    else -> error("Unexpected page $page")
                })
            }
            val failure = assertIs<APIResponse.Failure<String>>(lookup(fake))
            assertEquals("No compatible manager release asset found for this device ABI", failure.error.message)
            assertEquals(listOf(1, 2), fake.pages)
        }
    }

    @Test
    fun repeatedFullPagesStopWithoutMistakingAnIncompleteFeedForNoUpdate() = runBlocking {
        val fake = FakeReleases { page, size ->
            check(page <= 3) { "Requested another page after the feed repeated" }
            val firstTag = if (page == 2) "other" else "first"
            APIResponse.Success(List(size) { preview.copy(tagName = "$firstTag-$it") })
        }
        val failure = assertIs<APIResponse.Failure<String>>(lookup(fake))
        assertEquals("Manager release feed repeated a page", failure.error.message)
        assertEquals(listOf(1, 2, 3), fake.pages)
    }

    @Test
    fun laterPageErrorsAreNotReportedAsNoMatch() = runBlocking {
        val httpError = APIError(HttpStatusCode.Forbidden, "rate limited")
        val failure = APIFailure(IllegalStateException("offline"), null)
        val errors = listOf(APIResponse.Error<List<GitHubRelease>>(httpError), APIResponse.Failure(failure))
        for (error in errors) {
            val fake = FakeReleases { page, size -> if (page == 1) APIResponse.Success(List(size) { preview }) else error }
            val response = lookup(fake)
            when (error) {
                is APIResponse.Error -> assertSame(httpError, assertIs<APIResponse.Error<String>>(response).error)
                is APIResponse.Failure -> assertSame(failure, assertIs<APIResponse.Failure<String>>(response).error)
                is APIResponse.Success -> error("Not an error fixture")
            }
            assertEquals(listOf(1, 2), fake.pages)
        }
    }
}
