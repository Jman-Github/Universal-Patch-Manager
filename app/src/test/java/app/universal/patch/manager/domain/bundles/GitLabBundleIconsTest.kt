package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.domain.manager.GitLabBundleToken
import app.universal.patch.manager.network.service.GitLabBundleRedirects
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class GitLabBundleIconsTest {
    private val origin = "https://gitlab.example:9443"
    private val token = GitLabBundleToken(origin, "icon-test-only")
    private val source = RepositoryReleaseSource.GitLab("team/sub/project", origin)
    private val project = "$origin/api/v4/projects/team%2Fsub%2Fproject"
    private val file = "$project/repository/files/patches-bundle.png?ref=feat%2Ftv"
    private val metadata = """{"visibility":"private","default_branch":"feat/tv",
        "avatar_url":"https://elsewhere.example/avatar?signature=private"}"""
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGMQVDL+DwACFAFmBODefwAAAABJRU5ErkJggg=="

    private fun image(content: String = png) =
        """{"encoding":"base64","size":${Base64.getDecoder().decode(content).size},"content":"$content"}"""

    private fun client(reply: (Request) -> Response) = HttpClient(OkHttp) {
        followRedirects = false
        install(GitLabBundleRedirects)
        engine { config {
            followRedirects(false)
            followSslRedirects(false)
            addInterceptor(Interceptor { reply(it.request()) })
        } }
    }

    private fun Request.answer(body: String = "", code: Int = 200, location: String? = null) =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .apply { location?.let { header("Location", it) } }.body(body.toResponseBody()).build()

    @Test fun privateProjectGivesCoilOnlyLocalPngDataAndDoesNotAuthorizeStorage() = runBlocking {
        val storage = "https://storage.example/image?signature=fixture"
        val requests = mutableListOf<Request>()
        var configured = true
        client { request ->
            requests += request
            when (request.url.toString()) {
                project -> request.answer(metadata)
                file -> request.answer(code = 302, location = storage)
                storage -> request.answer(image())
                else -> request.answer(code = 404)
            }
        }.use { client ->
            val icons = GitLabBundleIcons(Json, client) { token.takeIf { configured } }
            val icon = requireNotNull(icons.resolve(source))
            assertEquals("data:image/png;base64,$png", icon.url)
            assertNull(icon.avatar)
            assertNull(icon.issue)
            assertSame(icon, icons.resolve(source))
            configured = false
            assertNull(icons.resolve(source))
            assertEquals(listOf(project, file, storage), requests.map { it.url.toString() })
            assertEquals(listOf("Bearer icon-test-only", "Bearer icon-test-only", null),
                requests.map { it.header("Authorization") })
        }
    }

    @Test fun encodedWebProjectUsesOneApiEncodingAndSharesTheLiteralIcon() = runBlocking {
        val requests = mutableListOf<String>()
        val api = "$origin/api/v4/projects/team%2Frev.patches"
        val endpoint = "$origin/team/rev%2Epatches/-/raw/main/patches.json"
        client { request ->
            requests += request.url.toString()
            request.answer(if (requests.size == 1) metadata else image())
        }.use { client ->
            val icons = GitLabBundleIcons(Json, client) { token }
            val parsed = RepositoryReleaseSourceParser.parse(endpoint) as RepositoryReleaseSource.GitLab
            val icon = requireNotNull(icons.resolve(parsed))
            assertTrue(icon.hasImage)
            assertEquals(listOf(api, "$api/repository/files/patches-bundle.png?ref=feat%2Ftv"), requests)
            assertSame(icon, icons.resolve(RepositoryReleaseSource.GitLab("team/rev.patches", origin)))
            val root = RepositoryReleaseSourceParser.parse(endpoint.substringBefore("/-/")) as RepositoryReleaseSource.Forgejo
            assertSame(icon, icons.resolve(requireNotNull(root.asGitLab())))
            assertEquals(2, requests.size)
        }
        assertNull(RepositoryReleaseSourceParser.parse(endpoint.replace("rev%2E", "rev%2F")))
        assertNull(RepositoryReleaseSourceParser.parse(endpoint.replace("rev%2E", "rev%5C")))
    }

    @Test fun unconfiguredSourcesAndPublicProjectsKeepThePublicLookup() = runBlocking {
        val requests = mutableListOf<Request>()
        client { request ->
            requests += request
            request.answer("""{"visibility":"public","default_branch":"main"}""")
        }.use { client ->
            val icons = GitLabBundleIcons(Json, client) { token }
            assertNull(GitLabBundleIcons(Json, client) { null }.resolve(source))
            assertNull(icons.resolve(source.copy(origin = "https://gitlab.example")))
            assertNull(icons.resolve(source.copy(origin = "http://gitlab.example:9443")))
            assertTrue(requests.isEmpty())
            assertNull(icons.resolve(source))
            assertEquals(project, requests.single().url.toString())
        }
    }

    @Test fun missingFileOnNumericProjectIsNotALookupFailure() = runBlocking {
        val requests = mutableListOf<String>()
        client { request ->
            requests += request.url.toString()
            if (requests.size == 1) request.answer(metadata) else request.answer(code = 404)
        }.use { client ->
            val icons = GitLabBundleIcons(Json, client) { token }
            val icon = requireNotNull(icons.resolve(RepositoryReleaseSource.GitLab("42", origin)))
            assertEquals(BundleIconIssue.NotProvided, icon.issue)
            assertFalse(icon.hasImage)
            assertEquals(listOf("$origin/api/v4/projects/42", file.replace(project, "$origin/api/v4/projects/42")), requests)
        }
    }

    @Test fun replacingTheTokenInvalidatesBothCachedFailuresAndPrivateImages() = runBlocking {
        var active = GitLabBundleToken(origin, "invalid")
        val requests = mutableListOf<String>()
        client { request ->
            requests += request.url.toString()
            when {
                request.header("Authorization") != "Bearer ${token.value}" -> request.answer(code = 403)
                request.url.toString() == project -> request.answer(metadata)
                else -> request.answer(image())
            }
        }.use { client ->
            // DataStore returns a new wrapper for each read of the same credential.
            val icons = GitLabBundleIcons(Json, client) { GitLabBundleToken(origin, active.value, active.generation) }
            val failure = requireNotNull(icons.resolve(source))
            assertFalse(failure.hasImage)
            assertSame(failure, icons.resolve(source))
            active = token
            val success = requireNotNull(icons.resolve(source))
            assertEquals("data:image/png;base64,$png", success.url)
            assertSame(success, icons.resolve(source))
            active = GitLabBundleToken(origin, "unauthorized")
            assertFalse(requireNotNull(icons.resolve(source)).hasImage)
            assertEquals(listOf(project, project, project, file, project, project), requests)
        }
    }

    @Test fun removingTheTokenDuringTheFileRequestDiscardsThePrivateImage() = runBlocking {
        var active: GitLabBundleToken? = token
        client { request ->
            if (request.url.toString() == project) request.answer(metadata) else {
                active = null
                request.answer(image())
            }
        }.use { client ->
            val icons = GitLabBundleIcons(Json, client) { active }
            assertEquals(BundleIconIssue.LookupFailed, icons.resolve(source)?.issue)
            assertNull(icons.resolve(source))
        }
    }

    @Test fun removingTheCredentialAfterMetadataStopsBeforeThePrivateFile() = runBlocking {
        var configured = true
        val requests = mutableListOf<String>()
        client { request ->
            requests += request.url.toString()
            configured = false
            request.answer(metadata)
        }.use { client ->
            val icons = GitLabBundleIcons(Json, client) { token.takeIf { configured } }
            assertEquals(BundleIconIssue.LookupFailed, icons.resolve(source)?.issue)
            assertEquals(listOf(project), requests)
        }
    }

    @Test fun publicProjectWithMembersOnlyRepositoryDoesNotExposeItsImageUrl() = runBlocking {
        val restricted = """{"visibility":"public","repository_access_level":"private","default_branch":"feat/tv"}"""
        client { request ->
            request.answer(if (request.url.toString() == project) restricted else image())
        }.use { client ->
            val icon = requireNotNull(GitLabBundleIcons(Json, client) { token }.resolve(source))
            assertEquals("data:image/png;base64,$png", icon.url)
            assertNull(icon.avatar)
        }
    }

    @Test fun rejectsOversizedResponsesEvenWithoutLengthAndRejectsUnusableImages() = runBlocking {
        val oversizedDimensions = Base64.getDecoder().decode(png).apply { this[16] = 1 }
        val invalid = listOf(
            image() + " ".repeat(800 * 1024),
            image(Base64.getEncoder().encodeToString(oversizedDimensions)),
            image(Base64.getEncoder().encodeToString(ByteArray(64)))
        )
        for (body in invalid) {
            client { request ->
                request.answer(if (request.url.toString() == project) metadata else body)
            }.use { client ->
                val icon = requireNotNull(GitLabBundleIcons(Json, client) { token }.resolve(source))
                assertFalse(icon.hasImage)
                assertEquals(BundleIconIssue.LookupFailed, icon.issue)
            }
        }
    }
}
