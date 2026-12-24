package app.universal.patch.manager.network.service

import app.universal.patch.manager.domain.manager.GitLabBundleToken
import app.universal.patch.manager.network.utils.APIError
import app.universal.patch.manager.network.utils.getOrThrow
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.header
import io.ktor.client.request.url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GitLabBundleAccessTest {
    @get:Rule val folder = TemporaryFolder()
    private val origin = "https://gitlab.example:9443"
    private val raw = "$origin/group/sub/patches/-/raw/feat%2Ftv/dir%20one/bundle.json"
    private val api = "$origin/api/v4/projects/group%2Fsub%2Fpatches/repository/files/dir%20one%2Fbundle.json/raw?ref=feat%2Ftv&lfs=true"
    private val asset = "$origin/group/sub/patches/-/releases/v1/downloads/bundles/patches.mpp"
    private val releaseApi = "$origin/api/v4/projects/group%2Fsub%2Fpatches/releases/v1/downloads/bundles/patches.mpp"
    private val token = GitLabBundleToken(origin, "test-only")

    @Test fun translatesOnlyFileAndReleaseApiRoutesOnTheExactOrigin() {
        assertEquals(api, gitLabApiUrl(raw, origin))
        assertEquals(releaseApi, gitLabApiUrl(asset, origin))
        val versions = "$origin/api/v4/projects/group%2Fpatches/releases?per_page=100&page=2"
        assertEquals(versions, gitLabApiUrl(versions, origin))
        for (other in listOf("http://gitlab.example:9443", "https://gitlab.example", "https://gitlab.example.evil:9443",
            "https://user@gitlab.example:9443", "https://gitlab.com")) {
            assertNull(gitLabApiUrl(raw.replace(origin, other), origin))
        }
        assertNull(gitLabApiUrl("$origin/users/sign_in", origin))
        for (invalid in listOf("http://example.org", "https://example.org/path", "https://user@example.org", "https://example.org?x")) {
            assertNull(gitLabOrigin(invalid))
        }
        assertEquals("https://gitlab.com", gitLabOrigin("HTTPS://GitLab.com:443/"))
    }

    @Test fun webProjectComponentsCannotChangeNamespaceDuringApiTranslation() {
        assertEquals(api, gitLabApiUrl(raw.replace("patches", "p%61tches"), origin))
        assertEquals(api, gitLabApiUrl(api, origin))
        for (separator in listOf("%2F", "%5C")) {
            val alternate = raw.replace("sub/patches", "sub${separator}patches")
            assertNull(gitLabApiUrl(alternate, origin))
            assertThrows(IllegalArgumentException::class.java) {
                gitLabBundleInputUri(alternate, "gitlab.example", alternate.removePrefix(origin))
            }
        }
    }

    @Test fun webRawTranslationDistinguishesBranchesAndTagsWithTheSameName() {
        for (kind in listOf("heads", "tags")) {
            assertEquals(api.replace("ref=feat", "ref=refs%2F$kind%2Ffeat"),
                gitLabApiUrl("$raw?ref_type=$kind", origin))
        }
        assertNull(gitLabApiUrl("$raw?ref_type=tags&ref_type=heads", origin))
        assertNull(gitLabApiUrl("$raw?ref_type=other", origin))
    }

    @Test fun importChecksTheCanonicalBundlePathBeforeChangingTheAuthority() {
        val path = "/group/repo/%2D/raw/main/bundle.json"
        val input = "http://gitlab.example:9080$path"
        val uri = gitLabBundleInputUri(input, "gitlab.example", path)
        assertEquals("http", uri?.scheme)
        assertEquals("gitlab.example:9080", uri?.rawAuthority)
        assertTrue(runCatching {
            gitLabBundleInputUri(input.replace("://", "://user@"), "gitlab.example", path)
        }.isFailure)
        assertTrue(runCatching {
            gitLabBundleInputUri("$input?private%5Ftoken=mock", "gitlab.example", path)
        }.isFailure)
        assertNull(gitLabBundleInputUri("https://other.example/bundle.json", "other.example", "/bundle.json"))
    }

    private fun client(block: (Request) -> Response) = HttpClient(OkHttp) {
        followRedirects = false
        install(GitLabBundleRedirects)
        engine { config {
            followRedirects(false); followSslRedirects(false)
            addInterceptor(Interceptor { block(it.request()) })
        } }
    }

    private fun Request.answer(code: Int = 200, body: String = "ok", location: String? = null) =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(code).message("response")
            .apply { location?.let { header("Location", it) } }.body(body.toResponseBody()).build()

    @Test fun servesPrivateManifestAndArtifactWithoutLeakingTheHeaderThroughRedirects() = runBlocking {
        val cdn = "https://storage.example/private"
        val returned = "$origin/api/v4/projects/12/download"
        client { req ->
            when (req.url.toString()) {
                api -> { assertEquals("Bearer test-only", req.header("Authorization")); req.answer(body = "manifest") }
                releaseApi -> { assertEquals("Bearer test-only", req.header("Authorization")); req.answer(302, location = cdn) }
                cdn -> { assertNull(req.header("Authorization")); req.answer(307, location = returned) }
                returned -> { assertNull(req.header("Authorization")); req.answer(body = "patches") }
                else -> throw AssertionError("Unexpected request")
            }
        }.use { client ->
            val service = HttpService(Json, client)
            val bundles = BundleHttp(service, service) { token }
            assertEquals("manifest", bundles.request<String>(raw).getOrThrow())
            val file = folder.newFile()
            bundles.download(asset, file, null)
            assertEquals("patches", file.readText())
        }
    }

    @Test fun switchingToMeteredDuringProbeStopsThePayloadAndPreservesTheFile() = runBlocking {
        for (configured in listOf(false, true)) for (parallel in listOf(false, true)) {
            var metered = false
            val requests = mutableListOf<String>()
            client { request ->
                requests += request.method
                metered = true
                request.answer().newBuilder().apply {
                    if (parallel) { header("Accept-Ranges", "bytes"); header("Content-Length", "2097152") }
                }.build()
            }.use { client ->
                val service = HttpService(Json, client)
                val bundles = BundleHttp(service, service) { token.takeIf { configured } }
                val file = folder.newFile().apply { writeText("previous") }
                val failure = runCatching { bundles.download(asset, file, null) { check(!metered) { "metered" } } }.exceptionOrNull()
                assertEquals("metered", failure?.message)
                assertEquals(listOf("HEAD"), requests)
                assertEquals("previous", file.readText())
            }
        }
    }

    private suspend fun checkRestoreRedirect(phase: String, stop: Boolean) {
        val entry = "https://github.example/download"
        val storage = "https://cdn.example/file"
        val target = folder.newFile().apply { writeText("previous") }
        val requests = mutableListOf<String>()
        var metered = false
        val policy: suspend () -> Unit = { check(!metered) { "metered" } }
        client { request ->
            val url = request.url.toString()
            requests += url
            when (url) {
                entry -> { metered = stop; request.answer(302, location = storage) }
                storage -> request.answer(body = "new")
                else -> error("Unexpected destination")
            }
        }.use { guarded ->
            val result = client { error("Guarded request sent on the public client") }.use { public ->
                val service = HttpService(Json, public, guardedClient = guarded)
                runCatching {
                    if (phase == "metadata") {
                        service.request<String>(beforeRequest = policy) { url(entry) }.getOrThrow()
                    } else {
                        service.downloadToFile(target, threads = 1, beforeRequest = policy, builder = { url(entry) })
                        target.readText()
                    }
                }
            }
            if (stop) {
                assertEquals(listOf(entry), requests)
                assertTrue(result.isFailure)
                assertEquals("previous", target.readText())
            } else {
                assertEquals("new", result.getOrThrow())
                assertEquals(listOf(entry, storage), requests)
            }
        }
    }

    @Test fun publicBundleDownloadRechecksMeteredAtStorageRedirect() = runBlocking {
        val target = folder.newFile().apply { writeText("old") }
        val requests = mutableListOf<String>()
        var metered = false
        fun answerHop(request: Request): Response {
            requests += request.url.host
            assertNull(request.header("Authorization"))
            return if (request.url.host == "github.com") {
                metered = true
                request.answer(302, location = "https://cdn.example/file")
            } else request.answer(body = "new")
        }
        HttpClient(OkHttp) { engine { config { addInterceptor(Interceptor { answerHop(it.request()) }) } } }.use { public ->
            client(::answerHop).use { guarded ->
                val bundles = BundleHttp(HttpService(Json, public, guardedClient = guarded), HttpService(Json, guarded)) {
                    error("unexpected store access")
                }
                val result = runCatching {
                    bundles.download("https://github.com/example/project/releases/download/v1/file", target, null) {
                        check(!metered) { "metered" }
                    }
                }
                assertEquals("unchecked public payload redirect", listOf("github.com"), requests)
                assertTrue(result.isFailure)
                assertEquals("old", target.readText())
            }
        }
    }

    @Test fun guardedPrivatePullAndRunMetadataFollowRepositoryRenames() = runBlocking {
        for (route in listOf("pulls/42", "actions/runs?per_page=100&page=1", "actions/runs/17/artifacts")) {
            val urls = listOf("https://api.github.com/repos/example/old/$route",
                "https://api.github.com/repositories/123/$route", "https://api.github.com/user",
                "https://api.github.com/repositories/123/$route", "https://cdn.example/$route")
            val sent = mutableListOf<Boolean>()
            client { request ->
                assertEquals(urls[sent.size], request.url.toString())
                sent += request.header("Authorization") != null
                if (sent.size == urls.size) request.answer() else request.answer(301, location = urls[sent.size])
            }.use { guarded ->
                val service = HttpService(Json, guarded, guardedClient = guarded)
                kotlinx.coroutines.withContext(CatalogRequestPolicy { null }) {
                    service.request<String> {
                        url(urls.first())
                        header("Authorization", "synthetic")
                    }.getOrThrow()
                }
            }
            assertEquals(route, listOf(true, true, false, false, false), sent)
        }
    }

    @Test fun guardedGitHubReleaseRedirectKeepsAuthOnlyOnTheApiOrigin() = runBlocking {
        val urls = listOf(
            "https://api.github.com/repos/example/old/releases?per_page=20&page=1",
            "https://api.github.com/repositories/123/releases?per_page=20&page=1",
            "https://api.github.com/repos/example/renamed/releases/tags/v1",
            "https://cdn.example/repositories/123/releases",
            "https://api.github.com/repositories/123/releases"
        )
        val sent = mutableListOf<Boolean>()
        client { request ->
            assertEquals(urls[sent.size], request.url.toString())
            sent += request.header("Authorization") != null
            if (sent.size == urls.size) request.answer() else request.answer(301, location = urls[sent.size])
        }.use { guarded ->
            val service = HttpService(Json, guarded, guardedClient = guarded)
            service.request<String>(beforeRequest = {}) {
                url(urls.first())
                header("Authorization", "synthetic")
            }.getOrThrow()
        }
        assertEquals(listOf(true, true, true, false, false), sent)
    }

    @Test fun restoreMetadataStopsBeforeMeteredRedirect() = runBlocking { checkRestoreRedirect("metadata", true) }
    @Test fun restorePayloadStopsBeforeMeteredRedirect() = runBlocking { checkRestoreRedirect("payload", true) }
    @Test fun restoreAllowsUnmeteredRedirects() = runBlocking {
        checkRestoreRedirect("metadata", false)
        checkRestoreRedirect("payload", false)
    }

    @Test fun meteredSwitchOnSecondRedirectStopsProbeAndPayloadBeforeStorage() = runBlocking {
        val moved = "$origin/api/v4/projects/12/releases/v1/downloads/moved.mpp"
        val storage = "https://storage.example/object?signature=fixture"
        for (configured in listOf(false, true)) for (phase in listOf("HEAD", "range", "payload")) {
            val entry = if (configured) releaseApi else asset
            var metered = false
            val requests = mutableListOf<String>()
            client { request ->
                val url = request.url.toString()
                requests += url
                val kind = when {
                    request.method == "HEAD" -> "HEAD"
                    request.header("Range") != null -> "range"
                    else -> "payload"
                }
                when {
                    url == entry && kind == phase -> request.answer(302, location = moved)
                    url == moved -> {
                        assertEquals(phase, kind)
                        assertEquals(if (configured) "Bearer test-only" else null, request.header("Authorization"))
                        metered = true
                        request.answer(307, location = storage)
                    }
                    else -> request.answer()
                }
            }.use { client ->
                val service = HttpService(Json, client)
                val bundles = BundleHttp(service, service) { token.takeIf { configured } }
                val file = folder.newFile().apply { writeText("previous") }
                val failure = runCatching {
                    bundles.download(asset, file, null) { yield(); check(!metered) { "metered" } }
                }.exceptionOrNull()
                assertEquals("metered", failure?.message)
                assertEquals(listOf(entry, moved), requests.takeLast(2))
                assertFalse(storage in requests)
                assertEquals("previous", file.readText())
            }
        }
    }

    @Test fun cancellationDuringCredentialFreeRedirectDoesNotRetryOrReplaceArtifact() = runBlocking {
        val requests = mutableListOf<String>()
        client { request ->
            requests += request.url.toString()
            if (request.url.toString() == releaseApi) request.answer(401)
            else request.answer(302, location = "https://storage.example/blob")
        }.use { client ->
            val service = HttpService(Json, client)
            val file = folder.newFile().apply { writeText("previous") }
            val failure = runCatching {
                BundleHttp(service, service) { token }.download(asset, file, null) {
                    yield()
                    if (asset in requests) throw CancellationException("cancel redirect")
                }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(listOf(asset), requests.filterNot { it == releaseApi })
            assertEquals("previous", file.readText())
        }
    }

    @Test fun authenticatedRedirectStopsWhenTheCredentialIsReplaced() = runBlocking {
        var active = token
        var calls = 0
        client { request ->
            check(request.header("Authorization") != null)
            if (++calls == 1) {
                active = GitLabBundleToken(origin, "replacement")
                request.answer(307, location = "$origin/api/v4/projects/12/repository/files/next/raw")
            } else request.answer(body = "{}")
        }.use { client ->
            val service = HttpService(Json, client)
            val failure = runCatching { BundleHttp(service, service) { active }.requestManifest(raw) }.exceptionOrNull()
            assertEquals(1, calls)
            assertNotNull(failure)
        }
    }

    @Test fun removingTheCredentialDuringAProbeStopsAuthenticatedPayloads() = runBlocking {
        var active: GitLabBundleToken? = token
        val attempts = mutableListOf<String>()
        client { request ->
            check(request.header("Authorization") != null)
            attempts += request.method
            active = null
            request.answer(body = "replacement")
        }.use { client ->
            val service = HttpService(Json, client, downloadWarning = { _, _ -> })
            val file = folder.newFile().apply { writeText("previous") }
            val result = runCatching { BundleHttp(service, service) { active }.download(asset, file, null) }
            assertEquals(listOf("HEAD"), attempts)
            assertTrue(result.isFailure)
            assertEquals("previous", file.readText())
        }
    }

    @Test fun credentialFreeManifestRetryKeepsOriginalPrivacyAndCancellation() = runBlocking {
        var denied = false
        client { request ->
            if (request.url.toString() == api) {
                denied = true
                request.answer(403)
            } else {
                assertNull(request.header("Authorization"))
                request.answer(body = """{"detail":"private-sentinel"}""")
            }
        }.use { client ->
            val service = HttpService(Json, client)
            val document = BundleHttp(service, service) {
                check(!denied) { "The anonymous fallback should not read credentials" }
                token
            }.requestManifest(raw)
            val failure = runCatching { document.decode { error(it.toString()) } }.exceptionOrNull()
            assertEquals("Invalid private bundle manifest", failure?.message)
            assertNull(failure?.cause)
            val cancelled = CancellationException("stop")
            assertSame(cancelled, runCatching { document.decode { throw cancelled } }.exceptionOrNull())
            assertTrue(denied)
        }
    }

    @Test fun privateWebRawDownloadFetchesTheLfsObjectNotItsPointer() = runBlocking {
        val pointer = "version https://git-lfs.github.com/spec/v1"
        client { req ->
            assertEquals("Bearer test-only", req.header("Authorization"))
            req.answer(body = if (req.url.queryParameter("lfs") == "true") "bundle payload" else pointer)
        }.use { client ->
            val service = HttpService(Json, client)
            val file = folder.newFile()
            BundleHttp(service, service) { token }.download(raw.replace("bundle.json", "patches.mpp"), file, null)
            assertEquals("bundle payload", file.readText())
        }
    }

    @Test fun publicRequestsSkipTheStore() = runBlocking {
        var reads = 0
        val failures = mutableListOf<String>()
        client { request ->
            assertNull(request.header("Authorization"))
            request.answer(body = if (request.url.encodedPath.endsWith(".json")) "{}" else "public")
        }.use { publicClient ->
            client { request ->
                assertNull(request.header("Authorization"))
                request.answer(body = "guarded")
            }.use { privateClient ->
                val bundles = BundleHttp(HttpService(Json, publicClient), HttpService(Json, privateClient)) {
                    reads++
                    throw java.io.IOException("store unavailable")
                }
                val file = folder.newFile()
                suspend fun checkRequest(name: String, test: suspend () -> Unit) {
                    try {
                        test()
                    } catch (_: java.io.IOException) {
                        failures += name
                    }
                }
                checkRequest("metadata") {
                    assertEquals("public", bundles.request<String>("https://example.org/metadata").getOrThrow())
                }
                checkRequest("manifest") {
                    assertTrue(bundles.requestManifest("https://example.org/index.json").decode { it.isEmpty() })
                }
                checkRequest("artifact") {
                    bundles.download("https://registry.example/artifact.mpp", file, null)
                    assertEquals("public", file.readText())
                }
                checkRequest("storage") {
                    bundles.download("https://storage.example/object", file, null, privateSource = true)
                    assertEquals("guarded", file.readText())
                }
                assertEquals(emptyList<String>(), failures)
                assertEquals(0, reads)
                // A failed read on a credential-eligible route is not permission to retry anonymously.
                for (url in listOf(raw, api, "$origin/api/v4/projects/123/packages/generic/p/v1/index.json")) {
                    assertTrue(runCatching { bundles.requestManifest(url) }.exceptionOrNull() is java.io.IOException)
                }
                assertTrue(runCatching { bundles.download(asset, file, null) }.exceptionOrNull() is java.io.IOException)
                assertEquals(4, reads)
                assertEquals("guarded", file.readText())
            }
        }
    }

    @Test fun staleOrAbsentTokenKeepsPublicAccess() = runBlocking {
        val requests = mutableListOf<String>()
        client { req ->
            requests += req.url.toString()
            when (req.url.toString()) {
                api -> { assertNotNull(req.header("Authorization")); req.answer(401, "private diagnostic") }
                raw -> { assertNull(req.header("Authorization")); req.answer(body = "public") }
                else -> throw AssertionError("Unexpected request")
            }
        }.use { client ->
            val service = HttpService(Json, client)
            assertEquals("public", BundleHttp(service).request<String>(raw).getOrThrow())
            assertEquals("public", BundleHttp(service, service) { token }.request<String>(raw).getOrThrow())
            assertEquals(listOf(raw, api, raw), requests)
        }
    }

    @Test fun privateStorageUsesGuardedTransportWithoutSendingCredentials() = runBlocking {
        val storage = "https://storage.example/object?signature=fixture"
        val detail = "private storage response"
        var metered = false
        var redirect = false
        var publicCalls = 0
        client { req -> publicCalls++; req.answer() }.use { publicClient ->
            client { req ->
                assertEquals(storage, req.url.toString())
                assertNull(req.header("Authorization"))
                if (redirect) {
                    metered = true
                    req.answer(307, location = releaseApi)
                } else req.answer(500).newBuilder().message(detail).build()
            }.use { privateClient ->
                val bundles = BundleHttp(HttpService(Json, publicClient), HttpService(Json, privateClient)) { token }
                val file = folder.newFile().apply { writeText("installed") }
                suspend fun attempt() = runCatching {
                    bundles.download(storage, file, null, privateSource = true) { check(!metered) { "metered" } }
                }.exceptionOrNull()
                val error = attempt()
                assertTrue(error is HttpService.HttpException && error.status.value == 500)
                assertFalse(error.toString().contains(detail))
                redirect = true
                assertEquals("metered", attempt()?.message)
                assertEquals(0, publicCalls)
                assertEquals("installed", file.readText())
            }
        }
    }

    @Test fun credentialFreeRetryStillUsesPrivateTransportAndRedactsDownloadErrors() = runBlocking {
        val detail = "mock-private-response"
        var publicCalls = 0
        client { req -> publicCalls++; req.answer(body = "unexpected public transport") }.use { publicClient ->
            client { req ->
                when (req.url.toString()) {
                    api, releaseApi -> { assertNotNull(req.header("Authorization")); req.answer(403) }
                    raw, asset -> {
                        assertNull(req.header("Authorization"))
                        req.answer(500, body = detail).newBuilder().message(detail).build()
                    }
                    else -> throw AssertionError("Unexpected request")
                }
            }.use { privateClient ->
                val bundles = BundleHttp(HttpService(Json, publicClient), HttpService(Json, privateClient)) { token }
                val manifest = runCatching { bundles.request<String>(raw).getOrThrow() }.exceptionOrNull()
                assertTrue(manifest is APIError && manifest.code.value == 500)
                assertFalse(manifest.toString().contains(detail))
                val file = folder.newFile().apply { writeText("previous") }
                val artifact = runCatching { bundles.download(asset, file, null) }.exceptionOrNull()
                assertTrue(artifact is HttpService.HttpException)
                assertFalse(artifact.toString().contains(detail))
                assertEquals("previous", file.readText())
                assertEquals(0, publicCalls)
            }
        }
    }

    @Test fun sameOriginApiRedirectKeepsAuthAndPrivateResponseDiagnosticsAreRedacted() = runBlocking {
        val moved = "$origin/api/v4/projects/12/repository/files/bundle.json/raw"
        client { req ->
            if (req.url.toString() == api) req.answer(308, location = moved) else {
                assertEquals(moved, req.url.toString())
                assertEquals("Bearer test-only", req.header("Authorization"))
                req.answer(400, "private diagnostic: test-only")
            }
        }.use { client ->
            val service = HttpService(Json, client)
            val result = BundleHttp(service, service) { token }.request<String>(raw)
            val error = runCatching { result.getOrThrow() }.exceptionOrNull()
            assertNotNull(error)
            assertFalse(error.toString().contains("test-only"))
        }
    }

    @Test fun refusesDowngradeAndDoesNotSendBearerToOtherPortsOrWebRoutes() = runBlocking {
        for (next in listOf("http://gitlab.example:9443/api/v4/projects/12", "https://gitlab.example:443/api/v4/projects/12", "$origin/users/sign_in")) {
            var followed = false
            client { req ->
                if (req.url.toString() == api) req.answer(302, location = next) else {
                    followed = true
                    assertNull(req.header("Authorization")); req.answer()
                }
            }.use { client ->
                val service = HttpService(Json, client)
                val result = BundleHttp(service, service) { token }.request<String>(raw)
                if (next.startsWith("http://")) {
                    assertFalse(followed); assertTrue(runCatching { result.getOrThrow() }.isFailure)
                } else {
                    assertTrue(followed); assertEquals("ok", result.getOrThrow())
                }
            }
        }
    }
}
