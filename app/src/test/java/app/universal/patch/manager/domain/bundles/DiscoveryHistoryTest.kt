package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.BundleChangelogStore
import app.universal.patch.manager.domain.repository.ProfileSourceIndex
import app.universal.patch.manager.domain.repository.hydrateDiscoveryMetadata
import app.universal.patch.manager.domain.repository.lookupDiscoveryHydration
import app.universal.patch.manager.domain.repository.resolveNumericDiscoveryMigration
import app.universal.patch.manager.network.api.CatalogEnvironment
import app.universal.patch.manager.network.api.ExternalBundlesApi
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.api.UpmAPI
import app.universal.patch.manager.network.dto.ExternalBundleSnapshot
import app.universal.patch.manager.network.dto.GitHubRelease
import app.universal.patch.manager.network.service.BundleHttp
import app.universal.patch.manager.network.service.HttpService
import app.universal.patch.manager.network.utils.APIFailure
import app.universal.patch.manager.network.utils.APIResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class DiscoveryHistoryTest {
    private val entries = listOf(PatchBundleChangelogEntry("v1", "notes"))
    private val failure = IOException("unavailable")
    private val unavailable = APIFailure(failure, null)

    @get:Rule val temporary = TemporaryFolder()

    private val githubLookups = AtomicInteger()

    private suspend fun withRegistry(
        reply: (Request) -> String, beforeGitHub: () -> Unit = {}, artifact: ByteArray? = null,
        timeoutEndpoint: String? = null,
        test: suspend () -> Unit
    ) {
        val client = HttpClient(OkHttp) {
            engine {
                addInterceptor { chain ->
                    val body = if (artifact != null && chain.request().url.host == "example.org") {
                        artifact.toResponseBody(null)
                    } else reply(chain.request()).toResponseBody(null)
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .code(200).message("registry").header("Content-Type", "application/json")
                        .body(body).build()
                }
            }
        }
        // Let the legacy GET hit its own timeout. Throwing from OkHttp instead
        // enters HttpService's Android error logger in local JVM tests.
        val timeouts = AtomicInteger()
        if (timeoutEndpoint != null) client.plugin(HttpSend).intercept { request ->
            if (request.url.buildString() == timeoutEndpoint) {
                timeouts.incrementAndGet()
                awaitCancellation()
            }
            execute(request)
        }
        val environment = object : CatalogEnvironment {
            override val cacheDir get() = temporary.root
            override fun getString(id: Int, vararg args: Any) = "message $id"
            override fun networkWarningMessage(error: Throwable): String? = null
        }
        val http = HttpService(Json { ignoreUnknownKeys = true; isLenient = true }, client, guardedClient = client)
        startKoin { modules(module {
            single { http }
            single { BundleHttp(http) }
            single { ExternalBundlesApi(http, environment) }
            single<UpmAPI> {
                githubLookups.incrementAndGet()
                beforeGitHub()
                throw IOException("GitHub unavailable")
            }
        }) }
        try {
            test()
            if (timeoutEndpoint != null) assertEquals(1, timeouts.get())
        } finally {
            stopKoin()
            client.close()
        }
    }

    @Test fun failedNumericLookupDoesNotCacheEmptyHistory() = runBlocking {
        val calls = AtomicInteger()
        withRegistry(reply = {
            val generation = if (calls.incrementAndGet() == 1) "1" else "\"g\""
            """{"data":{"catalog_generation":$generation,"bundle":[]}}"""
        }) {
            val bundle = ExternalGraphqlPatchBundle(
                "Test", 731042, null, null, null, null, null, temporary.newFolder(),
                "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/42", false, true, null, true,
                ExternalBundleMetadata(42, "https://example.org/42.rvp", version = "v1")
            )
            assertEquals("v1", bundle.fetchLatestReleaseInfo().version)
            assertEquals(0, calls.get())
            assertFailsWith<APIFailure> { bundle.fetchHistoricalChangelogEntries() }
            assertEquals(1, calls.get())
            repeat(2) { assertTrue(bundle.fetchHistoricalChangelogEntries().isEmpty()) }
            assertEquals(2, calls.get())
        }
    }

    private fun numericBundle(
        metadata: ExternalBundleMetadata, directory: File = temporary.newFolder(),
        endpoint: String = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/${metadata.bundleId}"
    ) = ExternalGraphqlPatchBundle(
        "Test", 731000 + metadata.bundleId, null, null, null, null, null, directory, endpoint,
        false, true, null, true, metadata
    )

    private fun lookup(id: Int, owner: String, repo: String) = """{"data":{"catalog_generation":"g","bundle":[{
        "id":$id,"version":"v1","description":"registry notes","download_url":"https://example.org/$id.rvp",
        "source":{"url":"https://github.com/example/patches",
            "source_metadatum":{"owner_name":"$owner","repo_name":"$repo"}}
    }]}}"""

    @Test fun unresolvedLookupFailsBeforeTryingAnUnusableGitHubDownload() = runBlocking {
        val calls = AtomicInteger()
        val bundle = numericBundle(ExternalBundleMetadata(
            44, "https://github.com/mirror/files/releases/download/v1/44.rvp", version = "v1"
        ))
        withRegistry(reply = {
            if (calls.incrementAndGet() == 1) """{"data":{"catalog_generation":1,"bundle":[]}}"""
            else lookup(44, "example", "patches")
        }) {
            assertEquals("v1", bundle.fetchLatestReleaseInfo().version)
            assertEquals(0, calls.get())
            val initial = bundle.changelogHistoryIdentity()
            assertFailsWith<APIFailure> { bundle.fetchHistoricalChangelogEntries() }
            assertEquals(initial, bundle.changelogHistoryIdentity())
            assertEquals(1, calls.get())
            assertEquals(0, githubLookups.get())
            assertEquals("registry notes", bundle.fetchHistoricalChangelogEntries().single().description)
            assertTrue(bundle.changelogHistoryIdentity().contains("|owner=example|repo=patches|"))
            assertEquals(1, githubLookups.get())
        }
    }

    @Test fun unresolvedLatestDoesNotRequestMirrorNotes() = runBlocking {
        val metadata = ExternalBundleMetadata(
            51, "https://github.com/mirror/files/releases/download/v1/51.rvp", version = "v1",
            sourceUrl = "https://github.com/stale/page", description = "summary", ownerName = "old"
        )
        withRegistry(reply = { error("Reading the selected release must not refresh it") }) {
            val selected = numericBundle(metadata).fetchLatestReleaseInfo()
            val warm = numericBundle(metadata.copy(description = "different"))
            val latest = warm.fetchLatestChangelog()
            assertEquals(selected, latest.asset)
            assertTrue(!latest.hasReleaseBody)
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun resolvedHistoryDoesNotPromoteCachedMirrorOnRetryOrReopen() = runBlocking {
        val directory = temporary.newFolder()
        val metadata = ExternalBundleMetadata(
            55, "https://github.com/mirror/files/55.rvp", version = "v1", description = "mirror notes",
            sourceUrl = "https://github.com/mirror/files"
        )
        withRegistry(reply = { lookup(55, "example", "patches") }) {
            val selected = numericBundle(metadata).fetchLatestReleaseInfo()
            val bundle = numericBundle(metadata, directory)
            val notes = bundle.fetchHistoricalChangelogEntries()
            assertEquals("registry notes", notes.single().description)
            val key = bundle.changelogHistoryIdentity()
            BundleChangelogStore(directory).write(key, notes)
            val reopened = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory)
            val before = githubLookups.get()
            for (source in listOf(bundle, reopened)) {
                assertEquals(key, source.changelogHistoryIdentity())
                val latest = source.fetchLatestChangelog()
                assertSame(selected, latest.asset)
                assertTrue(latest.provisional && !latest.hasReleaseBody, "Mirror became an authoritative summary")
            }
            assertEquals(before + 2, githubLookups.get())
            assertEquals(notes, BundleChangelogStore(directory).read(key))
            val fresh = reopened.fetchLatestReleaseInfo(refresh = true)
            assertEquals("registry notes", fresh.description)
            assertEquals(PatchBundleChangelogResult(fresh, discoveryOrigin = bundle.changelogOrigin()),
                bundle.fetchLatestChangelog())
        }
    }

    @Test fun resolvedLatestUsesTheHistoryPairInsteadOfCachedLinks() = runBlocking {
        val metadata = ExternalBundleMetadata(
            52, "https://github.com/mirror/files/releases/download/v1/52.rvp", version = "v1",
            sourceUrl = "https://github.com/stale/page", description = "summary"
        )
        withRegistry(reply = { error("Unexpected registry lookup") }) {
            val selected = numericBundle(metadata).fetchLatestReleaseInfo()
            val resolved = numericBundle(metadata.copy(ownerName = "example", repoName = "patches"))
            assertEquals("https://github.com/example/patches", resolved.discoveryChangelogRepository())
            assertEquals(selected, resolved.fetchLatestChangelog().asset)
            assertEquals(1, githubLookups.get())
        }
    }

    @Test fun numericHistoryIgnoresStaleRepositoryPath() = checkNumericPath(78, "github.com", "patches")
    @Test fun numericHistoryKeepsCloneAliasOnGitLab() = checkNumericPath(79, "gitlab.com", "patches.git")
    @Test fun numericHistoryIgnoresStaleClonePath() = checkNumericPath(80, "github.com", "patches.git")
    @Test fun numericHistoryIgnoresStaleGitLabPath() = checkNumericPath(82, "gitlab.com", "patches")

    private fun checkNumericPath(id: Int, host: String, repo: String) = runBlocking {
        val directory = temporary.newFolder()
        val expected = "https://$host/example/patches"
        val github = host == "github.com"
        val saved = if (!github && repo.endsWith(".git")) "$expected.git/" else "https://$host/stale/page"
        val metadata = ExternalBundleMetadata(id, "https://github.com/mirror/files/$id.rvp", version = "v3",
            ownerName = "example", repoName = repo, sourceUrl = saved)
        ExternalBundleMetadataStore.write(directory, metadata)
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val variables = Json.parseToJsonElement(body).jsonObject.getValue("variables").toString()
            requests += variables
            if (variables.contains("stale/page") || variables.contains("901")) {
                lookup(901, "stale", "page").replace("github.com/example/patches", "$host/stale/page")
                    .replace("registry notes", "unrelated notes").replace("v1", "v2")
            } else if (requests.size == 1 && github) {
                """{"data":{"catalog_generation":1,"bundle":[]}}"""
            } else lookup(id, "example", "patches").replace("github.com", host).replace("v1", "v2")
        }) {
            val bundle = numericBundle(metadata, directory)
            bundle.fetchLatestChangelog()
            val notes = bundle.fetchHistoricalChangelogEntries()
            val key = bundle.changelogHistoryIdentity()
            BundleChangelogStore(directory).write(key, notes)
            val reopened = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory)
            assertEquals(key, reopened.changelogHistoryIdentity())
            val row = BundleChangelogStore(directory).read(reopened.changelogHistoryIdentity()).single()
            assertEquals("v2", row.version)
            assertEquals("registry notes", row.description, "Wrong skipped release on disk: $row")
            assertEquals(if (github) "$expected/releases/tag/v2" else expected, row.pageUrl)
            assertTrue(requests[1].contains("$expected.git") && requests.none { it.contains("stale/page") })
            assertEquals(if (github) 2 else 0, githubLookups.get())
        }
    }

    @Test fun staleNumericPathCannotReopenPreviouslyMisattributedRows() = runBlocking {
        val directory = temporary.newFolder()
        val metadata = ExternalBundleMetadata(83, "https://example.org/83.rvp", version = "v3",
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/stale/page")
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/83"
        val legacy = "$endpoint|history|owner=example|repo=patches|prerelease=null"
        val unrelated = listOf(PatchBundleChangelogEntry("v2", "unrelated notes"))
        BundleChangelogStore(directory).write(legacy, unrelated)
        assertEquals(unrelated, BundleChangelogStore(directory).read(legacy))
        val key = numericBundle(metadata, directory).changelogHistoryIdentity()
        assertTrue(BundleChangelogStore(directory).read(key).isEmpty(), "Reopened unrelated release")
    }

    @Test fun malformedNumericUrlCannotSelectAForge() = rejectNumericPath(81, "not a URL")
    @Test fun staleGitLabPathCannotSwitchToGitHub() = rejectNumericPath(84, "https://gitlab.com/stale/page")

    private fun rejectNumericPath(id: Int, url: String) = runBlocking {
        val bundle = numericBundle(ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v1",
            ownerName = "example", repoName = "patches", sourceUrl = url))
        val requests = AtomicInteger()
        withRegistry(reply = {
            requests.incrementAndGet()
            lookup(id, "example", "patches")
        }) {
            bundle.fetchLatestChangelog()
            val result = runCatching { bundle.fetchHistoricalChangelogEntries() }
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(1, requests.get(), "Unverified URL reached registry history")
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun registryJsonHydrationKeepsSkippedStableNotes() = checkJsonHandoff(false)
    @Test fun registryJsonHydrationKeepsSkippedPrereleaseNotes() = checkJsonHandoff(true)
    @Test fun registryJsonHydrationKeepsSkippedAnyNotes() = checkJsonHandoff(null)
    @Test fun registryJsonHydrationRetriesFailedPublication() = checkJsonHandoff(false, fail = true)
    @Test fun interruptedJsonKeepsEncodedTag() = interruptedJsonTag("dev/build")
    @Test fun interruptedJsonRejectsOtherVersion() = interruptedJsonTag("latest-release")

    private fun interruptedJsonTag(replyVersion: String) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/example/patches/dev%2Fbuild"
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint))))
        val json = JsonPatchBundle("Test", 732091, null, null, null, null, null, directory,
            endpoint, false, true, null, true)
        val metadata = ExternalBundleMetadata(1091, "https://example.org/1091.rvp", version = "dev/build",
            ownerName = "example", repoName = "patches", sourceUrl = target.sourceUrl,
            apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, isPrerelease = target.prerelease, resolvedFromLookup = true)
        assertTrue(json.hydrateDiscoveryMetadata(target, metadata, null, target.endpoint))
        val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
        assertEquals(endpoint, saved.numericMigration?.legacyEndpoint)
        val cold = numericBundle(saved, directory, endpoint)
        val requests = mutableListOf<String>()
        withRegistry(reply = {
            requests += it.url.toString()
            """{"download_url":"https://example.org/1091.rvp","version":"$replyVersion",
                "description":"pinned","created_at":"2026-01-01T00:00:00Z"}"""
        }) {
            val result = runCatching { cold.fetchLatestReleaseInfo(refresh = true) }
            assertEquals(listOf(endpoint), requests)
            if (replyVersion == "dev/build") assertEquals(replyVersion, result.getOrThrow().version)
            else assertFailsWith<IllegalArgumentException> { result.getOrThrow() }
        }
        assertEquals(saved, ExternalBundleMetadataStore.read(directory))
    }

    @Test fun interruptedJsonReadsVerifiedSkippedRelease() = interruptedJsonHistory()
    @Test fun interruptedJsonRejectsWrongChannel() = interruptedJsonHistory(wrongChannel = true)
    @Test fun interruptedJsonWritesBeforeRetryAndRetiresLegacyWriters() = interruptedJsonHistory(write = true)

    private fun interruptedJsonHistory(wrongChannel: Boolean = false, write: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v2/bundle/example/patches/latest?channel=stable"
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint))))
        val json = JsonPatchBundle("Test", 732092, null, null, null, null, null, directory,
            endpoint, false, true, null, true)
        val key = if (wrongChannel) "$endpoint|history|channel=PRERELEASE" else json.changelogHistoryIdentity()
        fun row(version: String) = PatchBundleChangelogEntry(version, "notes $version", 20,
            "https://github.com/example/patches/releases/tag/$version", true)
        val skipped = row("v2")
        val foreign = skipped.copy(pageUrl = "https://github.com/mirror/files/releases/tag/v2")
        BundleChangelogStore(directory).write(key, listOf(skipped, foreign, skipped.copy(pageUrl = null)))
        val metadata = ExternalBundleMetadata(1092, "https://example.org/1092.rvp", version = "v3",
            ownerName = "example", repoName = "patches", sourceUrl = target.sourceUrl,
            apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, isPrerelease = false, resolvedFromLookup = true)
        assertTrue(json.hydrateDiscoveryMetadata(target, metadata, null, target.endpoint))
        fun reopen(url: String) = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, url)
        val cold = reopen(endpoint)
        val legacy = cold.changelogHistoryIdentity()
        val store = BundleChangelogStore(directory)
        val rows = store.read(legacy)
        val expected = if (wrongChannel) emptyList() else listOf(skipped)
        if (!write) {
            assertEquals(expected, rows)
            assertTrue(store.read(legacy.replace("owner=example", "owner=other")).isEmpty())
            assertTrue(store.read(legacy.replace("prerelease=false", "prerelease=true")).isEmpty())
        } else {
            store.write(legacy, rows + row("v3"))
            assertEquals(expected + row("v3"), BundleChangelogStore(directory).read(reopen(endpoint).changelogHistoryIdentity()))
            assertTrue(cold.hydrateDiscoveryMetadata(target, metadata, null, target.endpoint))
            val current = reopen(target.endpoint).changelogHistoryIdentity()
            store.write(legacy, listOf(foreign))
            assertEquals(expected + row("v3"), store.read(current))
            store.write(current, store.read(current) + row("v4"))
            store.write(key, listOf(foreign))
            store.write(legacy, emptyList())
            assertEquals(expected + row("v3") + row("v4"), BundleChangelogStore(directory).read(current))
        }
    }


    @Test fun legacyJsonReopensSkippedReleaseOffline() = checkLegacyJsonHandoff()
    @Test fun legacyJsonReopensSkippedReleaseOnline() = checkLegacyJsonHandoff(online = true)
    @Test fun legacyJsonKeepsSkippedReleaseAcrossRetry() = checkLegacyJsonHandoff(online = true, fail = true)
    @Test fun legacyJsonRejectsOtherChannel() = checkLegacyJsonHandoff(wrongChannel = true)

    @Test fun missingV2ChannelKeepsPublisher() = checkLegacyManifest(951, "/api/v2/bundle/example/patches/latest")
    @Test fun ambiguousV2ChannelKeepsPublisher() = checkLegacyManifest(952,
        "/api/v2/bundle/example/patches/latest?channel=stable&channel=dev", registry = true)
    @Test fun missingV2ChannelRejectsCachedMirror() =
        checkLegacyManifest(953, "/api/v2/bundle/example/patches/latest", cached = true)
    @Test fun ambiguousV2ChannelRejectsCachedMirror() = checkLegacyManifest(954,
        "/api/v2/bundle/example/patches/latest?channel=stable&channel=dev", cached = true)

    @Test fun numericConflictCannotMigrateOffline() = checkConflictingNumericSource(null)
    @Test fun numericConflictRecoversFromOriginalCatalog() = checkConflictingNumericSource("example/patches")
    @Test fun numericConflictAcceptsVerifiedRename() = checkConflictingNumericSource("new/project")
    @Test fun numericConflictRejectsInconsistentReply() = checkConflictingNumericSource("stale/page", inconsistent = true)

    private fun checkConflictingNumericSource(path: String?, inconsistent: Boolean = false) = runBlocking {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val legacy = requireNotNull(legacyDiscoveryEndpoint("https://$host/api/v1/bundle/42"))
        val saved = ExternalBundleMetadata(42, "https://example.org/test.rvp", version = "v1",
            ownerName = "example", repoName = "patches", apiHost = host, isPrerelease = true,
            sourceUrl = "https://github.com/stale/page")
        var calls = 0
        val result = resolveNumericDiscoveryMigration(legacy, saved) {
            calls++
            path?.let {
                ExternalBundleSnapshot(apiHost = host, bundleId = 42, sourceUrl = "https://github.com/$it",
                    ownerName = if (inconsistent) "example" else it.substringBefore('/'), repoName = it.substringAfter('/'))
            }
        }
        if (path == null || inconsistent) assertEquals(null, result) else {
            assertEquals("https://github.com/$path", result?.sourceUrl)
            assertEquals(true, result?.prerelease)
        }
        assertEquals(1, calls)
    }

    @Test fun stableJsonRejectsWrongTagBeforeHydration() =
        checkUnhydratedTag(1092, ExternalBundlesEndpoints.STABLE_HOST)
    @Test fun devJsonRejectsWrongTagBeforeHydration() =
        checkUnhydratedTag(1093, ExternalBundlesEndpoints.DEV_HOST)
    @Test fun legacyV3JsonRejectsWrongTagBeforeHydration() =
        checkUnhydratedTag(1094, ExternalBundlesEndpoints.DEV_HOST, v3 = true)

    @Test fun stableV3RepeatedExtrasKeepExactPin() =
        checkUnhydratedTag(1101, ExternalBundlesEndpoints.STABLE_HOST, v3 = true, extra = "&x=a&x=b")
    @Test fun devV3RepeatedExtrasKeepExactPin() =
        checkUnhydratedTag(1102, ExternalBundlesEndpoints.DEV_HOST, v3 = true, extra = "&x=a&x=b")

    private val repeatedSource = "source_url=https://github.com/example/patches&source_url=https://github.com/mirror/files&"

    @Test fun stableV3RepeatedSourceKeepsExactPin() =
        checkUnownedPin(1111, ExternalBundlesEndpoints.STABLE_HOST, repeatedSource)
    @Test fun devV3RepeatedSourceKeepsExactPin() =
        checkUnownedPin(1112, ExternalBundlesEndpoints.DEV_HOST, repeatedSource)
    @Test fun stableV3MissingSourceKeepsExactPin() =
        checkUnownedPin(1113, ExternalBundlesEndpoints.STABLE_HOST, "")
    @Test fun devV3MissingSourceKeepsExactPin() =
        checkUnownedPin(1114, ExternalBundlesEndpoints.DEV_HOST, "")
    @Test fun stableV3InvalidSourceKeepsExactPin() =
        checkUnownedPin(1115, ExternalBundlesEndpoints.STABLE_HOST, "source_url=bad&")
    @Test fun devV3InvalidSourceKeepsExactPin() =
        checkUnownedPin(1116, ExternalBundlesEndpoints.DEV_HOST, "source_url=bad&")

    private fun checkUnownedPin(id: Int, host: String, query: String) = runBlocking {
        val endpoint = "https://$host/api/v3/bundle?${query}version=dev%2Fbuild"
        val manifest = requireNotNull(discoveryManifestEndpoint(endpoint))
        assertEquals(null, manifest.sourceUrl)
        assertFalse(manifest.hasChannel)
        assertEquals(null, legacyDiscoveryEndpoint(endpoint))
        assertEquals(null, discoveryRegistryMigration(manifest, "https://github.com/mirror/files"))
        val directory = temporary.newFolder()
        val source = JsonPatchBundle("Test", 731000 + id, null, null, null, null, null, directory,
            endpoint, false, true, null, true)
        val requests = mutableListOf<String>()
        var downloads = 0
        withRegistry(reply = {
            requests += it.url.toString()
            val version = if (requests.size == 1) "Dev/build" else "dev/build"
            """{"download_url":"https://github.com/mirror/files/releases/download/v1/test.rvp","version":"$version",
                "description":"notes","created_at":"2026-01-01T00:00:00Z"}"""
        }) {
            suspend fun download() = runCatching {
                source.downloadLatest {
                    downloads++
                    throw CancellationException("Stop before requesting the artifact")
                }
            }.exceptionOrNull()
            val rejected = download()
            assertEquals(0, downloads, "Wrong tag reached download")
            assertTrue(rejected is IllegalArgumentException, "Expected tag rejection, got $rejected")
            assertEquals(null, source.latestPublishedRelease())
            assertEquals(null, ExternalBundleMetadataStore.read(directory))
            assertEquals("dev/build", source.fetchLatestChangelog().asset.version)
            assertEquals(0, githubLookups.get())
            assertEquals("dev/build", source.latestPublishedRelease()?.asset?.version)
            assertEquals("dev/build", source.fetchLatestReleaseInfo().version)
            assertTrue(download() is CancellationException)
            assertEquals(1, downloads)
            assertEquals(listOf(endpoint, endpoint), requests)
        }
    }

    @Test fun malformedV3SourceEscapeKeepsExactPinOnly() {
        val url = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v3/bundle?source_url=%ZZ&version=dev%2Fbuild&channel=dev"
        val manifest = requireNotNull(discoveryManifestEndpoint(url))
        assertEquals("dev/build", manifest.version)
        assertEquals(null, manifest.sourceUrl)
        assertFalse(manifest.hasChannel)
        assertEquals(null, legacyDiscoveryEndpoint(url))
    }

    @Test fun unownedV3DoesNotInventExactPin() {
        val url = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v3/bundle?"
        for (query in listOf("version=latest", "version=", "version=v1&version=v2", "source_url=%ZZ&version=v1&%76ersion=v2")) {
            val manifest = requireNotNull(discoveryManifestEndpoint(url + query))
            assertEquals("latest", manifest.version)
            assertFalse(manifest.validSelection)
            assertFalse(manifest.hasChannel)
        }
    }

    private fun checkUnhydratedTag(id: Int, host: String, v3: Boolean = false, extra: String = "") = runBlocking {
        val path = if (v3) "/api/v3/bundle?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=dev%2Fbuild"
            else "/api/v1/bundle/example/patches/dev%2Fbuild"
        val endpoint = "https://$host$path$extra"
        if (extra.isNotEmpty()) assertEquals(null, legacyDiscoveryEndpoint(endpoint))
        val directory = temporary.newFolder()
        val source = JsonPatchBundle("Test", 731000 + id, null, null, null, null, null, directory,
            endpoint, false, true, null, true)
        val requests = mutableListOf<String>()
        withRegistry(reply = {
            requests += it.url.toString()
            val version = if (requests.size == 1) "v1" else "dev/build"
            """{"download_url":"https://example.org/test.rvp","version":"$version",
                "description":"notes","created_at":"2026-01-01T00:00:00Z"}"""
        }) {
            val result = runCatching { source.fetchLatestChangelog() }
            assertEquals(listOf(endpoint), requests)
            assertEquals(0, githubLookups.get(), "Unexpected tag lookup for ${result.getOrNull()?.asset?.version}")
            assertFailsWith<IllegalArgumentException> { result.getOrThrow() }
            assertEquals(null, source.latestPublishedRelease())
            assertEquals(null, ExternalBundleMetadataStore.read(directory))
            assertEquals("dev/build", source.fetchLatestChangelog().asset.version)
            assertEquals(1, githubLookups.get())
            assertEquals("dev/build", source.fetchLatestReleaseInfo().version)
            assertEquals(listOf(endpoint, endpoint), requests)
        }
    }

    @Test fun encodedV1TagRejectsMirror() =
        checkLegacyManifest(984, "/api/v1/bundle/example/patches/dev%2Fbuild", version = "dev/build")
    @Test fun encodedV2TagRejectsMirror() =
        checkLegacyManifest(985, "/api/v2/bundle/example/patches/dev%2Fbuild", registry = true, version = "dev/build")
    @Test fun encodedV1TagFiltersCachedMirror() =
        checkLegacyManifest(986, "/api/v1/bundle/example/patches/dev%2Fbuild", cached = true, registry = true)
    @Test fun encodedV2TagFiltersCachedMirror() =
        checkLegacyManifest(987, "/api/v2/bundle/example/patches/dev%2Fbuild?channel=stable", cached = true)

    @Test fun encodedTagKeepsPublisherSeparateFromMigrationEligibility() {
        for (host in listOf(ExternalBundlesEndpoints.STABLE_HOST, ExternalBundlesEndpoints.DEV_HOST,
            ExternalBundlesEndpoints.REGISTRY_HOST)) {
            for (api in listOf("v1", "v2")) {
                val url = "https://$host/api/$api/bundle/example/patches/dev%2Fbuild+test%252F"
                val parsed = requireNotNull(discoveryManifestEndpoint(url))
                assertEquals("https://github.com/example/patches", parsed.sourceUrl)
                assertEquals("dev/build+test%2F", parsed.version)
                assertTrue(!parsed.hasChannel)
                if (api == "v1" && host != ExternalBundlesEndpoints.REGISTRY_HOST) {
                    val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(url))))
                    assertTrue(target.endpoint.endsWith("&version=dev%2Fbuild%2Btest%252F&channel=any"))
                } else assertEquals(null, legacyDiscoveryEndpoint(url))
                if (api == "v2") assertEquals(null, discoveryRegistryMigration(parsed))
                val ambiguous = "$url?channel=stable&channel=dev"
                assertEquals(parsed.sourceUrl, discoveryManifestEndpoint(ambiguous)?.sourceUrl)
                assertEquals(null, legacyDiscoveryEndpoint(ambiguous))
            }
        }
    }

    @Test fun encodedSlashesCannotChangeNamedRepositoryBoundaries() {
        for (api in listOf("v1", "v2")) {
            val root = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/$api/bundle"
            for (path in listOf("example%2Fother/patches/latest", "example/other%2fpatches/latest",
                "example/patches/dev/build", "example/patches/%20", "example//dev%2Fbuild")) {
                assertEquals(null, discoveryManifestEndpoint("$root/$path"), path)
            }
        }
    }

    private val legacyV3 = "/api/v3/bundle?source_url=https://github.com/example/patches&version=latest"
    private val conflictingChannels = "&channel=stable&channel=dev"

    private val mixedV3 = legacyV3.replace("/api/v3/bundle", "/API/V3/BUNDLE")

    @Test fun mixedV3RegistryRejectsMirror() =
        checkLegacyManifest(1061, "$mixedV3&channel=stable", registry = true)
    @Test fun mixedV3RegistryFiltersStaleRows() =
        checkLegacyManifest(1062, "$mixedV3&channel=stable", cached = true, registry = true)
    @Test fun mixedV3LegacyFiltersStaleRows() =
        checkLegacyManifest(1063, "$mixedV3&channel=stable", cached = true)
    @Test fun mixedV3DuplicateSourceBlocksManifest() =
        checkDuplicateManifest(1064, "&source_url=https://github.com/mirror/files", path = mixedV3)
    @Test fun mixedV3DuplicateChannelBlocksHistory() =
        checkAmbiguousRegistry(1065, "&channel=dev", history = true, path = mixedV3)
    @Test fun mixedV3DuplicateVersionBlocksPending() =
        checkAmbiguousRegistry(1066, "&version=v1", path = mixedV3)
    @Test fun mixedV3HydratesAndReopens() = checkRegistryHydration("", mixedV3)
    @Test fun mixedV3PreservesPreviewHistory() = checkJsonHandoff(true, mixedCase = true)
    @Test fun mixedV3LookalikeKeepsOrdinaryJson() =
        checkLegacyManifest(1067, "/API/V3/BUNDLE.json", registry = true, ordinary = true)

    @Test fun mixedV3PreservesPublisherAndTagCase() {
        val path = "/Api/v3/BunDle?source_url=https://github.com/Example/Patches&version=Dev%2FBuild&channel=stable"
        val legacy = requireNotNull(legacyDiscoveryEndpoint("https://${ExternalBundlesEndpoints.DEV_HOST}$path"))
        assertEquals("https://github.com/Example/Patches", legacy.sourceUrl)
        assertEquals("Dev/Build", legacy.version)
        val registry = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}$path"
        assertEquals(legacy.sourceUrl, registryBundleIconSource(registry)?.sourceUrl)
        assertEquals(null, legacyDiscoveryEndpoint(registry))
        assertEquals(null, registryBundleIconSource(registry.replace("/Api/", "/other/")))
        assertEquals(null, registryBundleIconSource(registry.replace(ExternalBundlesEndpoints.REGISTRY_HOST, "example.org")))
    }

    @Test fun conflictingV3ChannelRejectsMirror() = checkLegacyManifest(1001, legacyV3 + conflictingChannels)
    @Test fun conflictingV3ChannelFiltersCache() =
        checkLegacyManifest(1002, legacyV3 + conflictingChannels, cached = true)
    @Test fun unknownV3ChannelFiltersCache() = checkLegacyManifest(1003, "$legacyV3&channel=unknown", cached = true)
    @Test fun missingV3ChannelFiltersCache() = checkLegacyManifest(1004, legacyV3, cached = true)
    @Test fun repeatedV3VersionFiltersCache() =
        checkLegacyManifest(1005, "$legacyV3&version=v1&channel=dev", cached = true)
    @Test fun conflictingV3SourceRefusesBothPublishers() = checkLegacyManifest(1006,
        "$legacyV3&source_url=https://github.com/mirror/files&channel=stable", numeric = true, cached = true)
    @Test fun malformedV3SourceRefusesMirror() = checkLegacyManifest(1007,
        "/api/v3/bundle?source_url=bad&channel=stable&version=latest", numeric = true)
    @Test fun numericPathWithRepeatedParametersRejectsMirror() =
        checkLegacyManifest(1008, "/api/v1/bundle/42?x=a&x=b", numeric = true)
    @Test fun numericQueryWithRepeatedParametersRejectsHistory() =
        checkLegacyManifest(1009, "/bundles/id?id=42&x=a&x=b", numeric = true, history = true)
    @Test fun duplicateIdRefusesCachedPublisher() =
        checkLegacyManifest(1010, "/bundles/id?id=42&id=43", numeric = true, cached = true)
    @Test fun malformedIdRefusesCachedPublisher() =
        checkLegacyManifest(1011, "/bundles/id?id=invalid", numeric = true, cached = true, registry = true)
    @Test fun duplicateRegistrySourceCannotChooseLastPublisher() = checkLegacyManifest(1012,
        "$legacyV3&source_url=https://github.com/mirror/files&channel=stable", numeric = true, cached = true, registry = true)
    @Test fun malformedV3EscapeRefusesCachedPublisher() = checkLegacyManifest(1013,
        "/api/v3/bundle?source_url=%ZZ&version=latest&channel=stable", numeric = true, cached = true)

    @Test fun invalidManifestSelectorsNeverMigrateOrOverrideSettings() = runBlocking {
        for (host in listOf(ExternalBundlesEndpoints.DEV_HOST, ExternalBundlesEndpoints.STABLE_HOST)) {
            for (path in listOf(legacyV3, legacyV3 + conflictingChannels, "$legacyV3&channel=bad",
                "$legacyV3&channel=stable&version=v1", "$legacyV3&channel=stable&source_url=bad",
                "/bundles/id?id=42&id=43", "/api/v1/bundle/42?x=a&x=b", "/bundles/id?id=42&x=a&x=b")) {
                val url = "https://$host$path"
                assertEquals(null, legacyDiscoveryEndpoint(url))
                discoveryManifestEndpoint(url)?.let {
                    assertEquals(null, discoveryRegistryMigration(it, "https://github.com/mirror/files"))
                }
                val source = JsonPatchBundle("Test", 732014, null, null, null, null, null, temporary.newFolder(),
                    url, false, true, null, true)
                for (channel in RepositoryBundleReleaseChannel.entries) {
                    assertEquals("$url|history|channel=${channel.name}", source.withReleaseChannel(channel).changelogHistoryIdentity())
                }
            }
        }
    }


    @Test fun unversionedV1RequestRejectsMirror() =
        checkLegacyManifest(1120, "/api/v1/bundle/example/patches", cached = false, registry = false)
    @Test fun unversionedV1CacheRejectsMirror() =
        checkLegacyManifest(1121, "/api/v1/bundle/example/patches", cached = true, registry = false)
    @Test fun mixedUnversionedV2RequestRejectsMirror() =
        checkLegacyManifest(1122, "/Api/V2/BUNDLE/example/patches/", cached = false, registry = false)
    @Test fun mixedUnversionedV2CacheRejectsMirror() =
        checkLegacyManifest(1123, "/Api/V2/BUNDLE/example/patches/", cached = true, registry = false)
    @Test fun mixedVersionedV1RequestRejectsMirror() =
        checkLegacyManifest(1124, "/API/V1/BuNdLe/example/patches/v1", cached = false, registry = false)
    @Test fun mixedVersionedV1CacheRejectsMirror() =
        checkLegacyManifest(1125, "/API/V1/BuNdLe/example/patches/v1", cached = true, registry = false)
    @Test fun unversionedV2RequestRejectsMirror() =
        checkLegacyManifest(1126, "/api/v2/bundle/example/patches", cached = false, registry = true)
    @Test fun unversionedV2CacheRejectsMirror() =
        checkLegacyManifest(1127, "/api/v2/bundle/example/patches", cached = true, registry = true)
    @Test fun namedLookalikeKeepsMirrorLookup() = checkLegacyManifest(1128, "/api/v1/bundles/example/patches", ordinary = true)
    @Test fun publisherOnlyRoutesDoNotMigrate() {
        val host = ExternalBundlesEndpoints.DEV_HOST
        for (path in listOf("/api/v1/bundle/Example/Patches", "/API/V2/BUNDLE/Example/Patches/latest?channel=stable")) {
            assertEquals(null, legacyDiscoveryEndpoint("https://$host$path"))
        }
    }

    @Test fun namedV1JsonRejectsMirror() = checkLegacyManifest(601, "/api/v1/bundle/example/patches/latest")
    @Test fun namedV2JsonRejectsMirror() = checkLegacyManifest(602, "/api/v2/bundle/example/patches/latest?channel=stable")
    @Test fun numericJsonRejectsMirror() = checkLegacyManifest(603, "/api/v1/bundle/603", numeric = true)
    @Test fun numericJsonHistorySkipsMirror() = checkLegacyManifest(604, "/bundles/id?id=604", numeric = true, history = true)
    @Test fun namedJsonCacheRejectsMirror() = checkLegacyManifest(605, "/api/v1/bundle/example/patches/latest", cached = true)
    @Test fun numericJsonCacheRejectsMirror() = checkLegacyManifest(606, "/api/v1/bundle/606", numeric = true, cached = true)

    @Test fun registryNamedV1JsonRejectsMirror() =
        checkLegacyManifest(901, "/api/v1/bundle/example/patches/latest", registry = true)
    @Test fun registryNamedV2JsonRejectsMirror() =
        checkLegacyManifest(902, "/api/v2/bundle/example/patches/latest?channel=dev", registry = true)
    @Test fun registryNamedV1CacheRejectsMirror() =
        checkLegacyManifest(903, "/api/v1/bundle/example/patches/latest", cached = true, registry = true)
    @Test fun registryNamedV2CacheRejectsMirror() =
        checkLegacyManifest(904, "/api/v2/bundle/example/patches/latest?channel=stable", cached = true, registry = true)
    @Test fun namedRegistrySelectorsStayOutsideLegacyMigration() = runBlocking {
        val root = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api"
        for ((path, expected) in listOf(
            "v1/bundle/example/patches/latest" to false,
            "v1/bundle/example/patches/latest?prerelease=true" to true,
            "v2/bundle/example/patches/latest?channel=release" to false,
            "v2/bundle/example/patches/latest?channel=dev" to true,
            "v2/bundle/example/patches/latest?channel=any" to null
        )) {
            val endpoint = "$root/$path"
            assertEquals(null, legacyDiscoveryEndpoint(endpoint))
            val source = JsonPatchBundle("Test", 731905, null, null, null, null, null, temporary.newFolder(),
                endpoint, false, true, null, true, usePrereleases = expected != true)
            val channel = when (expected) { true -> "PRERELEASE"; false -> "RELEASE"; null -> "LATEST" }
            assertEquals("$endpoint|history|channel=$channel", source.changelogHistoryIdentity())
        }
    }

    @Test fun registryNumericManifestRejectsMirror() = checkLegacyManifest(651, "/bundles/id?id=42", numeric = true, registry = true)
    @Test fun registryNumericHistoryRejectsMirror() = checkLegacyManifest(652, "/api/v1/bundle/42", numeric = true, history = true, registry = true)
    @Test fun registryNumericCacheRejectsMirror() = checkLegacyManifest(653, "/bundles/id?id=42", numeric = true, cached = true, registry = true)
    @Test fun registryV1NumericCacheRejectsMirror() = checkLegacyManifest(654, "/api/v1/bundle/42", numeric = true, cached = true, registry = true)
    @Test fun ordinaryJsonKeepsMirrorHistory() = checkLegacyManifest(655, "/api/v1/bundle/42.json", cached = true, registry = true, ordinary = true)
    @Test fun ordinaryJsonKeepsMirrorLookup() = checkLegacyManifest(656, "/bundles/identity?id=42", registry = true, ordinary = true)

    private fun checkLegacyManifest(
        id: Int, path: String, numeric: Boolean = false, history: Boolean = false, cached: Boolean = false,
        registry: Boolean = false, ordinary: Boolean = false, version: String = "v1"
    ) = runBlocking {
        val directory = temporary.newFolder()
        val host = if (registry) ExternalBundlesEndpoints.REGISTRY_HOST else ExternalBundlesEndpoints.DEV_HOST
        val endpoint = "https://$host$path"
        val source = JsonPatchBundle("Test", 731000 + id, null, null, null, null, null, directory,
            endpoint, false, true, null, true)
        val publisher = "https://github.com/example/patches"
        val mirror = "https://github.com/mirror/files"
        if (cached) {
            val key = source.changelogHistoryIdentity()
            val rows = listOf(entries.single(), PatchBundleChangelogEntry("v2", "foreign", pageUrl = "$mirror/releases/tag/v2"),
                PatchBundleChangelogEntry("v3", "publisher", pageUrl = "$publisher/releases/tag/v3"))
            directory.resolve("changelog_history_identity.txt").writeText(key)
            directory.resolve("changelog_history.json").writeText(Json.encodeToString(rows))
            assertEquals(if (ordinary) rows else if (numeric) entries else listOf(rows.first(), rows.last()), BundleChangelogStore(directory).read(key))
            return@runBlocking
        }
        withRegistry(reply = {
            assertEquals(endpoint, it.url.toString())
            """{"download_url":"$mirror/releases/download/v1/test.rvp","page_url":"$mirror/releases/tag/v1",
                "version":"$version","description":"registry notes","created_at":"2026-01-01T00:00:00Z"}"""
        }) {
            if (history) assertTrue(source.fetchHistoricalChangelogEntries().isEmpty())
            else {
                val latest = source.fetchLatestChangelog()
                assertEquals("registry notes", latest.asset.description)
                assertEquals(version, latest.asset.version)
                assertEquals(if (ordinary) "$mirror/releases/tag/v1" else if (numeric) null else publisher, latest.asset.pageUrl)
            }
            assertEquals(if (numeric) 0 else 1, githubLookups.get())
        }
    }

    @Test fun legacyConflictLatestResolvesOriginalId() = legacyConflictLatest(3801, "example/patches")
    @Test fun legacyConflictLatestAcceptsRename() = legacyConflictLatest(3802, "new/project", refresh = true)
    @Test fun legacyConflictLatestRejectsWrongChannel() = legacyConflictLatest(3803, "example/patches", wrongChannel = true)
    @Test fun legacyConflictLatestRejectsContradictoryId() = legacyConflictLatest(3804, "stale/page", contradictory = true)
    @Test fun legacyConflictLatestDoesNotReuseSavedArtifact() = legacyConflictLatest(3805, null)

    private fun legacyConflictLatest(
        id: Int, path: String?, refresh: Boolean = false, wrongChannel: Boolean = false, contradictory: Boolean = false
    ) = runBlocking {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(if (refresh) 901 else id, "https://example.org/old.rvp", version = "old",
            sourceUrl = "https://github.com/stale/page", ownerName = "example", repoName = "patches",
            isPrerelease = false, apiHost = ExternalBundlesEndpoints.REGISTRY_HOST)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, "https://$host/api/v1/bundle/$id")
        val calls = mutableListOf<String>()
        withRegistry(reply = { request ->
            val query = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            calls += request.url.host + query.substringAfter("\"variables\":")
            if (request.url.host != host) {
                val stale = lookup(id, "stale", "page")
                    .replace("\"version\"", "\"is_prerelease\":false,\"version\"").replace("example/patches", "stale/page")
                stale.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
            } else if (path == null) """{"data":{"bundle":[]}}"""
            else {
                val names = if (contradictory) "example/patches" else path
                lookup(id, names.substringBefore('/'), names.substringAfter('/'))
                    .replace("example/patches", path).replace("\"id\":$id", "\"id\":$id,\"is_prerelease\":$wrongChannel")
            }
        }) {
            val result = runCatching { source.fetchLatestReleaseInfo(refresh) }
            assertEquals(listOf(host), calls.map { it.substringBefore('{') }, calls.toString())
            assertTrue("\"_eq\":$id" in calls.single())
            val active = requireNotNull(ExternalBundleMetadataStore.read(directory))
            if (wrongChannel || contradictory || path == null) {
                assertTrue(result.exceptionOrNull() is IOException, result.toString())
                assertEquals(null, source.latestPublishedRelease())
                assertEquals(saved, active)
            } else {
                assertEquals("https://example.org/$id.rvp", result.getOrThrow().downloadUrl)
                assertEquals("https://github.com/$path", active.sourceUrl)
                assertEquals(id, active.bundleId)
                assertEquals(false, active.isPrerelease)
            }
        }
    }

    @Test fun numericPickerUsesRegistryIdAfterTransportFailure() = numericPicker("offline")
    @Test fun numericPickerUsesRegistryIdAfterEmptyLookup() = numericPicker("empty")
    @Test fun numericPickerUsesExactVersionWithoutCatalog() = numericPicker("unknown")
    @Test fun numericPickerNeverReusesLegacyIdOnRegistry() = numericPicker("legacy")
    @Test fun numericPickerUsesExactVersionAfterRegistryMiss() = numericPicker("missing")
    @Test fun numericPickerRetriesConflictingRegistryId() = numericPicker("wrongId")
    @Test fun numericPickerRetriesConflictingRegistryIdCold() = numericPicker("wrongId", cold = true)
    @Test fun numericPickerRetriesConflictingExactVersion() = numericPicker("wrongSource")
    @Test fun numericPickerRejectsWrongRegistryVersion() = numericPicker("version")
    @Test fun numericPickerRejectsUnidentifiedRegistryRow() = numericPicker("unidentified")
    @Test fun numericPickerRejectsConflictingLegacyRow() = numericPicker("conflict")
    @Test fun numericPickerKeepsMatchingLegacyRow() = numericPicker("match")
    @Test fun numericPickerPropagatesCancellation() = numericPicker("cancel")

    private fun numericPicker(scenario: String, cold: Boolean = false) = runBlocking {
        val legacy = ExternalBundlesEndpoints.STABLE_HOST
        val registry = ExternalBundlesEndpoints.REGISTRY_HOST
        val publisher = "https://github.com/example/patches"
        val endpoint = "https://$legacy/api/v1/bundle/42"
        val catalog = when (scenario) {
            "unknown", "wrongSource" -> null
            "legacy" -> legacy
            else -> registry
        }
        val saved = ExternalBundleMetadata(if (catalog == legacy) 42 else 901, "https://example.org/file.rvp",
            version = "v1", sourceUrl = publisher, ownerName = "example", apiHost = catalog, isPrerelease = false)
        val directory = temporary.newFolder()
        ExternalBundleMetadataStore.write(directory, saved)
        val calls = mutableListOf<Pair<String, Int?>>()
        val old = legacy to 42
        val current = registry to 901
        val exact = registry to null
        val empty = """{"data":{"catalog_generation":"g","bundle":[]}}"""
        var retry = false
        lateinit var job: kotlinx.coroutines.Job
        fun row(id: Int, owner: String = "example") = lookup(id, owner, "patches")
            .replace("\"id\":$id", "\"id\":$id,\"bundle_type\":\"patches\"")
        val reply: (Request) -> String = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val variables = Json.parseToJsonElement(body).jsonObject.getValue("variables").jsonObject
            val where = variables.getValue("where").jsonObject
            val id = where["id"]?.jsonObject?.get("_eq")?.toString()?.toIntOrNull()
            val key = request.url.host to id
            calls += key
            when (key) {
                old -> when (scenario) {
                    "offline" -> throw IOException("legacy catalog unavailable")
                    "cancel" -> { job.cancel(); empty }
                    "match" -> row(42)
                    "conflict" -> row(42, "wrong")
                    else -> empty
                }
                current -> when {
                    retry -> row(901)
                    scenario == "missing" -> empty
                    scenario == "wrongId" -> row(901, "wrong")
                    scenario == "version" -> row(901).replace("v1", "v2")
                    scenario == "unidentified" -> row(901).substringBefore("\"source\":") + "\"source\":null}]}}"
                    else -> row(901).replace("\"repo_name\":\"patches\"", "\"repo_name\":\"\"")
                }
                exact -> {
                    check(publisher in variables.getValue("source").toString())
                    check("\"version\":{\"_eq\":\"v1\"}" in where.toString())
                    check("\"is_prerelease\":{\"_eq\":false}" in where.toString())
                    row(902, if (!retry && scenario == "wrongSource") "wrong" else "example")
                        .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
                }
                else -> throw IOException("unexpected catalog lookup: $key")
            }
        }
        suspend fun open() = app.universal.patch.manager.ui.component.bundle.discoveryPickerSnapshot(
            org.koin.core.context.GlobalContext.get().get<ExternalBundlesApi>(), endpoint, publisher,
            requireNotNull(ExternalBundleMetadataStore.read(directory))
        )
        val route = when {
            scenario in listOf("match", "conflict", "cancel") -> listOf(old)
            catalog != registry -> listOf(old, exact)
            scenario == "missing" -> listOf(old, current, exact)
            else -> listOf(old, current)
        }
        suspend fun rejected() {
            assertFailsWith<IllegalArgumentException> { open() }
            assertEquals(route, calls)
            val cached = temporary.root.resolve("registry_graphql").walkTopDown().filter { it.isFile }
            assertTrue(cached.none { "wrong" in it.readText() || "901.rvp" in it.readText() })
            retry = true
        }
        if (cold) withRegistry(reply) { rejected() }
        withRegistry(reply) {
            if (scenario == "cancel") {
                val result = async { job = coroutineContext[kotlinx.coroutines.Job]!!; open() }
                assertFailsWith<CancellationException> { withTimeout(5000) { result.await() } }
                assertTrue(result.isCancelled)
                assertEquals(route, calls)
                return@withRegistry
            }
            if (!cold && scenario in listOf("conflict", "wrongId", "wrongSource", "version", "unidentified")) rejected()
            if (scenario == "conflict") return@withRegistry
            val result = runCatching { open() }
            assertEquals(if (retry) route + route else route, calls, result.toString())
            val snapshot = result.getOrThrow()
            assertEquals(if (exact in route) registry to 902 else route.last(), snapshot.apiHost to snapshot.bundleId)
            assertEquals(publisher, snapshot.sourceUrl)
            assertEquals("v1", snapshot.version)
            val before = calls.toList()
            assertEquals(snapshot, open())
            assertEquals(before + old, calls)
        }
        assertEquals(saved, ExternalBundleMetadataStore.read(directory))
    }

    @Test fun pickerIdRetriesPublisher() = pickerRetry(byId = true)
    @Test fun pickerIdRetriesPublisherCold() = pickerRetry(byId = true, cold = true)
    @Test fun pickerExactRetriesPublisher() = pickerRetry(byId = false)
    @Test fun pickerExactRetriesPublisherCold() = pickerRetry(byId = false, cold = true)
    @Test fun pickerIdSkipsPoisonedCache() = pickerRetry(byId = true, poisoned = true)
    @Test fun pickerExactSkipsPoisonedCacheCold() = pickerRetry(byId = false, poisoned = true, cold = true)

    private fun pickerRetry(byId: Boolean, cold: Boolean = false, poisoned: Boolean = false) = runBlocking {
        val publisher = "https://github.com/example/patches"
        val host = ExternalBundlesEndpoints.REGISTRY_HOST
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(host, publisher, null))
        val saved = ExternalBundleMetadata(if (byId) 42 else 0, "https://example.org/file.rvp",
            version = "v1", sourceUrl = publisher, ownerName = "example", repoName = "patches")
        val calls = mutableListOf<String>()
        val reply: (Request) -> String = { request ->
            assertEquals(host, request.url.host)
            calls += Buffer().also { request.body!!.writeTo(it) }.readUtf8().substringAfter("\"variables\":")
            val row = lookup(42, if (calls.size == 1) "wrong" else "example", "patches")
                .replace("\"id\":42", "\"id\":42,\"bundle_type\":\"patches\"")
            if (byId) row else row.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }
        fun api() = org.koin.core.context.GlobalContext.get().get<ExternalBundlesApi>()
        suspend fun open() = app.universal.patch.manager.ui.component.bundle.discoveryPickerSnapshot(
            api(), endpoint, publisher, saved
        )
        suspend fun first() {
            if (poisoned) {
                val response = if (byId) api().getBundleById(42) else api().getBundleForSource(publisher, null, "v1")
                assertEquals("wrong", (response as APIResponse.Success).data?.ownerName)
            } else assertFailsWith<IllegalArgumentException> { open() }
            val cached = temporary.root.resolve("registry_graphql").walkTopDown().filter { it.isFile }
            assertEquals(poisoned, cached.any { "wrong" in it.readText() })
            assertEquals(1, calls.size)
            assertTrue((if (byId) "\"id\":{\"_eq\":42" else "\"version\":{\"_eq\":\"v1\"") in calls.single(), calls.single())
        }
        if (cold) withRegistry(reply) { first() }
        withRegistry(reply) {
            if (!cold) first()
            val result = runCatching { open() }
            assertEquals(2, calls.size, result.toString())
            assertEquals("example", result.getOrThrow().ownerName)
            assertEquals(publisher, open().sourceUrl)
            assertEquals(2, calls.size)
        }
    }

    @Test fun legacyNumericSourceRetriesUnforced() = checkLegacySourceRetry(607)
    @Test fun legacyNumericSourceRetriesCold() = checkLegacySourceRetry(608, cold = true)
    @Test fun legacyNumericSourceRetriesForced() = checkLegacySourceRetry(609, force = true)
    @Test fun legacyNumericSourceForcedBypassesGoodCache() = checkLegacySourceRetry(610, warm = true)

    @Test fun legacySourceRejectsCompleteOwnerConflict() = checkLegacySourceRetry(611, complete = true)
    @Test fun legacySourceRejectsCompleteRepoConflictCold() = checkLegacySourceRetry(612, cold = true, complete = true)
    @Test fun legacySourceRetainsGoodReplyAfterCompleteConflict() = checkLegacySourceRetry(613, warm = true, complete = true)

    private fun checkLegacySourceRetry(
        id: Int, cold: Boolean = false, force: Boolean = false, warm: Boolean = false,
        complete: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/$id"
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "v0",
            sourceUrl = "https://github.com/example/patches", ownerName = "example", repoName = "patches")
        ExternalBundleMetadataStore.write(directory, saved)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
        val source = reopen()
        val requests = mutableListOf<String>()
        val rejected = if (warm) 2 else 1
        val reply: (Request) -> String = { request ->
            requests += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val body = if (requests.size == rejected) {
                lookup(id, if (!cold) "wrong" else if (complete) "example" else "",
                    if (cold) "wrong" else if (complete) "patches" else "")
            } else lookup(id, "example", "patches").replace("registry notes", if (requests.size < rejected) "prior" else "fixed")
            body.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }
        suspend fun reject() {
            if (warm) assertEquals("prior", numericBundle(saved, endpoint = endpoint).latestDiscoveryRelease(false).asset.description)
            assertFailsWith<IOException> {
                if (complete && !warm) source.fetchLatestChangelog() else source.fetchLatestReleaseInfo(refresh = warm)
            }
            assertEquals(0, githubLookups.get())
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            assertEquals(rejected, requests.size)
        }
        if (cold) withRegistry(reply) { reject() }
        withRegistry(reply) {
            if (!cold) reject()
            val reader = if (cold) reopen() else source
            val retry = runCatching { reader.fetchLatestReleaseInfo(refresh = force) }
            assertEquals(if (warm) "prior" else "fixed", retry.getOrNull()?.description, "Requests: ${requests.size}")
            assertEquals(2, requests.size)
            assertTrue(requests.all { "RegistrySourceBundles" in it && "github.com/example/patches" in it })
        }
    }

    @Test fun legacyPinWithoutChannelCannotMigrateAnyHistory() {
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v3/bundle" +
            "?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=v2"
        val row = PatchBundleChangelogEntry("v2", "notes", pageUrl = "https://github.com/example/patches/releases/tag/v2")
        assertEquals(null, migratedJsonHistory("$endpoint|history|channel=LATEST", listOf(row)))
    }


    @Test fun gitLabNamesakeNeverUsesOfficialFeed() = checkOfficialPublisher("gitlab.com")
    @Test fun githubPublisherUsesOfficialFeed() = checkOfficialPublisher("github.com")

    private fun checkOfficialPublisher(forge: String) = runBlocking {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val publisher = "https://$forge/ReVanced/revanced-patches"
        val endpoint = "https://$host/api/v1/bundle/ReVanced/revanced-patches/latest"
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(631, "https://example.org/old.rvp", version = "old",
            ownerName = "ReVanced", repoName = "revanced-patches", sourceUrl = publisher,
            apiHost = host, resolvedFromLookup = true, isPrerelease = false)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val registry = AtomicInteger()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertTrue("RegistrySourceBundles" in body && publisher in body)
            registry.incrementAndGet()
            lookup(631, "ReVanced", "revanced-patches").replace("https://github.com/example/patches", publisher)
                .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }) {
            val result = runCatching { source.fetchLatestChangelogAsset().asset }
            assertTrue(registry.get() > 0)
            if (forge == "github.com") {
                assertEquals(1, githubLookups.get())
                assertTrue(result.isFailure) // The fixture rejects attempts to open the official API.
            } else {
                assertEquals(0, githubLookups.get())
                val asset = result.getOrThrow()
                assertEquals("https://example.org/631.rvp", asset.downloadUrl)
                assertEquals("registry notes", asset.description)
                val reopened = requireNotNull(ExternalBundleMetadataStore.read(directory))
                assertEquals(publisher, reopened.sourceUrl)
                assertEquals(asset.downloadUrl, reopened.downloadUrl)
                assertEquals(asset.description, reopened.description)
            }
        }
    }

    @Test fun namedJsonDevReopensAfterInterruptedMigration() =
        checkLegacyJsonHandoff(online = true, fail = true, channel = "dev", named = true)
    @Test fun namedJsonLatestReopensOffline() = checkLegacyJsonHandoff(channel = "latest", named = true)
    @Test fun namedJsonCannotAdoptOppositeHistory() = checkLegacyJsonHandoff(wrongChannel = true, named = true)

    @Test fun namedV2JsonPrereleaseBeforeMigration() = checkLegacySelector("v2", "?channel=prerelease", true)
    @Test fun stableGetDropsPreviewNotesOffline() = checkLegacyNotes(false, "channel")
    @Test fun previewGetDropsStableNotesOffline() = checkLegacyNotes(true, "channel")
    @Test fun stableGetDropsSameTagPreviewNotes() = checkLegacyNotes(false, "tag")
    @Test fun stableGetDropsOtherVersionNotes() = checkLegacyNotes(false, "version")
    @Test fun previewGetDropsReplacedArtifactNotes() = checkLegacyNotes(true, "artifact")
    @Test fun stableGetDropsOtherPublisherNotes() = checkLegacyNotes(false, "publisher")
    @Test fun stableGetKeepsSameReleaseNotes() = checkLegacyNotes(false, "same")
    @Test fun previewGetKeepsSameReleaseNotes() = checkLegacyNotes(true, "same")
    @Test fun previewGetUsesFreshNotes() = checkLegacyNotes(true, "fresh")

    private fun checkLegacyNotes(preview: Boolean, scenario: String) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val channel = if (preview) "prerelease" else "stable"
        val endpoint = "https://$host/api/v2/bundle/example/patches/latest?channel=$channel"
        val url = "https://example.org/bundle.rvp"
        val saved = ExternalBundleMetadata(0, if (scenario == "artifact") "$url.old" else url,
            version = if (scenario in listOf("channel", "version")) "old" else "v1",
            ownerName = "example", repoName = "patches", description = "previous notes",
            sourceUrl = if (scenario == "publisher") "https://github.com/other/project" else "https://github.com/example/patches",
            isPrerelease = if (scenario in listOf("channel", "tag", "fresh")) !preview else preview,
            apiHost = host, resolvedFromLookup = true)
        val store = ExternalBundleMetadataStore
        store.write(directory, saved)
        val body = if (scenario == "fresh") "new notes" else " "
        var gets = 0
        withRegistry(reply = { request ->
            if (request.method == "GET") {
                gets++
                """{"download_url":"$url","version":"v1","description":"$body","created_at":"2026-01-01T00:00:00Z"}"""
            } else """{"data":{"catalog_generation":"g","source":[{"bundles":[]}]}}"""
        }) {
            assertEquals("v1", numericBundle(saved, directory, endpoint).latestDiscoveryRelease(true).asset.version)
            assertEquals(1, gets)
        }
        val cold = temporary.newFolder()
        directory.copyRecursively(cold)
        val disk = requireNotNull(store.read(cold))
        assertEquals(preview, disk.isPrerelease)
        assertEquals("v1", disk.version)
        val expected = if (scenario == "same") "previous notes" else body.trim()
        if (scenario == "channel") {
            withRegistry(reply = { throw IOException("offline") }, timeoutEndpoint = endpoint) {
                val asset = numericBundle(disk, cold, endpoint).fetchLatestChangelogAsset().asset
                assertEquals("v1", asset.version)
                assertEquals(expected, asset.description, "Cold $channel GET: $scenario")
            }
        }
        assertEquals(expected, disk.description.orEmpty(), "Saved $channel GET: $scenario")
    }

    @Test fun historyRenameRejectsStaleChannel() = checkRenamedSelection(false)
    @Test fun historyRenameRejectsStalePin() = checkRenamedSelection(true)
    @Test fun historyRenameDuringDownloadBlocksPublication() = checkRenamedSelection(false, late = true)
    @Test fun historyAliasAllowsChannelSelection() = checkRenamedSelection(false, alias = true)

    private fun checkRenamedSelection(pinned: Boolean, late: Boolean = false, alias: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/v1/bundle/1231"
        val publisher = "https://github.com/example/patches"
        val saved = ExternalBundleMetadata(1231, "https://example.org/old.rvp", version = "old",
            sourceUrl = publisher, apiHost = host, isPrerelease = false)
        val store = ExternalBundleMetadataStore
        store.write(directory, saved)
        val active = numericBundle(saved, directory, endpoint)
        val selected = requireNotNull(registryBundleIconSource(endpoint, saved.sourceUrl)).sourceUrl
        val target = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST,
            selected, if (pinned) null else true)).replace("version=latest", if (pinned) "version=v1" else "version=latest")
        val path = if (alias) "Example/Patches.git" else "new/project"
        val renamed = lookup(1231, path.substringBefore('/'), path.substringAfter('/')).replace("example/patches", path)
        val preview = lookup(1232, "example", "patches").replace("\"version\"", "\"is_prerelease\":true,\"version\"")
            .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        var ids = 0
        withRegistry(reply = { request ->
            when {
                request.method == "GET" -> """{"download_url":"https://example.org/1232.rvp","version":"v1",
                    "description":"pinned","created_at":"2026-01-01T00:00:00Z"}"""
                request.url.host == host -> { ids++; renamed }
                else -> preview
            }
        }, artifact = discoveryArchive("v1")) {
            suspend fun rename() {
                runCatching { active.fetchHistoricalChangelogEntries() }
                assertTrue(ids > 0)
                assertEquals("https://github.com/$path", store.read(directory)?.sourceUrl)
                assertEquals(endpoint, active.endpoint)
            }
            if (!late) rename()
            val candidate = numericBundle(requireNotNull(store.read(directory)), directory, target)
            val staged = runCatching { candidate.stageReleaseSelection(endpoint) }
            if (!alias && !late) {
                assertTrue(staged.isFailure, "Staged stale $target over ${store.read(directory)?.sourceUrl}")
                return@withRegistry
            }
            staged.getOrThrow()
            try {
                candidate.fetchLatestReleaseInfo(refresh = true)
                assertEquals("v1", candidate.downloadLatest().versionSignature)
                if (late) rename()
                val before = requireNotNull(store.read(directory))
                val result = runCatching {
                    candidate.commitReleaseSelection(RepositoryBundleSettings(usePrereleases = true),
                        rolledBack = { true }, onDurableChange = { error("Unexpected commit recovery") }) { it() }
                }
                if (alias) {
                    result.getOrThrow()
                    assertEquals(1232, store.read(directory)?.bundleId)
                } else {
                    assertTrue(result.isFailure, "Published stale selection after history rename")
                    assertEquals(before, store.read(directory))
                    assertFalse(directory.resolve("patches.jar").exists())
                    assertFalse(directory.resolve("installed_artifact_url").exists())
                }
            } finally {
                candidate.discardReleaseSelection()
            }
        }
    }

    @Test fun interruptedStableMigrationRejectsPreview() = checkInterruptedChannel(1101, false, true)
    @Test fun interruptedPreviewMigrationRejectsStable() = checkInterruptedChannel(1102, true, false)
    @Test fun interruptedStableMigrationKeepsStable() = checkInterruptedChannel(1103, false, false)
    @Test fun interruptedPreviewMigrationKeepsPreview() = checkInterruptedChannel(1104, true, true)
    @Test fun interruptedAnyMigrationKeepsPreview() = checkInterruptedChannel(1105, null, true)

    private fun checkInterruptedChannel(id: Int, selected: Boolean?, preview: Boolean) = runBlocking {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/" + when (selected) {
            null -> "v2/bundle/example/patches/latest?channel=any"
            true -> "v1/bundle/example/patches/latest?prerelease=true"
            false -> "v1/bundle/example/patches/latest"
        }
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint))))
        assertEquals(selected, target.prerelease)
        val version = if (preview) "preview" else "stable"
        val saved = ExternalBundleMetadata(id, "https://example.org/$version.rvp", version = version,
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
            isPrerelease = preview, apiHost = host, resolvedFromLookup = true)
        val directory = temporary.newFolder()
        val store = ExternalBundleMetadataStore
        store.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        fun reopen(dir: File, url: String) = ExternalGraphqlPatchBundle("Test", source.uid, null, null, null,
            null, null, dir, url, false, true, null, true, requireNotNull(store.read(dir)))
        assertTrue(source.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
        // Room still has the legacy endpoint. Copy the actual sidecar without the in-memory migration map.
        val cold = temporary.newFolder()
        directory.copyRecursively(cold)
        assertEquals(null, store.migrationTarget(cold, source.uid, endpoint))
        val interrupted = reopen(cold, endpoint)
        val disk = requireNotNull(store.read(cold))
        assertEquals(target.endpoint, store.migrationTarget(cold, source.uid, endpoint))
        assertEquals(0, disk.bundleId)
        assertEquals(saved.downloadUrl, disk.downloadUrl)
        withRegistry(reply = { throw IOException("offline") }, timeoutEndpoint = endpoint.takeIf { selected == null }) {
            val result = runCatching { interrupted.fetchLatestReleaseInfo() }
            if (selected != null && selected != preview) {
                assertTrue(result.isFailure, "Offline migration published ${result.getOrNull()?.version} for prerelease=$selected")
                assertEquals(null, interrupted.latestPublishedRelease())
            } else assertEquals(saved.downloadUrl, result.getOrThrow().downloadUrl)
            if (selected != null) assertEquals(preview, disk.isPrerelease)
            assertEquals(disk, store.read(cold))
            assertTrue(interrupted.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
            assertEquals(disk, store.read(cold))
        }
        // After Room commits, a registry lookup must select the new release, not reuse the old payload.
        withRegistry(reply = {
            lookup(634, "example", "patches")
                .replace("\"version\"", "\"is_prerelease\":${selected ?: preview},\"version\"")
                .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }) {
            val migrated = reopen(cold, target.endpoint)
            assertEquals("https://example.org/634.rvp", migrated.fetchLatestReleaseInfo().downloadUrl)
            val updated = requireNotNull(store.read(cold))
            assertEquals(634, updated.bundleId)
            assertEquals(selected, updated.isPrerelease)
            assertEquals(disk.numericMigration, updated.numericMigration)
        }
    }

    @Test fun interruptedV3StableRejectsGitLabNamesake() = checkInterruptedPublisher(1106, "gitlab.com")
    @Test fun interruptedV3StableKeepsGitHubAlias() = checkInterruptedPublisher(1107, "github.com")

    private fun checkInterruptedPublisher(id: Int, forge: String) = runBlocking {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val publisher = "https://github.com/example/patches"
        val endpoint = "https://$host/api/v3/bundle?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches" +
            "&version=latest&channel=stable"
        val saved = ExternalBundleMetadata(id, "https://example.org/$forge.rvp", version = "old",
            ownerName = "example", repoName = "patches", description = "$forge notes",
            sourceUrl = if (forge == "github.com") "http://github.com/Example/Patches.git/" else "https://$forge/example/patches",
            isPrerelease = false, apiHost = host, resolvedFromLookup = true)
        val legacy = requireNotNull(legacyDiscoveryEndpoint(endpoint))
        val target = requireNotNull(discoveryRegistryMigration(legacy, saved.sourceUrl, saved.ownerName, saved.repoName))
        assertEquals(publisher, target.sourceUrl)
        assertEquals(false, target.prerelease)
        val directory = temporary.newFolder()
        val store = ExternalBundleMetadataStore
        store.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val historyKey = "$endpoint|history|owner=example|repo=patches|prerelease=false"
        BundleChangelogStore(directory).write(historyKey, entries)
        val migrated = source.hydrateDiscoveryMetadata(target, null, null, target.endpoint)
        // Simulate process loss before the Room upsert, without the store's in-memory migration map.
        val cold = temporary.newFolder()
        directory.copyRecursively(cold)
        assertEquals(null, store.migrationTarget(cold, source.uid, endpoint))
        fun reopen(url: String) = ExternalGraphqlPatchBundle("Test", source.uid, null, null, null,
            null, null, cold, url, false, true, null, true, requireNotNull(store.read(cold)))
        val interrupted = reopen(endpoint)
        val disk = requireNotNull(store.read(cold))
        val matching = forge == "github.com"
        val expected = if (matching) entries else emptyList()
        withRegistry(reply = { throw IOException("offline") }, timeoutEndpoint = endpoint) {
            val result = runCatching { interrupted.fetchLatestReleaseInfo() }
            if (matching) {
                assertEquals(saved.downloadUrl, result.getOrThrow().downloadUrl)
                assertEquals(saved.description, interrupted.latestPublishedRelease()?.asset?.description)
                assertEquals(0, disk.bundleId)
                assertEquals(target.endpoint, store.migrationTarget(cold, source.uid, endpoint))
            } else {
                assertTrue(result.exceptionOrNull() is IOException,
                    "Foreign release published as GitHub: ${result.getOrNull()?.description}")
                assertEquals(null, interrupted.latestPublishedRelease())
                assertEquals(saved, disk)
                assertEquals(null, store.migrationTarget(cold, source.uid, endpoint))
            }
            assertEquals(matching, migrated)
            assertEquals(expected, BundleChangelogStore(cold).read(interrupted.changelogHistoryIdentity()))
            assertEquals(matching, interrupted.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
            assertEquals(disk, store.read(cold))
        }
        val requests = AtomicInteger()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertTrue("RegistrySourceBundles" in body && publisher in body)
            requests.incrementAndGet()
            lookup(635, "example", "patches").replace("\"version\"", "\"is_prerelease\":false,\"version\"")
                .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }) {
            val api = org.koin.core.context.GlobalContext.get().get<ExternalBundlesApi>()
            val reply = requireNotNull(api.lookupDiscoveryHydration(target, "latest"))
            val selected = requireNotNull(reply.selected).toExternalBundleMetadata(target.prerelease)
            assertTrue(requests.get() > 0)
            assertTrue(interrupted.hydrateDiscoveryMetadata(target, selected, reply.icons, target.endpoint))
            val updated = requireNotNull(store.read(cold))
            assertEquals(publisher, updated.sourceUrl)
            assertEquals("https://example.org/635.rvp", updated.downloadUrl)
            assertEquals(false, updated.isPrerelease)
            assertEquals(target.endpoint, store.migrationTarget(cold, source.uid, endpoint))
            val registry = reopen(target.endpoint)
            assertEquals(expected, BundleChangelogStore(cold).read(registry.changelogHistoryIdentity()))
            assertEquals("registry notes", registry.fetchLatestReleaseInfo().description)
        }
    }

    @Test fun unversionedPreviewIgnoresStableJsonHistory() = checkNamedRead("api/v2/bundle/example/patches?channel=prerelease", true)
    @Test fun mixedStableIgnoresPreviewJsonHistory() = checkNamedRead("Api/V1/Bundle/example/patches/latest?prerelease=FALSE", false)
    @Test fun unversionedAnyOverridesJsonSettings() = checkNamedRead("API/V2/BUNDLE/example/patches?channel=Any", null)
    @Test fun unversionedPreviewOverridesStableSidecar() = checkNamedRead("api/v2/bundle/example/patches?channel=prerelease", true, graphql = true)
    @Test fun mixedStableOverridesPreviewSidecar() = checkNamedRead("Api/V1/Bundle/example/patches?prerelease=false", false, graphql = true)
    @Test fun mixedAnyOverridesPreviewSidecar() = checkNamedRead("API/V2/BUNDLE/example/patches/latest?channel=any", null, graphql = true)
    @Test fun unversionedPreviewRejectsStableId() = checkNamedChannel(5411, true, path = "api/v2/bundle/example/patches?channel=prerelease")
    @Test fun mixedStableRejectsPreviewId() = checkNamedChannel(5412, false, path = "API/V1/BUNDLE/example/patches?prerelease=false")

    private val unversionedV3 = "api/v3/bundle?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches"
    @Test fun unversionedV3PreviewIgnoresStableJsonHistory() = checkNamedRead("$unversionedV3&channel=prerelease", true)
    @Test fun unversionedV3StableOverridesPreviewSidecar() = checkNamedRead("$unversionedV3&channel=stable", false, graphql = true)
    @Test fun unversionedV3AnyOverridesJsonSettings() = checkNamedRead("$unversionedV3&channel=any", null)
    @Test fun unversionedV3PreviewRejectsStableId() = checkNamedChannel(5413, true, path = "$unversionedV3&channel=prerelease")
    @Test fun repeatedExtrasV3PinOverridesPreviewHistory() =
        checkNamedRead("$unversionedV3&version=Tag%2F2&channel=stable&x=a&x=b", false)
    @Test fun repeatedExtrasV3AnyOverridesSidecar() =
        checkNamedRead("$unversionedV3&version=latest&channel=any&x=a&x=b", null, graphql = true)
    @Test fun repeatedExtrasV1DefaultIgnoresPreviewJsonHistory() =
        checkNamedRead("api/v1/bundle/example/patches/latest?x=a&x=b", false)
    @Test fun repeatedExtrasV1DefaultOverridesPreviewSidecar() =
        checkNamedRead("api/v1/bundle/example/patches/latest?x=a&x=b", false, graphql = true)
    @Test fun registryV1RepeatedExtrasRejectPreviewPending() =
        checkPendingNamedAsset(5441, "v1", "x=a&x=b", reject = true)
    @Test fun registryV1RepeatedExtrasRejectPreviewAfterRestart() =
        checkPendingNamedAsset(5442, "v1", "x=a&x=b", reject = true, reopen = true)
    @Test fun registryV1RepeatedSelectorKeepsSavedPreview() =
        checkPendingNamedAsset(5443, "v1", "prerelease=false&prerelease=true")
    @Test fun registryV1RepeatedExtrasKeepExplicitPreview() =
        checkPendingNamedAsset(5444, "v1", "prerelease=true&x=a&x=b")
    @Test fun repeatedExtrasV1OverridesStableHistory() =
        checkNamedRead("api/v1/bundle/example/patches/latest?prerelease=true&x=a&x=b", true)
    @Test fun repeatedExtrasV2OverridesPreviewSidecar() =
        checkNamedRead("api/v2/bundle/example/patches/latest?channel=stable&x=a&x=b", false, graphql = true)

    @Test fun registryUnversionedPreviewIgnoresStableJsonHistory() =
        checkNamedRead("$unversionedV3&channel=prerelease", true, registry = true)
    @Test fun registryUnversionedStableIgnoresPreviewJsonHistory() =
        checkNamedRead("$unversionedV3&channel=release", false, registry = true)
    @Test fun registryUnversionedAnyOverridesJsonSettings() =
        checkNamedRead("$unversionedV3&channel=any", null, registry = true)
    @Test fun registryUnversionedPreviewOverridesStableSidecar() =
        checkNamedRead("$unversionedV3&channel=prerelease", true, graphql = true, registry = true)

    private fun checkNamedRead(
        path: String, selected: Boolean?, graphql: Boolean = false, registry: Boolean = false
    ) = runBlocking {
        val hosts = if (registry) listOf(ExternalBundlesEndpoints.REGISTRY_HOST)
            else listOf(ExternalBundlesEndpoints.STABLE_HOST, ExternalBundlesEndpoints.DEV_HOST)
        for (host in hosts) {
            val endpoint = "https://$host/$path"
            assertEquals(null, legacyDiscoveryEndpoint(endpoint))
            val directory = temporary.newFolder()
            val preview = selected != true
            val saved = ExternalBundleMetadata(5410, "https://example.org/old.rvp", version = "old",
                ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
                isPrerelease = preview, apiHost = host, resolvedFromLookup = true)
            if (graphql) ExternalBundleMetadataStore.write(directory, saved)
            fun open(dir: File) = if (graphql) numericBundle(requireNotNull(ExternalBundleMetadataStore.read(dir)), dir, endpoint)
                else JsonPatchBundle("Test", 736410, null, null, null, null, null, dir,
                    endpoint, false, true, null, true, usePrereleases = preview)
            val old = if (graphql) "$endpoint|history|owner=example|repo=patches|prerelease=$preview"
                else "$endpoint|history|channel=" + if (preview) "PRERELEASE" else "RELEASE"
            val store = BundleChangelogStore(directory)
            store.write(old, entries)
            assertEquals(entries, store.read(old))
            val cold = temporary.newFolder()
            directory.copyRecursively(cold)
            for (dir in listOf(directory, cold)) {
                val source = open(dir)
                val key = source.changelogHistoryIdentity()
                assertTrue(BundleChangelogStore(dir).read(key).isEmpty(), "Reused settings history for $path")
                if (source is ExternalGraphqlPatchBundle) {
                    assertEquals(selected, source.changelogOrigin().prerelease)
                    assertTrue("|prerelease=$selected" in key)
                } else {
                    val channel = when (selected) { true -> "PRERELEASE"; false -> "RELEASE"; null -> "LATEST" }
                    assertEquals("$endpoint|history|channel=$channel", key)
                }
                BundleChangelogStore(dir).write(key, entries)
                assertEquals(entries, BundleChangelogStore(dir).read(open(dir).changelogHistoryIdentity()))
            }
        }
    }

    @Test fun namedV1DefaultBeforeMigration() = checkLegacySelector("v1", "", false)
    @Test fun namedV1PrereleaseBeforeMigration() = checkLegacySelector("v1", "?prerelease=true", true)
    @Test fun namedV2DevBeforeMigration() = checkLegacySelector("v2", "?channel=dev", true)
    @Test fun namedV2ReleaseBeforeMigration() = checkLegacySelector("v2", "?channel=release", false)
    @Test fun namedV2LatestBeforeMigration() = checkLegacySelector("v2", "?channel=latest", null)
    @Test fun legacyV3DevBeforeMigration() = checkLegacySelector("v3", "&channel=dev", true)
    @Test fun legacyV3ReleaseBeforeMigration() = checkLegacySelector("v3", "&channel=release", false)
    @Test fun legacyV3LatestBeforeMigration() = checkLegacySelector("v3", "&channel=latest", null)

    private fun checkLegacySelector(api: String, query: String, expected: Boolean?) = runBlocking {
        for (host in listOf(ExternalBundlesEndpoints.STABLE_HOST, ExternalBundlesEndpoints.DEV_HOST)) {
            val endpoint = "https://$host/api/$api/bundle" + if (api == "v3") {
                "?source_url=https://github.com/example/patches&version=latest$query"
            } else "/example/patches/latest$query"
            val directory = temporary.newFolder()
            val json = JsonPatchBundle("Test", 731632, null, null, null, null, null, directory,
                endpoint, false, true, null, true, usePrereleases = expected != true)
            val saved = ExternalBundleMetadata(632, "https://example.org/632.rvp", version = "v1",
                ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
                apiHost = host, isPrerelease = expected != true)
            val external = numericBundle(saved, directory, endpoint)
            val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint))))
            assertEquals(expected, target.prerelease)
            assertEquals(expected, external.changelogOrigin().prerelease, endpoint)
            val channel = when (expected) { true -> "PRERELEASE"; false -> "RELEASE"; null -> "LATEST" }
            assertEquals("$endpoint|history|channel=$channel", json.changelogHistoryIdentity())
            val key = external.changelogHistoryIdentity()
            val store = BundleChangelogStore(directory)
            ExternalBundleMetadataStore.write(directory, saved)
            store.write(key, entries)
            store.prepareDiscoveryMigration(external, target.endpoint, saved)
            assertEquals(entries, BundleChangelogStore(directory).read(key))
            assertTrue(external.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
            val reopened = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, target.endpoint)
            assertEquals(expected, reopened.changelogOrigin().prerelease)
            assertEquals(entries, BundleChangelogStore(directory).read(reopened.changelogHistoryIdentity()))
        }
    }

    @Test fun ambiguousLegacySelectorsCannotOverrideSettings() = runBlocking {
        val root = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api"
        for (path in listOf("v2/bundle/example/patches", "V2/BUNDLE/example/patches?channel=stable&channel=dev",
            "V1/BUNDLE/example/patches?prerelease=false&prerelease=true", "v1/bundle/example/patches",
            "v2/bundle/example/patches/latest", "v2/bundle/example/patches/latest?channel=bad",
            "v2/bundle/example/patches/latest?channel=stable&channel=dev", "v2/bundle/example/patches/v2?channel=stable",
            "v3/bundle?source_url=https://github.com/example/patches&version=latest&channel=stable&channel=dev",
            "v1/bundle/example/patches/latest?prerelease=false&prerelease=true")) {
            val endpoint = "$root/$path"
            assertEquals(null, legacyDiscoveryEndpoint(endpoint))
            val json = JsonPatchBundle("Test", 731633, null, null, null, null, null, temporary.newFolder(),
                endpoint, false, true, null, true, usePrereleases = true)
            assertEquals("$endpoint|history|channel=PRERELEASE", json.changelogHistoryIdentity())
            val saved = ExternalBundleMetadata(633, "https://example.org/633.rvp", version = "v1", isPrerelease = true)
            assertEquals(true, numericBundle(saved, endpoint = endpoint).changelogOrigin().prerelease, endpoint)
        }
    }

    @Test fun malformedV1PrereleaseIsNotStableDefault() {
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/example/patches/latest"
        for (value in listOf("", "bad")) assertEquals(null, legacyDiscoveryEndpoint("$endpoint?prerelease=$value"))
    }

    @Test fun legacyJsonPrereleaseHandoff() = checkLegacyJsonHandoff(channel = "prerelease")
    @Test fun legacyJsonAnyHandoff() = checkLegacyJsonHandoff(channel = "any", online = true)
    @Test fun legacyJsonChannelAliasesAndPins() = runBlocking {
        for (host in listOf(ExternalBundlesEndpoints.STABLE_HOST, ExternalBundlesEndpoints.DEV_HOST)) {
            val base = "https://$host/api/v3/bundle?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=v2"
            for ((suffix, expected) in listOf("&channel=dev" to "PRERELEASE", "&channel=latest" to "LATEST",
                "&channel=release" to "RELEASE", "" to "PRERELEASE", "&channel=bad" to "PRERELEASE",
                "&channel=any&channel=dev" to "PRERELEASE")) {
                val url = base + suffix
                val source = JsonPatchBundle("Test", 731611, null, null, null, null, null, temporary.newFolder(),
                    url, false, true, null, true, usePrereleases = true)
                val pinned = source.withRepositorySettings(source.repositorySettings.withVersionSelection(true))
                assertEquals("$url|history|channel=$expected", source.changelogHistoryIdentity())
                assertEquals(source.changelogHistoryIdentity(), pinned.changelogHistoryIdentity())
            }
        }
    }


    private fun checkLegacyJsonHandoff(
        online: Boolean = false, fail: Boolean = false, wrongChannel: Boolean = false, channel: String = "stable",
        named: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = if (named) {
            "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v2/bundle/example/patches/latest?channel=$channel"
        } else "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v3/bundle" +
            "?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=latest&channel=$channel"
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint))))
        fun json(url: String) = JsonPatchBundle("Test", 731590, null, null, null, null, null, directory,
            url, false, true, null, true, usePrereleases = wrongChannel)
        val original = json(endpoint)
        val key = if (wrongChannel) "$endpoint|history|channel=PRERELEASE" else original.changelogHistoryIdentity()
        val skipped = PatchBundleChangelogEntry("v2", "skipped", 20,
            "https://github.com/Example/Patches/releases/tag/v2", true)
        val rows = listOf(skipped, skipped.copy(pageUrl = "https://github.com/mirror/files/releases/tag/v2"),
            skipped.copy(pageUrl = null), skipped.copy(pageUrl = "https://github.com/example/patches/releases/tag/v1"))
        val store = BundleChangelogStore(directory)
        store.write(key, rows)
        val saved = store.read(key)
        val metadata = ExternalBundleMetadata(590, "https://example.org/590.rvp", version = "v3",
            ownerName = "example", repoName = "patches", sourceUrl = target.sourceUrl,
            apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, isPrerelease = target.prerelease, resolvedFromLookup = true)
        suspend fun migrate() = original.hydrateDiscoveryMetadata(target, metadata.takeIf { online }, null, target.endpoint)
        if (fail) {
            val blocked = directory.resolve("external_bundle.json")
            assertTrue(blocked.mkdir())
            assertFailsWith<IOException> { migrate() }
            assertEquals(saved, BundleChangelogStore(directory).read(key))
            assertTrue(blocked.delete())
        }
        assertTrue(migrate())
        val expected = if (wrongChannel) emptyList() else listOf(skipped)
        val migrated = json(target.endpoint)
        if (!online) {
            assertEquals(null, ExternalBundleMetadataStore.read(directory))
            assertEquals(expected, BundleChangelogStore(directory).read(migrated.changelogHistoryIdentity()))
            assertTrue(migrated.hydrateDiscoveryMetadata(target, metadata, null, null))
        }
        val cold = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, target.endpoint)
        assertEquals(expected, BundleChangelogStore(directory).read(cold.changelogHistoryIdentity()))
    }

    @Test fun devFallbackRejectsOwner() = checkLegacyFallback(951, true, "other", "patches")
    @Test fun devFallbackRejectsRepo() = checkLegacyFallback(952, true, "example", "other")
    @Test fun stableFallbackRejectsOwner() = checkLegacyFallback(953, false, "other", "patches")
    @Test fun stableFallbackRejectsRepo() = checkLegacyFallback(954, false, "example", "other")
    @Test fun devFallbackRejectsPartialOwner() = checkLegacyFallback(955, true, "other", null)
    @Test fun stableFallbackRejectsPartialRepo() = checkLegacyFallback(956, false, null, "other")
    @Test fun devFallbackKeepsAlias() = checkLegacyFallback(957, true, "Example", "Patches.git", accept = true)
    @Test fun stableFallbackKeepsPartialOwner() = checkLegacyFallback(958, false, "example", null, accept = true)
    @Test fun devFallbackKeepsPartialRepo() = checkLegacyFallback(959, true, null, "patches", accept = true)
    @Test fun stableFallbackKeepsUrlOnly() = checkLegacyFallback(960, false, null, null, accept = true)

    private fun checkLegacyFallback(id: Int, dev: Boolean, owner: String?, repo: String?, accept: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val host = if (dev) ExternalBundlesEndpoints.DEV_HOST else ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/v1/bundle/example/patches/latest"
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = owner, repoName = repo, sourceUrl = "https://github.com/example/patches",
            description = "saved summary", isPrerelease = false, apiHost = host, resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, saved)
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            val query = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            if ("RegistrySourceBundles" in query) {
                requests += "source"
                """{"data":{"catalog_generation":"g","source":[{"bundles":[]}]}}"""
            } else {
                requests += "id"
                """{"data":{"catalog_generation":"g","bundle":[]}}"""
            }
        }) {
            val source = numericBundle(saved, directory, endpoint)
            val latest = runCatching { source.fetchLatestChangelog() }
            assertEquals(listOf("source", "id"), requests)
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            if (accept) {
                assertEquals("saved summary", latest.getOrThrow().asset.description)
                assertEquals(saved.downloadUrl, source.latestPublishedRelease()?.asset?.downloadUrl)
            } else {
                assertTrue(latest.exceptionOrNull() is IOException,
                    "Unexpected fallback: ${latest.getOrNull()?.asset?.description}, ${source.latestPublishedRelease()?.asset?.downloadUrl}")
                assertEquals(null, source.latestPublishedRelease())
                assertEquals(0, githubLookups.get())
                assertTrue(BundleChangelogStore(directory).read(source.changelogHistoryIdentity()).isEmpty())
            }
        }
    }

    @Test fun missingV2PreviewRejectsStableIdWarm() = checkInheritedChannel(5201, true)
    @Test fun missingV2StableRejectsPreviewIdCold() = checkInheritedChannel(5202, false, cold = true)
    @Test fun duplicateV2KeepsPreviewOnIdFallback() =
        checkInheritedChannel(5203, true, "?channel=dev&channel=stable", cold = true)
    @Test fun invalidV2KeepsStableOnIdFallback() = checkInheritedChannel(5204, false, "?channel=invalid")
    @Test fun missingV2AnyAcceptsPreviewId() = checkInheritedChannel(5205, null)
    @Test fun explicitV2AnyOverridesSavedPreview() = checkInheritedChannel(5206, true, "?channel=any")
    @Test fun missingV2PreviewAcceptsMatchingSource() = checkInheritedChannel(5207, true, bySource = true)
    @Test fun missingV2StableAcceptsMatchingSource() = checkInheritedChannel(5208, false, bySource = true)

    private fun checkInheritedChannel(
        id: Int, preference: Boolean?, query: String = "", cold: Boolean = false, bySource: Boolean = false
    ) = runBlocking {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/v2/bundle/example/patches/latest$query"
        val any = query == "?channel=any"
        val selected = preference.takeUnless { any }
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
            isPrerelease = preference, apiHost = host, resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, saved)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
        val source = reopen()
        val key = source.changelogHistoryIdentity()
        assertEquals(selected, source.changelogOrigin().prerelease)
        val calls = mutableListOf<String>()
        fun row(preview: Boolean, notes: String) = lookup(id, "example", "patches")
            .replace("\"version\"", "\"is_prerelease\":$preview,\"version\"").replace("registry notes", notes)
        val reply: (Request) -> String = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val where = Json.parseToJsonElement(body).jsonObject.getValue("variables").jsonObject.getValue("where").jsonObject
            if ("RegistrySourceBundles" in body) {
                calls += "source"
                assertEquals(selected?.toString(), where["is_prerelease"]?.jsonObject?.get("_eq")?.toString())
                if (bySource) row(requireNotNull(selected), "matching source")
                    .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
                else """{"data":{"catalog_generation":"g","source":[{"bundles":[]}]}}"""
            } else {
                assertEquals(host, request.url.host)
                assertEquals(id.toString(), where.getValue("id").jsonObject.getValue("_eq").toString())
                calls += "id"
                when {
                    selected == null -> row(preference != true, "any channel")
                    calls.count { it == "id" } == 1 -> row(!selected, "wrong channel")
                    else -> row(selected, "corrected channel")
                }
            }
        }
        suspend fun reject() {
            val first = runCatching { source.fetchLatestChangelogAsset() }
            assertEquals(listOf("source", "id"), calls)
            assertTrue(first.exceptionOrNull() is IOException,
                "Rejected ID required, got ${first.getOrNull()?.asset?.description}, saved ${ExternalBundleMetadataStore.read(directory)?.isPrerelease}")
            assertEquals(null, source.latestPublishedRelease())
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            assertEquals(key, source.changelogHistoryIdentity())
            assertEquals(key, reopen().changelogHistoryIdentity())
            assertTrue(temporary.root.walkTopDown().filter { it.isFile }.none { "wrong channel" in it.readText() })
        }
        if (cold) withRegistry(reply) { reject() }
        withRegistry(reply, timeoutEndpoint = endpoint.takeIf { any }) {
            if (!cold && !bySource && selected != null) reject()
            val reader = if (cold) reopen() else source
            val asset = reader.fetchLatestReleaseInfo()
            val notes = when {
                bySource -> "matching source"
                selected == null -> "any channel"
                else -> "corrected channel"
            }
            assertEquals(notes, asset.description)
            assertEquals(when {
                bySource -> listOf("source")
                selected == null -> listOf("source", "id")
                else -> listOf("source", "id", "id")
            }, calls)
            val updated = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(notes, updated.description)
            assertEquals(selected, updated.isPrerelease)
            assertEquals(selected, reopen().changelogOrigin().prerelease)
        }
    }

    @Test fun namedStableRejectsPrereleaseId() = checkNamedChannel(657, false)
    @Test fun namedPrereleaseRejectsStableId() = checkNamedChannel(658, true)
    @Test fun namedStableRejectsSavedPrereleaseAsset() = checkNamedChannel(659, false, missing = true)
    @Test fun namedPrereleaseRejectsSavedStableAsset() = checkNamedChannel(660, true, missing = true)

    @Test fun namedStableKeepsSavedStableAsset() = checkNamedChannel(663, false, missing = true, matching = true)
    @Test fun namedPrereleaseKeepsSavedPrereleaseAsset() = checkNamedChannel(664, true, missing = true, matching = true)

    @Test fun namedV2PendingRejectsPreviewHistory() = checkNamedSnapshotHistory("v2", false, pending = true)
    @Test fun namedV2UnforcedRejectsStableHistory() = checkNamedSnapshotHistory("v2", true)
    @Test fun namedV2UnforcedRejectsPreviewHistory() = checkNamedSnapshotHistory("v2", false)
    @Test fun namedV1PendingRejectsStableHistory() = checkNamedSnapshotHistory("v1", true, pending = true)
    @Test fun namedV1UnforcedRejectsPreviewHistory() = checkNamedSnapshotHistory("v1", false)
    @Test fun namedV1DefaultRejectsPreviewHistory() = checkNamedSnapshotHistory("v1", false, default = true)
    @Test fun explicitV3PendingRejectsPreviewHistory() = checkNamedSnapshotHistory("v3", false, pending = true)
    @Test fun explicitV3UnforcedRejectsStableHistory() = checkNamedSnapshotHistory("v3", true)
    @Test fun namedV2PendingKeepsStableHistory() = checkNamedSnapshotHistory("v2", false, pending = true, savedPre = false)
    @Test fun namedV1UnforcedKeepsPreviewHistory() = checkNamedSnapshotHistory("v1", true, savedPre = true)
    @Test fun namedV2UnforcedKeepsAnyHistory() = checkNamedSnapshotHistory("v2", null)
    @Test fun explicitV3PendingKeepsAnyHistory() = checkNamedSnapshotHistory("v3", null, pending = true)
    @Test fun namedV2ImportedPreferenceKeepsHistory() = checkNamedSnapshotHistory("v2", false, id = 0)

    @Test fun namedV2PendingRejectsForeignOwnerHistory() =
        checkNamedSnapshotHistory("v2", false, pending = true, savedPre = false, owner = "other", conflict = true)
    @Test fun namedV1UnforcedRejectsForeignOwnerHistory() =
        checkNamedSnapshotHistory("v1", false, savedPre = false, owner = "other", conflict = true)
    @Test fun namedV2UnforcedRejectsPartialRepoHistory() =
        checkNamedSnapshotHistory("v2", false, savedPre = false, owner = null, repo = "other", conflict = true)
    @Test fun explicitV3PendingRejectsPartialOwnerHistory() =
        checkNamedSnapshotHistory("v3", null, pending = true, owner = "other", repo = null, conflict = true)
    @Test fun namedV2HydrationRejectsForeignOwnerHistory() =
        checkNamedSnapshotHistory("v2", false, savedPre = false, owner = "other", conflict = true, hydrateFirst = true)
    @Test fun namedV2PendingKeepsOwnerAliasHistory() =
        checkNamedSnapshotHistory("v2", false, pending = true, savedPre = false, owner = " Example ", repo = null)
    @Test fun namedV1UnforcedKeepsRepoAliasHistory() =
        checkNamedSnapshotHistory("v1", false, savedPre = false, owner = null, repo = "Patches.git")
    @Test fun explicitV3PendingKeepsNamelessHistory() =
        checkNamedSnapshotHistory("v3", null, pending = true, owner = null, repo = null)

    private fun checkNamedSnapshotHistory(
        api: String, selected: Boolean?, pending: Boolean = false, savedPre: Boolean = selected != true,
        default: Boolean = false, id: Int = 5121, owner: String? = "example", repo: String? = "patches",
        conflict: Boolean = false, hydrateFirst: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val publisher = "https://github.com/example/patches"
        val channel = when (selected) { true -> "dev"; false -> "stable"; null -> "any" }
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/$api/bundle" + when (api) {
            "v1" -> "/example/patches/latest" + if (default) "" else "?prerelease=$selected"
            "v2" -> "/example/patches/latest?channel=$channel"
            else -> "?source_url=$publisher&version=latest&channel=$channel"
        }
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = owner, repoName = repo, sourceUrl = publisher, description = "saved summary",
            isPrerelease = savedPre, pendingDiscoveryEndpoint = endpoint.takeIf { pending })
        ExternalBundleMetadataStore.write(directory, saved)
        fun open() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
        val old = "$endpoint|history|owner=example|repo=patches|prerelease=$selected"
        val rows = listOf(PatchBundleChangelogEntry("old", if (savedPre) "preview" else "stable"))
        BundleChangelogStore(directory).write(old, rows)
        val store = BundleChangelogStore(directory)
        assertEquals(rows, store.read(old))
        val source = open()
        val key = if (hydrateFirst) null else source.changelogHistoryIdentity()
        val expected = if (conflict || (id > 0 && selected != null && selected != savedPre)) emptyList() else rows
        if (key != null) assertEquals(expected, store.read(key), "Cold named history for $api $channel")

        val corrected = saved.copy(bundleId = 5122, version = "new", downloadUrl = "https://example.org/new.rvp",
            ownerName = "example", repoName = "patches", description = "corrected summary",
            isPrerelease = selected, pendingDiscoveryEndpoint = null, resolvedFromLookup = true)
        val target = DiscoveryRegistryMigration(endpoint, publisher, selected)
        assertTrue(source.hydrateDiscoveryMetadata(target, corrected, null, null))
        assertEquals(corrected, ExternalBundleMetadataStore.read(directory))
        val reopened = open().changelogHistoryIdentity()
        if (key != null) assertEquals(key, reopened)
        assertEquals(expected, BundleChangelogStore(directory).read(reopened), "Hydrated named history for $api $channel")
        store.write(reopened, entries)
        assertEquals(entries, BundleChangelogStore(directory).read(open().changelogHistoryIdentity()))
    }

    @Test fun registryNamedV1RejectsOppositePendingAsset() =
        checkPendingNamedAsset(910, "v1", "prerelease=false", reject = true)
    @Test fun registryNamedV2RejectsOppositePendingAsset() =
        checkPendingNamedAsset(911, "v2", "channel=stable", reject = true)
    @Test fun registryNamedV2AnyKeepsPendingAsset() = checkPendingNamedAsset(912, "v2", "channel=any")
    @Test fun registryNamedUnknownKeepsPendingAsset() = checkPendingNamedAsset(913, "v1", "prerelease=unknown")

    private fun checkPendingNamedAsset(
        id: Int, api: String, query: String, reject: Boolean = false, reopen: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/$api/bundle/example/patches/latest" +
            if (query.isEmpty()) "" else "?$query"
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
            isPrerelease = true, pendingDiscoveryEndpoint = endpoint)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(if (reopen) requireNotNull(ExternalBundleMetadataStore.read(directory)) else saved,
            directory, endpoint)
        var calls = 0
        withRegistry(reply = {
            calls++
            lookup(id, "example", "patches").replace("\"version\"", "\"is_prerelease\":true,\"version\"")
        }) {
            val result = runCatching { source.fetchLatestReleaseInfo() }
            if (reject) {
                assertTrue(result.isFailure, "Published ${result.getOrNull()?.version} from another channel")
                assertEquals(null, source.latestPublishedRelease())
            } else assertEquals("old", result.getOrThrow().version)
            // A moving v2 source must never fall back to an old numeric ID.
            assertEquals(if (reject && api == "v1") 1 else 0, calls)
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
        }
    }

    @Test fun namedV1RejectsForeignUnforcedSummary() = checkNamedSummary(931, "v1")
    @Test fun namedV2RejectsForeignUnforcedSummary() = checkNamedSummary(932, "v2")
    @Test fun namedV1RejectsForeignPendingSummary() = checkNamedSummary(933, "v1", pending = true)
    @Test fun namedV2RejectsForeignPendingSummary() = checkNamedSummary(934, "v2", pending = true)
    @Test fun namedV1ResumesMatchingSummaryOffline() = checkNamedSummary(935, "v1", matching = true)
    @Test fun namedV2ResumesMatchingPendingOffline() = checkNamedSummary(936, "v2", pending = true, matching = true)

    @Test fun namedV1RejectsConflictingSavedOwner() = checkNamedSummary(937, "v1", conflict = true)
    @Test fun namedV2RejectsConflictingPendingOwner() = checkNamedSummary(938, "v2", pending = true, conflict = true)

    private fun checkNamedSummary(
        id: Int, api: String, pending: Boolean = false, matching: Boolean = false, conflict: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/$api/bundle/example/patches/latest" +
            if (api == "v2") "?channel=stable" else "?prerelease=false"
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = if (conflict) "other" else "example", repoName = "patches", description = "saved summary",
            sourceUrl = if (matching || conflict) "https://github.com/Example/Patches.git" else "https://github.com/other/files",
            isPrerelease = false, pendingDiscoveryEndpoint = endpoint.takeIf { pending })
        ExternalBundleMetadataStore.write(directory, saved)
        var calls = 0
        withRegistry(reply = {
            calls++
            lookup(id, "example", "patches").replace("\"version\"", "\"is_prerelease\":false,\"version\"")
        }) {
            val source = numericBundle(saved, directory, endpoint)
            val result = runCatching { source.fetchLatestChangelog() }
            if (!matching && api == "v2") {
                assertTrue(result.isFailure, "Unexpected summary: ${result.getOrNull()?.asset?.description}")
                assertEquals(null, source.latestPublishedRelease())
                assertEquals(0, githubLookups.get())
            } else {
                assertEquals(if (matching) "saved summary" else "registry notes", result.getOrThrow().asset.description)
                assertEquals(1, githubLookups.get())
            }
            assertEquals(if (!matching && api == "v1") 1 else 0, calls)
        }
    }

    @Test fun registryNamedStableRejectsPrereleaseId() = checkNamedChannel(906, false, registry = true)
    @Test fun registryNamedPrereleaseRejectsStableId() = checkNamedChannel(907, true, registry = true)
    @Test fun registryV1DefaultRejectsPreviewPending() = checkPendingNamedAsset(908, "v1", "", reject = true)
    @Test fun registryV1DefaultRejectsPreviewLatest() = checkNamedChannel(1031, false, registry = true, default = true)
    @Test fun registryV1DefaultDropsContaminatedCache() = checkNamedHistoryChannel(1032, false, registry = true, default = true)
    @Test fun registryV1ExplicitPreviewKeepsPendingAsset() = checkPendingNamedAsset(1033, "v1", "prerelease=true")

    @Test fun unrelatedRegistryParametersKeepManifest() = checkDuplicateManifest(1048, "&x=a&x=b", valid = true)
    @Test fun duplicateRegistrySourceCannotPublishManifest() =
        checkDuplicateManifest(1045, "&source_url=https://github.com/mirror/files")
    @Test fun duplicateRegistryChannelCannotPublishManifest() = checkDuplicateManifest(1046, "&channel=dev")
    @Test fun duplicateRegistryVersionCannotPublishManifest() = checkDuplicateManifest(1047, "&version=other")

    private fun checkDuplicateManifest(id: Int, extra: String, valid: Boolean = false, path: String = legacyV3) = runBlocking {
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}$path&channel=stable$extra"
        val source = JsonPatchBundle("Test", 731000 + id, null, null, null, null, null, temporary.newFolder(),
            endpoint, false, true, null, true)
        var requests = 0
        withRegistry(reply = {
            requests++
            """{"download_url":"https://example.org/test.rvp","version":"v1","description":"notes","created_at":"2026-01-01T00:00:00Z"}"""
        }) {
            if (valid) {
                assertEquals("v1", source.fetchLatestReleaseInfo().version)
                assertEquals(1, requests)
                return@withRegistry
            }
            assertTrue(runCatching { source.fetchLatestReleaseInfo() }.isFailure, "Published $extra")
            assertEquals(null, source.latestPublishedRelease())
            assertTrue(source.fetchHistoricalChangelogEntries().isEmpty())
            assertEquals(0, githubLookups.get())
            assertEquals(0, requests)
        }
    }

    @Test fun registryDuplicateSourceDoesNotHydrate() = checkRegistryHydration("&source_url=https://github.com/mirror/files")
    @Test fun registryDuplicateChannelDoesNotHydrate() = checkRegistryHydration("&%63hannel=dev")
    @Test fun registryDuplicateVersionDoesNotHydrate() = checkRegistryHydration("&version=v1")
    @Test fun registryUniqueSelectionHydratesAndReopens() = checkRegistryHydration("")

    private fun checkRegistryHydration(extra: String, path: String = legacyV3) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}$path&channel=stable$extra"
        val json = JsonPatchBundle("Test", 732034, null, null, null, null, null, directory, endpoint, false, true, null, true)
        val duplicateSource = "&source_url=" in extra
        val owner = if (duplicateSource) "mirror" else "example"
        val repo = if (duplicateSource) "files" else "patches"
        var calls = 0
        withRegistry(reply = {
            calls++
            lookup(1034, owner, repo).replace("github.com/example/patches", "github.com/$owner/$repo")
                .replace("\"version\":", "\"icon_url\":\"https://example.org/icon.png\",\"is_prerelease\":${"dev" in extra},\"version\":")
                .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }) {
            registryBundleIconSource(endpoint)?.let { selected ->
                val api = org.koin.core.context.GlobalContext.get().get<ExternalBundlesApi>()
                val target = DiscoveryRegistryMigration(endpoint, selected.sourceUrl, selected.prerelease)
                val result = api.lookupDiscoveryHydration(target, "latest") ?: return@let
                json.hydrateDiscoveryMetadata(target, result.selected?.toExternalBundleMetadata(target.prerelease),
                    result.icons, migrationEndpoint = null)
            }
            val saved = ExternalBundleMetadataStore.read(directory)
            if (extra.isEmpty()) {
                assertEquals(1, calls)
                val reopened = numericBundle(requireNotNull(saved), directory, endpoint)
                assertEquals("https://github.com/example/patches", saved.sourceUrl)
                assertEquals(false, saved.isPrerelease)
                assertEquals("$endpoint|history|owner=example|repo=patches|prerelease=false", reopened.changelogHistoryIdentity())
            } else {
                assertEquals(null, saved, "Published a sidecar for $extra")
                assertEquals(0, calls)
            }
        }
    }

    @Test fun duplicateRegistryPublisherBlocksPendingAndTag() = checkAmbiguousRegistry(1035, "&source_url=https://github.com/mirror/files")
    @Test fun duplicateRegistryChannelBlocksPendingAndTag() = checkAmbiguousRegistry(1036, "&channel=dev")
    @Test fun duplicateRegistryPublisherBlocksHistory() = checkAmbiguousRegistry(1037, "&source_url=https://github.com/mirror/files", history = true)
    @Test fun duplicateRegistryChannelBlocksHistory() = checkAmbiguousRegistry(1038, "&channel=dev", history = true)
    @Test fun duplicateRegistryVersionBlocksPendingAndTag() = checkAmbiguousRegistry(1039, "&version=v1")

    private fun checkAmbiguousRegistry(id: Int, extra: String, history: Boolean = false, path: String = legacyV3) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}$path&channel=stable$extra"
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
            isPrerelease = false, pendingDiscoveryEndpoint = endpoint)
        ExternalBundleMetadataStore.write(directory, saved)
        val store = BundleChangelogStore(directory)
        store.write("$endpoint|history|owner=example|repo=patches|prerelease=false", entries)
        var attempts = 0
        withRegistry(reply = { attempts++; lookup(id, "example", "patches") }, beforeGitHub = { attempts++ }) {
            repeat(2) {
                val source = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
                if (history) {
                    assertEquals(null, source.fetchScopedHistory(10))
                    assertTrue(store.read(source.changelogHistoryIdentity()).isEmpty())
                } else {
                    assertTrue(runCatching { source.fetchLatestChangelog() }.isFailure, "Accepted $extra")
                    assertEquals(null, source.latestPublishedRelease())
                }
                assertEquals(0, attempts)
                assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            }
        }
    }

    private fun checkNamedChannel(
        id: Int, pre: Boolean, missing: Boolean = false, matching: Boolean = false,
        registry: Boolean = false, default: Boolean = false, path: String? = null
    ) = runBlocking {
        val directory = temporary.newFolder()
        val host = if (registry) ExternalBundlesEndpoints.REGISTRY_HOST else ExternalBundlesEndpoints.DEV_HOST
        val query = if (pre || registry && !default) "?prerelease=$pre" else ""
        val endpoint = "https://$host/" + (path ?: "api/v1/bundle/example/patches/latest$query")
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
            isPrerelease = if (matching) pre else !pre, apiHost = host, resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val empty = """{"data":{"catalog_generation":"g","bundle":[]}}"""
        var ids = 0
        var sources = 0
        withRegistry(reply = { request ->
            val query = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            if ("RegistrySourceBundles" in query) {
                sources++
                empty.replace("\"bundle\":[]", "\"source\":[{\"bundles\":[]}]")
            } else {
                ids++
                if (missing) empty else lookup(id, "example", "patches").replace(
                    "\"version\"", "\"is_prerelease\":${if (ids == 1) !pre else pre},\"version\""
                )
            }
        }) {
            val key = source.changelogHistoryIdentity()
            assertTrue("|prerelease=$pre" in key)
            val first = runCatching { source.fetchLatestChangelogAsset() }
            assertEquals(if (registry) 0 else 1, sources)
            assertEquals(1, ids)
            if (matching) {
                assertEquals("old", first.getOrThrow().asset.version)
                assertEquals(saved, ExternalBundleMetadataStore.read(directory))
                return@withRegistry
            }
            assertTrue(first.isFailure, "Opposite channel supplied ${first.getOrNull()?.asset?.version}")
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            assertEquals(null, source.latestPublishedRelease()?.asset)
            val cold = numericBundle(saved, directory, endpoint)
            assertEquals(key, cold.changelogHistoryIdentity())
            if (!missing) {
                assertEquals("v1", cold.fetchLatestReleaseInfo().version)
                assertEquals(2, ids)
                assertEquals(pre, ExternalBundleMetadataStore.read(directory)?.isPrerelease)
                assertEquals("v1", source.fetchLatestChangelogAsset().asset.version)
                assertEquals(2, ids)
            }
        }
    }

    @Test fun namedStableDoesNotReopenContaminatedHistory() = checkNamedHistoryChannel(661, false)
    @Test fun namedPrereleaseDoesNotReopenContaminatedHistory() = checkNamedHistoryChannel(662, true)

    @Test fun registryNamedStableRejectsContaminatedHistory() = checkNamedHistoryChannel(909, false, registry = true)

    private fun checkNamedHistoryChannel(id: Int, pre: Boolean, registry: Boolean = false, default: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val host = if (registry) ExternalBundlesEndpoints.REGISTRY_HOST else ExternalBundlesEndpoints.DEV_HOST
        val endpoint = "https://$host/api/v1/bundle/example/patches/latest" + if (pre || registry && !default) "?prerelease=$pre" else ""
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
            isPrerelease = !pre, apiHost = host, resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, saved)
        val store = BundleChangelogStore(directory)
        // Older ID fallbacks labeled the other channel's notes with the requested channel.
        val previous = "$endpoint|history|owner=example|repo=patches|prerelease=$pre"
        store.write(previous, entries)
        val source = numericBundle(saved, directory, endpoint)
        assertTrue(store.read(source.changelogHistoryIdentity()).isEmpty())
        withRegistry(reply = {
            val reply = lookup(id, "example", "patches").replace("\"version\"", "\"is_prerelease\":$pre,\"version\"")
            if (registry) reply else reply.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }) {
            assertEquals("v1", source.fetchLatestReleaseInfo().version)
            val cold = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
            assertTrue(store.read(cold.changelogHistoryIdentity()).isEmpty())
            store.write(cold.changelogHistoryIdentity(), entries)
            assertEquals(entries, store.read(source.changelogHistoryIdentity()))
        }
    }

    @Test fun stableNamedLatestIgnoresMirror() = checkLegacyPublisher(591, ExternalBundlesEndpoints.STABLE_HOST)
    @Test fun devNamedLatestIgnoresMirror() = checkLegacyPublisher(592, ExternalBundlesEndpoints.DEV_HOST)
    @Test fun legacyNamedRejectsForeignId() = checkLegacyPublisher(593, ExternalBundlesEndpoints.DEV_HOST, true)

    private fun checkLegacyPublisher(id: Int, host: String, fallback: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://$host/api/v1/bundle/example/patches/latest"
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "mirror", repoName = "files", sourceUrl = "https://github.com/mirror/files",
            apiHost = host, resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val requests = mutableListOf<String>()
        val foreign = lookup(id, "mirror", "files").replace("example/patches", "mirror/files")
            .replace("registry notes", "mirror notes").replace("$id.rvp", "foreign.rvp")
        val good = lookup(id, "EXAMPLE", "patches.git")
        var ids = 0
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            if ("RegistrySourceBundles" in body) {
                requests += body
                val reply = when {
                    fallback -> """{"data":{"catalog_generation":"g","bundle":[]}}"""
                    "mirror/files" in body -> foreign
                    else -> good
                }
                reply.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
            } else if (++ids == 1) foreign else good
        }) {
            if (fallback) {
                val first = runCatching { source.fetchLatestChangelogAsset() }
                assertTrue(first.isFailure, "Foreign fallback: $first")
                assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            }
            val result = source.fetchLatestChangelogAsset().asset
            assertEquals("registry notes", result.description)
            assertEquals("https://example.org/$id.rvp", result.downloadUrl)
            assertEquals(if (fallback) 2 else 0, ids)
            assertTrue(requests.isNotEmpty() && requests.all { "example/patches" in it && "mirror/files" !in it })
            assertEquals("https://github.com/example/patches", ExternalBundleMetadataStore.read(directory)?.sourceUrl)
        }
    }

    @Test fun historyRejectsContradictoryIndex() = checkHistoryPublisher(594, false)
    @Test fun historyRejectsContradictoryDetails() = checkHistoryPublisher(595, true)

    private fun checkHistoryPublisher(id: Int, details: Boolean) = runBlocking {
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches")
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory)
        val key = source.changelogHistoryIdentity()
        BundleChangelogStore(directory).write(key, entries)
        var calls = 0
        val bad = if (details) 2 else 1
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val where = Json.parseToJsonElement(body).jsonObject.getValue("variables").jsonObject["where"]?.jsonObject
            if (where?.get("id")?.jsonObject?.containsKey("_eq") == true) lookup(id, "example", "patches")
            else if (++calls == bad) lookup(id, "mirror", "files").replace("registry notes", "wrong notes")
            else lookup(id, "Example", "patches.git")
        }) {
            val rejected = runCatching { source.fetchHistoricalChangelogEntries() }
            assertTrue(rejected.isFailure, "Contradictory publisher: $rejected")
            assertEquals(bad, calls)
            assertEquals(entries, BundleChangelogStore(directory).read(key))
            val retry = source.fetchHistoricalChangelogEntries().single()
            assertEquals("registry notes", retry.description)
            assertEquals("https://github.com/example/patches/releases/tag/v1", retry.pageUrl?.lowercase())
            assertEquals(bad + 2, calls)
            assertEquals(retry, numericBundle(saved, directory).fetchHistoricalChangelogEntries().single())
        }
    }

    @Test fun registryJsonHydrationRecoversLegacyRecord() = checkJsonHandoff(false, legacy = true)
    @Test fun registryJsonHydrationRetriesFirstDiscoveryWrite() = checkJsonHandoff(false, failWrite = true)
    @Test fun registryJsonHydrationBlocksLateRestore() = checkJsonHandoff(false, late = true)
    @Test fun registryJsonHydrationIgnoresWrongChannel() = checkJsonHandoff(false, suffix = "PRERELEASE")
    @Test fun registryJsonHydrationIgnoresAccountHistory() = checkJsonHandoff(false, suffix = "RELEASE|credential=old")
    @Test fun registryJsonHydrationIgnoresForeignForge() = checkJsonHandoff(false, forge = "gitlab.com")

    private fun checkJsonHandoff(
        prerelease: Boolean?, fail: Boolean = false, late: Boolean = false,
        suffix: String? = null, forge: String = "github.com", legacy: Boolean = false, failWrite: Boolean = false,
        mixedCase: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val publisher = "https://$forge/example/patches"
        val host = ExternalBundlesEndpoints.REGISTRY_HOST
        val canonical = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(host, publisher, prerelease))
        val endpoint = if (mixedCase) canonical.replace("/api/v3/bundle", "/API/V3/BUNDLE") else canonical
        val target = DiscoveryRegistryMigration(endpoint, publisher, prerelease)
        fun json() = JsonPatchBundle("Test", 731451, null, null, null, null, null, directory,
            endpoint, false, true, null, true)
        val identity = json().changelogHistoryIdentity()
        val key = suffix?.let { "$endpoint|history|channel=$it" } ?: identity
        val skipped = PatchBundleChangelogEntry("v2", "skipped", 20,
            "https://github.com/Example/Patches/releases/tag/v2", true)
        val rows = listOf(skipped, skipped.copy(pageUrl = null), skipped.copy(gitLabNotesPublic = false),
            skipped.copy(pageUrl = "https://github.com/mirror/files/releases/tag/v2"),
            skipped.copy(pageUrl = "https://github.com/example/patches/releases/tag/v1"),
            skipped.copy(pageUrl = "https://example.org/releases/tag/v2"), skipped.copy(pageUrl = publisher))
        val store = BundleChangelogStore(directory)
        if (legacy) {
            directory.resolve("changelog_history_identity.txt").writeText(key)
            directory.resolve("changelog_history.json").writeText(Json.encodeToString(rows))
        } else store.write(key, rows)
        val saved = store.read(key)
        val metadata = ExternalBundleMetadata(451, "https://example.org/test.rvp", version = "v3",
            ownerName = "example", repoName = "patches", sourceUrl = publisher, apiHost = host,
            isPrerelease = prerelease, resolvedFromLookup = true)
        suspend fun hydrate() = json().hydrateDiscoveryMetadata(target, metadata, null, null)
        if (fail) {
            val blocked = directory.resolve("external_bundle.json")
            assertTrue(blocked.mkdir())
            assertFailsWith<IOException> { hydrate() }
            assertEquals(null, ExternalBundleMetadataStore.read(directory))
            assertEquals(saved, BundleChangelogStore(directory).read(key))
            assertTrue(blocked.delete())
            assertTrue(BundleChangelogStore(directory).restore(key, listOf(skipped.copy(description = "retry")), 10))
        }
        assertTrue(hydrate())
        suspend fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)),
            directory, endpoint).changelogHistoryIdentity()
        val discovered = reopen()
        if (late) {
            assertTrue(!BundleChangelogStore(directory).restore(key, entries, 10), "Late JSON restore")
        }
        val expected = when {
            suffix != null || forge != "github.com" -> emptyList()
            fail -> listOf(skipped.copy(description = "retry"))
            else -> listOf(skipped)
        }
        if (failWrite) {
            val file = directory.resolve("changelog_history.json")
            val original = file.readBytes()
            var attempts = 0
            BundleChangelogStore(directory) { _, _, _ -> attempts++; throw IOException("blocked") }
                .write(discovered, entries + expected)
            assertEquals(1, attempts)
            assertTrue(original.contentEquals(file.readBytes()))
        }
        assertEquals(expected, BundleChangelogStore(directory).read(discovered), "Cold Discovery history")
        val current = listOf(PatchBundleChangelogEntry("v3", "latest", 30)) + expected
        store.write(discovered, current)
        if (late) BundleChangelogStore(directory).write(identity, entries)
        assertEquals(current, BundleChangelogStore(directory).read(reopen()))
    }


    @Test fun encodedHistoryReplacesVerifiedBodyAcrossOfflineMigration() =
        checkHistoryOverwrite("dev/a+b%#", "dev%2Fa%2Bb%25%23")

    @Test fun ordinaryHistoryReplacesVerifiedBodyAcrossOfflineMigration() = checkHistoryOverwrite("v1", "v1")

    private fun checkHistoryOverwrite(tag: String, encoded: String) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v2/bundle/example/patches/latest?channel=stable"
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint))))
        fun open(url: String) = JsonPatchBundle("Test", 731978, null, null, null, null, null, directory,
            url, false, true, null, true)
        val key = open(endpoint).changelogHistoryIdentity()
        val publisher = "https://github.com/example/patches"
        val verified = PatchBundleChangelogEntry(tag, "by tag", 10, "$publisher/releases/tag/$encoded", true)
        val store = BundleChangelogStore(directory)
        store.write(key, listOf(verified))
        assertEquals(listOf(verified), store.read(key))
        val release = GitHubRelease(tag, body = "history")
        val history = release.toChangelogEntry("$publisher/")
        store.write(key, mergePatchBundleChangelogs(store.read(key), listOf(history), 10))
        val saved = BundleChangelogStore(directory).read(key).single()
        assertEquals("history", saved.description)
        assertTrue(open(endpoint).hydrateDiscoveryMetadata(target, null, null, target.endpoint))
        val reopened = open(target.endpoint).withRepositorySettings(RepositoryBundleSettingsStore.read(directory))
        assertEquals(listOf(verified.copy(description = "history")),
            BundleChangelogStore(directory).read(reopened.changelogHistoryIdentity()), saved.pageUrl)
        assertEquals(verified.pageUrl, saved.pageUrl)
    }

    @Test fun encodedTagDoesNotVerifyForeignOrMalformedHistory() {
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v2/bundle/example/patches/latest?channel=stable"
        val key = "$endpoint|history|channel=RELEASE"
        val publisher = "https://github.com/example/patches"
        val tag = "dev/a+b%#"
        val foreign = GitHubRelease(tag, body = "mirror").toChangelogEntry("https://github.com/mirror/files")
        for (page in listOf(foreign.pageUrl, publisher, "$publisher/releases/tag/$tag", null)) {
            assertEquals(emptyList(), requireNotNull(migratedJsonHistory(key, listOf(foreign.copy(pageUrl = page)))).second)
        }
    }

    @Test fun catalogHistoryEncodesGitHubReleaseTag() = runBlocking {
        val publisher = "https://github.com/example/patches"
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, publisher, false))
        val saved = ExternalBundleMetadata(979, "https://example.org/old.rvp", version = "v0",
            ownerName = "example", repoName = "patches", sourceUrl = publisher, isPrerelease = false)
        val source = numericBundle(saved, endpoint = endpoint)
        withRegistry(reply = { lookup(979, "example", "patches").replace("v1", "dev/a+b%#") }) {
            val row = source.fetchHistoricalChangelogEntries().single()
            assertEquals("dev/a+b%#", row.version)
            assertEquals("$publisher/releases/tag/dev%2Fa%2Bb%25%23", row.pageUrl)
        }
    }

    @Test fun summaryRefreshKeepsVerifiedPageAcrossOfflineMigration() = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v2/bundle/example/patches/latest?channel=stable"
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint))))
        fun open(url: String) = JsonPatchBundle("Test", 731955, null, null, null, null, null, directory,
            url, false, true, null, true)
        val source = open(endpoint)
        val key = source.changelogHistoryIdentity()
        val publisher = "https://github.com/example/patches"
        val body = PatchBundleChangelogEntry("v1", "publisher notes", 10, "$publisher/releases/tag/v1", true)
        val store = BundleChangelogStore(directory)
        store.write(key, listOf(body))
        val summary = PatchBundleChangelogEntry("1", "manifest", 20, publisher)
        store.write(key, mergePatchBundleChangelogs(store.read(key), listOf(summary), 10))
        assertTrue(source.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
        val reopened = open(target.endpoint).withRepositorySettings(RepositoryBundleSettingsStore.read(directory))
        assertEquals(listOf(body.copy(publishedAtMillis = 20)),
            BundleChangelogStore(directory).read(reopened.changelogHistoryIdentity()))
    }

    @Test fun summaryCannotVerifyLegacyOrForeignBodies() {
        val publisher = "https://github.com/example/patches"
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v2/bundle/example/patches/latest?channel=stable"
        val key = "$endpoint|history|channel=RELEASE"
        val summary = PatchBundleChangelogEntry("v1", "manifest", 20, "$publisher/releases/tag/v1")
        for (page in listOf(publisher, "https://github.com/mirror/files/releases/tag/v1", null)) {
            val legacy = PatchBundleChangelogEntry("v1", "unverified", 10, page, true)
            val merged = mergePatchBundleChangelogs(listOf(legacy), listOf(summary), 10)
            assertEquals(emptyList(), requireNotNull(migratedJsonHistory(key, merged)).second, page)
            assertEquals(listOf(legacy.copy(publishedAtMillis = 20)), merged)
        }
    }

    @Test fun missingPageCannotBorrowVerificationFromAnotherRow() {
        val prior = PatchBundleChangelogEntry("v1", "original", 10, "https://github.com/example/patches/releases/tag/v1", true)
        val incoming = PatchBundleChangelogEntry("v1", "different body", 20, null, true)
        assertEquals(listOf(incoming), mergePatchBundleChangelogs(listOf(prior), listOf(incoming), 10))
    }

    @Test fun ordinarySummaryRefreshUpdatesPageAndVersion() {
        val prior = PatchBundleChangelogEntry("v1", "old summary", 10, "https://example.org/old")
        val fresh = PatchBundleChangelogEntry("1", "corrected", 20, "https://example.org/new")
        assertEquals(listOf(fresh), mergePatchBundleChangelogs(listOf(prior), listOf(fresh), 10))
    }

    @Test fun migratedJsonStableHistoryKey() = checkJsonHistoryKey("stable", RepositoryBundleReleaseChannel.RELEASE)
    @Test fun migratedJsonPrereleaseHistoryKey() = checkJsonHistoryKey("prerelease", RepositoryBundleReleaseChannel.PRERELEASE)
    @Test fun migratedJsonAnyHistoryKey() = checkJsonHistoryKey("any", RepositoryBundleReleaseChannel.LATEST)

    private fun checkJsonHistoryKey(channel: String, expected: RepositoryBundleReleaseChannel) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v2/bundle/example/patches/latest?channel=$channel"
        val legacy = requireNotNull(legacyDiscoveryEndpoint(endpoint))
        val target = requireNotNull(discoveryRegistryMigration(legacy))
        val source = JsonPatchBundle("Test", 731351, null, null, null, null, null, directory, endpoint,
            false, true, null, true)
        assertTrue(source.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
        assertEquals(null, ExternalBundleMetadataStore.read(directory))
        val saved = RepositoryBundleSettingsStore.read(directory)
        assertEquals(RepositoryBundleSettings(), saved)
        val reopened = JsonPatchBundle("Test", source.uid, null, null, null, null, null, directory,
            target.endpoint, false, true, null, true).withRepositorySettings(saved)
        val prefix = "${target.endpoint}|history|channel="
        val history = BundleChangelogStore(directory)
        history.write(prefix + "RELEASE", entries)
        val key = reopened.changelogHistoryIdentity()
        assertEquals(prefix + expected.name, key)
        assertEquals(if (expected == RepositoryBundleReleaseChannel.RELEASE) entries else emptyList(), history.read(key))
    }

    @Test fun jsonHistoryFallsBackToRepositorySelection() = runBlocking {
        val base = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v3/bundle" +
            "?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=latest"
        for (url in listOf(base, "$base&channel=unknown", "$base&channel=any&channel=stable",
            base.replace(ExternalBundlesEndpoints.REGISTRY_HOST, "mirror.example") + "&channel=any",
            "https://github.com/example/patches")) {
            val source = JsonPatchBundle("Test", 731352, null, null, null, null, null, temporary.newFolder(),
                url, false, true, null, true)
            for (channel in RepositoryBundleReleaseChannel.entries) {
                val selected = source.withReleaseChannel(channel)
                val pinned = selected.withRepositorySettings(selected.repositorySettings.withVersionSelection(true))
                assertEquals("$url|history|channel=${channel.name}", selected.changelogHistoryIdentity())
                assertEquals(selected.changelogHistoryIdentity(), pinned.changelogHistoryIdentity())
            }
        }
    }

    @Test fun registryHistoryDropsForeignRoot() = checkLegacyPages("https://github.com/mirror/files")
    @Test fun registryHistoryDropsForeignRaw() = checkLegacyPages("https://raw.githubusercontent.com/mirror/files/main/info.json")
    @Test fun registryHistoryDropsForeignApi() = checkLegacyPages("https://api.github.com/v3/repos/mirror/files/releases/latest")
    @Test fun registryRestoreDropsForeignPages() = checkLegacyPages("https://github.com/mirror/files.git/", restore = true)
    @Test fun registryRestoreDropsRawPages() = checkLegacyPages("https://raw.githubusercontent.com/mirror/files/main/info.json", restore = true)
    @Test fun registryRestoreDropsApiPages() = checkLegacyPages("https://api.github.com/repos/mirror/files", restore = true)

    private fun checkLegacyPages(page: String, restore: Boolean = false) {
        val directory = temporary.newFolder()
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
            ExternalBundlesEndpoints.REGISTRY_HOST, "https://github.com/Example/Patches", false))
        val identity = "$endpoint|history|channel=RELEASE"
        val mirror = PatchBundleChangelogEntry("v1", "mirror", 40, page, true)
        val genuine = listOf(
            PatchBundleChangelogEntry("v2", "publisher", 30, "https://github.com/example/patches.git/", true),
            PatchBundleChangelogEntry("v0", "raw", 20, "https://raw.githubusercontent.com/example/patches/main/info.json", true),
            PatchBundleChangelogEntry("old", "api", 10, "https://api.github.com/repos/Example/Patches", true),
            PatchBundleChangelogEntry("older", "manifest", 5, "https://example.org/notes")
        )
        val store = BundleChangelogStore(directory)
        if (restore) {
            store.write(identity, genuine)
            assertTrue(!store.restore(identity, listOf(mirror), 10), "restored $page")
        } else {
            directory.resolve("changelog_history.json").writeText(
                """{"identity":"$identity","entries":${Json.encodeToString(genuine + mirror)}}"""
            )
        }
        assertEquals(genuine, BundleChangelogStore(directory).read(identity))
    }

    @Test fun discoveryRecordRejectsMirrorOffline() = checkDiscoveryBody("record")
    @Test fun discoveryUpgradeRejectsMirrorBodyOffline() = checkDiscoveryBody("read")
    @Test fun discoveryRestoreRejectsMirrorBody() = checkDiscoveryBody("restore")
    @Test fun discoveryManifestReplacesSameTagMirrorBody() = checkDiscoveryBody("refresh")
    @Test fun discoveryIncomingRejectsMirrorBody() = checkDiscoveryBody("incoming")
    @Test fun discoveryMigrationLeavesMirrorBodyBehind() = checkDiscoveryBody("migration")
    @Test fun discoveryKeepsPublisherAndUnattributedBodies() = checkDiscoveryBody("keep")

    private fun checkDiscoveryBody(operation: String) = runBlocking {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        for (path in listOf("example/patches/latest?channel=stable", "661")) {
            val endpoint = "https://$host/api/v1/bundle/$path"
            val directory = temporary.newFolder()
            val publisher = "https://github.com/example/patches"
            val saved = ExternalBundleMetadata(661, "https://github.com/mirror/files/releases/download/v1/test.rvp",
                version = "v1", description = "manifest", ownerName = "example", repoName = "patches",
                isPrerelease = false, sourceUrl = publisher, apiHost = host, resolvedFromLookup = true)
            ExternalBundleMetadataStore.write(directory, saved)
            fun open() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
            val source = open()
            val key = source.changelogHistoryIdentity()
            assertEquals("$endpoint|history|owner=example|repo=patches|prerelease=false", key)
            val mirror = PatchBundleChangelogEntry("v1", "mirror", 40, "https://github.com/mirror/files/releases/tag/v1", true)
            val local = PatchBundleChangelogEntry("v0", "local", 10, "https://github.com/Example/Patches/releases/tag/v0", true)
            val store = BundleChangelogStore(directory)
            val history = directory.resolve("changelog_history.json")
            directory.resolve("changelog_history_identity.txt").writeText(key)
            history.writeText(Json.encodeToString(listOf(mirror, local)))
            when (operation) {
                "record" -> {
                    store.write(key, listOf(mirror, local))
                    assertEquals(listOf(local), BundleChangelogStore(directory).read(open().changelogHistoryIdentity()))
                }
                "read" -> {
                    val before = history.readText()
                    assertEquals(listOf(local), store.read(key))
                    assertEquals(before, history.readText())
                }
                "restore" -> {
                    store.write(key, listOf(local))
                    assertTrue(!store.restore(key, listOf(mirror), 10))
                    val older = local.copy(version = "v2", publishedAtMillis = 5)
                    assertTrue(store.restore(key, listOf(mirror, older), 10))
                    assertEquals(listOf(local, older), BundleChangelogStore(directory).read(key))
                    continue
                }
                "refresh" -> {
                    val manifest = PatchBundleChangelogEntry("v1", "manifest", 50, publisher)
                    val merged = mergePatchBundleChangelogs(store.read(key), listOf(manifest), 10)
                    store.write(key, merged)
                    assertEquals(listOf(manifest, local), BundleChangelogStore(directory).read(open().changelogHistoryIdentity()))
                    continue
                }
                "incoming" -> assertEquals(listOf(local), BundleChangelogStore.publisherEntries(key, listOf(mirror, local)))
                "migration" -> {
                    val target = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
                        ExternalBundlesEndpoints.REGISTRY_HOST, publisher, false))
                    store.prepareDiscoveryMigration(source, target, saved)
                    val migrated = numericBundle(saved, directory, target).changelogHistoryIdentity()
                    assertEquals(listOf(local), BundleChangelogStore(directory).read(migrated))
                }
                "keep" -> {
                    val valid = listOf(local, mirror.copy(pageUrl = null),
                        mirror.copy(version = "v2", pageUrl = "https://example.org/notes"))
                    store.write(key, valid)
                    assertEquals(valid, BundleChangelogStore(directory).read(open().changelogHistoryIdentity()))
                    continue
                }
                else -> error(operation)
            }
            assertEquals(listOf(local), BundleChangelogStore(directory).read(open().changelogHistoryIdentity()))
        }
    }

    @Test fun gitLabDiscoveryRejectsGitHubBodyWithSamePath() {
        val key = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/662" +
            "|history|owner=example|repo=patches|prerelease=false|forge=gitlab.com"
        val github = PatchBundleChangelogEntry("v1", "wrong forge", 10, "https://github.com/example/patches/releases/tag/v1", true)
        val gitlab = github.copy(description = "publisher", pageUrl = "https://gitlab.com/example/patches/-/releases/v1")
        assertEquals(listOf(gitlab), BundleChangelogStore.publisherEntries(key, listOf(github, gitlab)))
    }

    @Test fun discoveryUsesVerifiedSourceForRegistryOnlyNames() = runBlocking {
        val key = numericBundle(nestedMetadata(663)).changelogHistoryIdentity()
        assertTrue(key.endsWith("|verifiedPath|source=https://github.com/example/patches"))
        val mirror = PatchBundleChangelogEntry("v1", "mirror", 10, "https://github.com/mirror/files/releases/tag/v1", true)
        val publisher = mirror.copy(description = "publisher", pageUrl = "https://github.com/example/patches/releases/tag/v1")
        assertEquals(listOf(publisher), BundleChangelogStore.publisherEntries(key, listOf(mirror, publisher)))
    }

    @Test fun discoveryPreservesUnknownAndPartialProvenance() {
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/664"
        val body = PatchBundleChangelogEntry("v1", "body", 10, "https://github.com/example/patches/releases/tag/v1", true)
        for (scope in listOf("owner=other|repo=patches|prerelease=false|forge=unknown",
            "owner=other|repo=|prerelease=null", "owner=other/team|repo=patches|prerelease=false")) {
            assertEquals(listOf(body), BundleChangelogStore.publisherEntries("$endpoint|history|$scope", listOf(body)))
        }
    }

    @Test fun numericJsonUpgradeDropsUnverifiedBodies() = checkNumericBodies("upgrade")
    @Test fun numericJsonRestoreDropsUnverifiedBodies() = checkNumericBodies("restore")
    @Test fun numericJsonRefreshReplacesUnverifiedBodies() = checkNumericBodies("refresh")
    @Test fun numericJsonIncomingDropsUnverifiedBodies() = checkNumericBodies("incoming")

    private fun checkNumericBodies(operation: String) = runBlocking {
        val hosts = listOf(ExternalBundlesEndpoints.DEV_HOST, ExternalBundlesEndpoints.STABLE_HOST,
            ExternalBundlesEndpoints.REGISTRY_HOST)
        for (host in hosts) {
            for (path in listOf("/api/v1/bundle/42", "/bundles/id?id=42")) {
                val directory = temporary.newFolder()
                val endpoint = "https://$host$path"
                val source = JsonPatchBundle("Test", 731412, null, null, null, null, null, directory,
                    endpoint, false, true, null, true)
                val identity = source.changelogHistoryIdentity()
                val store = BundleChangelogStore(directory)
                val bodies = listOf(PatchBundleChangelogEntry("v1", "mirror", 40, null, true),
                    PatchBundleChangelogEntry("v2", "other mirror", 30, "https://example.org/notes", true))
                val summaries = bodies.map { it.copy(description = "manifest", hasReleaseBody = false) }
                val local = PatchBundleChangelogEntry("v0", "older", 10)
                when (operation) {
                    "upgrade" -> {
                        directory.resolve("changelog_history_identity.txt").writeText(identity)
                        directory.resolve("changelog_history.json").writeText(Json.encodeToString(bodies + local))
                        assertEquals(listOf(local), store.read(identity), endpoint)
                    }
                    "restore" -> {
                        store.write(identity, listOf(local))
                        assertTrue(!store.restore(identity, bodies, 10), endpoint)
                        assertTrue(store.restore(identity, bodies + summaries, 10), endpoint)
                        assertEquals(summaries + local, BundleChangelogStore(directory).read(identity), endpoint)
                    }
                    "refresh" -> {
                        store.write(identity, bodies + local)
                        val updated = mergePatchBundleChangelogs(store.read(identity), summaries, 10)
                        assertEquals(summaries + local, updated, endpoint)
                        store.write(identity, updated)
                        assertEquals(updated, BundleChangelogStore(directory).read(identity), endpoint)
                    }
                    "incoming" -> assertEquals(summaries,
                        BundleChangelogStore.publisherEntries(identity, bodies + summaries), endpoint)
                    else -> error(operation)
                }
            }
        }
    }

    @Test fun nonNumericJsonAndVerifiedDiscoveryKeepReleaseBodies() {
        val host = ExternalBundlesEndpoints.REGISTRY_HOST
        val entries = listOf(PatchBundleChangelogEntry("v1", "body", 40, null, true),
            PatchBundleChangelogEntry("v2", "notes", 30, "https://example.org/notes", true))
        for (identity in listOf(
            "https://$host/api/v1/bundle/42.json|history|channel=RELEASE",
            "https://$host/api/v1/bundle/42|history|owner=example|repo=patches|prerelease=false|verifiedPath",
            "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/example/patches/latest|history|channel=RELEASE"
        )) {
            val directory = temporary.newFolder()
            assertTrue(BundleChangelogStore(directory).restore(identity, entries, 10), identity)
            assertEquals(entries, BundleChangelogStore(directory).read(identity), identity)
        }
    }

    @Test fun registryRefreshReplacesSameTagMirrorBody() = runBlocking {
        val publisher = "https://gitlab.com/example/patches"
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, publisher, false))
        val directory = temporary.newFolder()
        val source = JsonPatchBundle("Test", 731411, null, null, null, null, null, directory,
            endpoint, false, true, null, true)
        val identity = source.changelogHistoryIdentity()
        val mirror = PatchBundleChangelogEntry("v1", "mirror", 40, "https://github.com/example/patches", true)
        val store = BundleChangelogStore(directory)
        store.write(identity, listOf(mirror))
        withRegistry(reply = {
            """{"download_url":"https://github.com/mirror/files/test.rvp","page_url":"https://api.github.com/repos/mirror/files",
                "version":"v1","description":"publisher","created_at":"2026-01-01T00:00:00Z"}"""
        }) {
            val latest = source.fetchLatestChangelog()
            assertEquals(publisher, latest.asset.pageUrl)
            val entry = PatchBundleChangelogEntry.fromAsset(latest.asset, latest.hasReleaseBody)
            assertEquals("publisher", entry.description)
            assertTrue(!entry.hasReleaseBody)
            store.write(identity, mergePatchBundleChangelogs(store.read(identity), listOf(entry), 10))
            assertEquals(listOf(entry), BundleChangelogStore(directory).read(identity))
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun gitLabHistoryRejectsLowercaseAndRetries() = checkHistoryCase(412)
    @Test fun gitLabHistoryRejectsLowercaseAfterReopen() = checkHistoryCase(413, restart = true)
    @Test fun gitHubHistoryAcceptsLowercaseAlias() = checkHistoryCase(414, github = true)

    private fun checkHistoryCase(id: Int, restart: Boolean = false, github: Boolean = false) = runBlocking {
        val host = if (github) "github.com" else "gitlab.com"
        val url = "https://$host/Example/Patches"
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, url, false))
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "v0",
            ownerName = "Example", repoName = "Patches", sourceUrl = url, isPrerelease = false)
        ExternalBundleMetadataStore.write(directory, saved)
        fun open() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
        val source = open()
        val indexes = mutableListOf<String>()
        var details = 0
        val response: (Request) -> String = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val where = Json.parseToJsonElement(body).jsonObject.getValue("variables").jsonObject.getValue("where").jsonObject
            val byId = where["id"]?.jsonObject
            when {
                byId == null -> indexes += where.toString()
                "_in" in byId -> details++
                else -> assertEquals(id.toString(), byId.getValue("_eq").toString())
            }
            val lower = indexes.size == 1
            lookup(id, if (lower) "example" else "Example", if (lower) "patches" else "Patches")
                .replace("https://github.com/example/patches", if (lower) url.lowercase() else url)
                .replace("registry notes", if (lower) "lowercase" else "matching")
        }
        suspend fun reject() {
            assertFailsWith<APIFailure> { source.fetchHistoricalChangelogEntries() }
            assertEquals(0, details)
            assertTrue(url in indexes.single() && url.lowercase() !in indexes.single())
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
        }
        if (restart) withRegistry(response) { reject() }
        withRegistry(response) {
            if (!restart && !github) reject()
            val reader = if (restart) open() else source
            val row = reader.fetchHistoricalChangelogEntries().single()
            assertEquals(if (github) "lowercase" else "matching", row.description)
            if (!github) assertEquals(url, row.pageUrl)
            assertEquals(row, reader.fetchHistoricalChangelogEntries().single())
            assertEquals(if (github) 1 else 2, indexes.size)
            assertEquals(github, url.lowercase() in indexes.last())
            assertEquals(1, details)
            assertEquals(if (github) 1 else 0, githubLookups.get())
        }
    }

    @Test fun jsonGitHubRejectsLegacyMirrorOnReopen() = checkJsonMirror(false)
    @Test fun jsonGitLabRejectsLegacyMirrorOnReopen() = checkJsonMirror(true)
    @Test fun jsonRestoreRetainsLocalNotesInsteadOfMirror() = checkJsonMirror(false, restore = true)
    @Test fun jsonGitLabRestoreRejectsMirror() = checkJsonMirror(true, restore = true)

    private fun checkJsonMirror(gitLab: Boolean, restore: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val publisher = if (gitLab) "https://gitlab.com/example/patches" else "https://github.com/example/patches"
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
            ExternalBundlesEndpoints.REGISTRY_HOST, publisher, false))
        suspend fun key() = JsonPatchBundle("Test", 731401, null, null, null, null, null, directory,
            endpoint, false, true, null, true).changelogHistoryIdentity()
        val identity = "$endpoint|history|channel=RELEASE"
        assertEquals(identity, key())
        val good = PatchBundleChangelogEntry("v1", "publisher", 20,
            if (gitLab) "$publisher/-/releases/v1" else "https://github.com/Example/Patches/releases/tag/v1", true)
        val mirror = good.copy(description = "mirror", pageUrl = "https://github.com/mirror/files/releases/tag/v1")
        val other = if (gitLab) good.copy(pageUrl = "https://github.com/example/patches/releases/tag/v1") else mirror
        val older = PatchBundleChangelogEntry("v0", "older", 10)
        val store = BundleChangelogStore(directory)
        if (restore) {
            store.write(identity, listOf(good))
            assertTrue(!store.restore(identity, listOf(other), 10), "restored foreign body")
            assertTrue(store.restore(identity, listOf(mirror, older), 10))
        } else {
            // Seed the old record directly, without invoking the current writer.
            val rows = listOf(mirror.copy(version = "v3", pageUrl = mirror.pageUrl?.replace("v1", "v3")),
                good, other.copy(description = "wrong forge"), older)
            directory.resolve("changelog_history.json").writeText(
                """{"identity":"$identity","entries":${Json.encodeToString(rows)}}"""
            )
        }
        assertEquals(listOf(good, older), BundleChangelogStore(directory).read(key()))
        assertEquals(null, ExternalBundleMetadataStore.read(directory))
    }

    @Test fun hydrationRejectsConflictingOwnerAndRetries() = checkHydrationRetry(false, false)
    @Test fun hydrationRejectsConflictingRepoAfterRestart() = checkHydrationRetry(false, true)
    @Test fun iconFallbackRejectsConflictingOwnerAndRetries() = checkHydrationRetry(true, false)
    @Test fun iconFallbackRejectsConflictingRepoAfterRestart() = checkHydrationRetry(true, true)

    private fun checkHydrationRetry(fallback: Boolean, restart: Boolean) = runBlocking {
        val directory = temporary.newFolder()
        val url = "https://github.com/example/patches"
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, url, false))
        val resolved = DiscoveryRegistryMigration(endpoint, url, false)
        val saved = ExternalBundleMetadata(403, "https://example.org/old.rvp", version = "v0",
            ownerName = "example", repoName = "patches", sourceUrl = url, resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, saved)
        var replies = 0
        val response: (Request) -> String = { request ->
            val query = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val selected = "is_prerelease" in query.substringAfter("\"variables\"")
            val body = if (fallback && selected) """{"data":{"catalog_generation":"g","bundle":[]}}""" else {
                val bad = ++replies == 1
                lookup(404, if (!bad) "example" else if (restart) "" else "wrong",
                    if (!bad) "patches" else if (restart) "wrong" else "")
                    .replace("\"version\":", "\"icon_url\":\"https://example.org/$replies.png\",\"version\":")
            }
            if ("RegistrySourceBundles" in query) {
                body.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
            } else body
        }
        suspend fun hydrate() {
            val api = org.koin.core.context.GlobalContext.get().get<ExternalBundlesApi>()
            val source = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
            val result = api.lookupDiscoveryHydration(resolved, "latest") ?: return
            assertTrue(source.hydrateDiscoveryMetadata(resolved, result.selected?.toExternalBundleMetadata(false),
                result.icons, migrationEndpoint = null))
        }
        suspend fun reject() {
            hydrate()
            assertEquals(1, replies)
            assertEquals(saved, ExternalBundleMetadataStore.read(directory), "published conflicting hydration")
        }
        if (restart) withRegistry(response) { reject() }
        withRegistry(response) {
            if (!restart) reject()
            hydrate()
            assertEquals(2, replies, "cached a rejected hydration response")
            val repaired = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals("https://example.org/2.png", repaired.iconUrl)
            assertEquals(if (fallback) saved.downloadUrl else "https://example.org/404.rvp", repaired.downloadUrl)
            assertEquals("example", repaired.ownerName)
            assertEquals("patches", repaired.repoName)
        }
    }

    @Test fun migratedJsonGitLabIgnoresMirrorTag() = checkJsonPublisher(321)
    @Test fun migratedJsonGitLabIgnoresMirrorHistory() = checkJsonPublisher(322, history = true)
    @Test fun migratedJsonGitHubStillQueriesPublisher() = checkJsonPublisher(323, github = true)

    @Test fun legacyStableGitLabIgnoresMirrorTag() = checkJsonPublisher(581, catalog = ExternalBundlesEndpoints.STABLE_HOST)
    @Test fun legacyDevGitLabIgnoresMirrorHistory() =
        checkJsonPublisher(582, history = true, catalog = ExternalBundlesEndpoints.DEV_HOST)
    @Test fun legacyStableGitHubQueriesPublisher() =
        checkJsonPublisher(583, github = true, catalog = ExternalBundlesEndpoints.STABLE_HOST)

    @Test fun legacyJsonHistoryFiltersCachedMirrorRows() = runBlocking {
        for (catalog in listOf(ExternalBundlesEndpoints.STABLE_HOST, ExternalBundlesEndpoints.DEV_HOST)) {
            val directory = temporary.newFolder()
            val publisher = "https://gitlab.com/example/patches"
            val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(catalog, publisher, false))
            val source = JsonPatchBundle("Test", 731584, null, null, null, null, null, directory,
                endpoint, false, true, null, true)
            val key = source.changelogHistoryIdentity()
            val valid = PatchBundleChangelogEntry("v2", "local", pageUrl = publisher)
            val mirror = PatchBundleChangelogEntry("v1", "foreign", pageUrl = "https://github.com/mirror/files/releases/tag/v1")
            directory.resolve("changelog_history_identity.txt").writeText(key)
            directory.resolve("changelog_history.json").writeText(Json.encodeToString(listOf(valid, mirror)))
            assertEquals(listOf(valid), BundleChangelogStore(directory).read(key))
        }
    }

    private fun checkJsonPublisher(
        id: Int, history: Boolean = false, github: Boolean = false, catalog: String = ExternalBundlesEndpoints.REGISTRY_HOST
    ) = runBlocking {
        val host = if (github) "github.com" else "gitlab.com"
        val legacy = requireNotNull(legacyDiscoveryEndpoint(
            "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v3/bundle" +
                "?source_url=https%3A%2F%2F$host%2Fexample%2Fpatches&version=latest&channel=stable"
        ))
        val endpoint = requireNotNull(discoveryRegistryMigration(legacy, null)).endpoint
            .replace(ExternalBundlesEndpoints.REGISTRY_HOST, catalog)
        val directory = temporary.newFolder()
        val source = JsonPatchBundle("Test", 731000 + id, null, null, null, null, null, directory,
            endpoint, false, true, null, true)
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            requests += request.url.host
            """{"download_url":"https://github.com/mirror/files/releases/download/v1/test.rvp",
                "page_url":"https://github.com/mirror/files/releases/tag/v1","version":"v1",
                "description":"registry notes","created_at":"2026-01-01T00:00:00Z"}"""
        }) {
            if (history) assertTrue(source.fetchHistoricalChangelogEntries().isEmpty())
            else {
                val latest = source.fetchLatestChangelog()
                assertEquals("registry notes", latest.asset.description)
                assertEquals("https://$host/example/patches", latest.asset.pageUrl)
                assertTrue(!latest.hasReleaseBody)
            }
            assertEquals(listOf(catalog), requests)
            assertEquals(if (github) 1 else 0, githubLookups.get())
            assertEquals(null, ExternalBundleMetadataStore.read(directory))
        }
    }

    @Test fun explicitGitLabSourceSkipsGitHubLatestAndHistory() = runBlocking {
        val url = "https://gitlab.com/group/patches"
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, url, false))
        val bundle = ExternalGraphqlPatchBundle(
            "Test", 731056, null, null, null, null, null, temporary.newFolder(), endpoint, false, true, null, true,
            ExternalBundleMetadata(56, "https://github.com/mirror/files/56.rvp", version = "v1",
                sourceUrl = url, isPrerelease = false, description = "selected")
        )
        withRegistry(reply = { lookup(56, "group", "patches").replace("https://github.com/example/patches", url) }) {
            assertEquals("selected", bundle.fetchLatestChangelog().asset.description)
            val row = bundle.fetchHistoricalChangelogEntries().single()
            assertEquals(0, githubLookups.get())
            assertEquals("registry notes", row.description)
            assertEquals(url, row.pageUrl)
        }
    }

    @Test fun gitSuffixUsesCanonicalGitHubForLatestAndHistory() = runBlocking {
        val url = "http://github.com/example/patches.git/"
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, url, false))
        val bundle = ExternalGraphqlPatchBundle(
            "Test", 731072, null, null, null, null, null, temporary.newFolder(), endpoint, false, true, null, true,
            ExternalBundleMetadata(72, "https://github.com/mirror/files/72.rvp", version = "v1",
                sourceUrl = url, isPrerelease = false, description = "selected")
        )
        withRegistry(reply = { lookup(72, "example", "patches.git").replace("https://github.com/example/patches", url) }) {
            bundle.fetchLatestChangelog()
            val row = bundle.fetchHistoricalChangelogEntries().single()
            assertEquals(2, githubLookups.get())
            assertEquals("https://github.com/example/patches", bundle.discoveryChangelogRepository())
            assertEquals("https://github.com/example/patches/releases/tag/v1", row.pageUrl)
        }
    }

    @Test fun failedLegacyMigrationCannotUpdateFromNames() = checkLegacyUpdate(301, false)
    @Test fun blankLegacySourceCannotUpdateFromNames() = checkLegacyUpdate(302, true)

    private fun checkLegacyUpdate(id: Int, blank: Boolean) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/v1/bundle/$id"
        val legacy = requireNotNull(legacyDiscoveryEndpoint(endpoint))
        val publisher = "https://gitlab.com/example/patches"
        val saved = ExternalBundleMetadata(id, "https://example.org/selected.rvp", version = "v0",
            ownerName = "example", repoName = "patches", isPrerelease = false, apiHost = host,
            sourceUrl = if (blank) " " else null)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val key = source.changelogHistoryIdentity()
        val original = AtomicInteger()
        val foreign = AtomicInteger()
        var recovered = false
        withRegistry(reply = { request ->
            val reply = lookup(id, "example", "patches")
            if (request.url.host != host) {
                foreign.incrementAndGet()
                val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                if ("RegistrySourceBundles" in body) {
                    reply.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
                } else reply
            } else {
                original.incrementAndGet()
                when {
                    recovered -> reply.replace("github.com", "gitlab.com")
                    blank -> reply.replace("https://github.com/example/patches", "")
                    else -> """{"data":{"catalog_generation":"g","bundle":[]}}"""
                }
            }
        }) {
            assertEquals(null, resolveNumericDiscoveryMigration(legacy, saved) { null })
            val failure = runCatching { source.update() }.exceptionOrNull()
            val disk = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(saved.sourceUrl, disk.sourceUrl, "Unexpected publisher: ${disk.sourceUrl?.substringAfter("://")}")
            assertEquals(saved, disk)
            assertEquals(0, foreign.get(), "Owner and repository do not identify a forge")
            assertEquals(1, original.get())
            assertTrue(failure is IOException, "Expected an unresolved source error, got $failure")
            assertEquals(key, source.changelogHistoryIdentity())
            val cold = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
            assertEquals(key, cold.changelogHistoryIdentity())
            recovered = true
            assertEquals("v1", source.fetchLatestReleaseInfo().version)
            assertEquals(2, original.get())
            assertEquals(0, foreign.get())
            val updated = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(publisher, updated.sourceUrl)
            assertEquals(publisher, resolveNumericDiscoveryMigration(legacy, updated) { error("Offline") }?.sourceUrl)
            val reopened = numericBundle(updated, directory, endpoint)
            assertEquals("gitlab.com", reopened.changelogOrigin().forge)
            assertEquals(source.changelogHistoryIdentity(), reopened.changelogHistoryIdentity())
        }
    }

    @Test fun namedRegistryIdRejectsCompleteRename() = checkNamedRegistryId(585)
    @Test fun namedRegistryIdRejectsForgeChangeAfterRestart() = checkNamedRegistryId(586, restart = true)
    @Test fun namedRegistryIdRejectsCachedMirror() = checkNamedRegistryId(587, cached = true)

    private fun checkNamedRegistryId(id: Int, restart: Boolean = false, cached: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/example/patches/latest"
        val publisher = "https://github.com/example/patches"
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "example", repoName = "patches", sourceUrl = publisher, resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, saved)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
        val source = reopen()
        val key = source.changelogHistoryIdentity()
        BundleChangelogStore(directory).write(key, entries)
        val good = lookup(id, "example", "patches")
        val foreign = if (restart) good.replace("github.com", "gitlab.com") else
            lookup(id, "mirror", "files").replace("example/patches", "mirror/files")
        var calls = 0
        val reply: (Request) -> String = {
            if (++calls == 1) foreign.replace("registry notes", "foreign notes").replace("v1", "foreign") else good
        }
        suspend fun reject() {
            val result = runCatching { source.fetchLatestChangelogAsset() }
            assertTrue(result.exceptionOrNull() is IOException, "Foreign ID response: $result")
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            assertEquals(entries, BundleChangelogStore(directory).read(key))
        }
        if (restart) withRegistry(reply) { reject() }
        withRegistry(reply) {
            if (cached) {
                val numeric = numericBundle(saved)
                assertEquals("foreign", numeric.fetchLatestReleaseInfo(refresh = true).version)
            } else if (!restart) reject()
            val reader = if (restart) reopen() else source
            val latest = reader.fetchLatestChangelogAsset().asset
            assertEquals("v1", latest.version)
            assertEquals("registry notes", latest.description)
            assertEquals(2, calls)
            assertEquals(publisher, ExternalBundleMetadataStore.read(directory)?.sourceUrl)
            assertEquals(latest, reopen().fetchLatestReleaseInfo())
        }
    }

    private fun discoveryArchive(version: String) = java.io.ByteArrayOutputStream().also { bytes ->
        val manifest = java.util.jar.Manifest().apply {
            mainAttributes.putValue("Manifest-Version", "1.0")
            mainAttributes.putValue("Version", version)
        }
        java.util.jar.JarOutputStream(bytes, manifest).use { jar ->
            jar.putNextEntry(java.util.jar.JarEntry("classes.dex"))
            jar.write(byteArrayOf(1, 2, 3))
        }
    }.toByteArray()

    @Test fun registryLatestCannotUseArtifactPublisher() = checkMissingPublisher("/api/v3/bundle")
    @Test fun mixedRegistryLatestCannotUseArtifactPublisher() = checkMissingPublisher("/API/V3/BUNDLE")
    @Test fun registryLatestKeepsKnownSourceOverMirror() = checkMissingPublisher("/Api/V3/Bundle", known = true)

    private fun checkMissingPublisher(path: String, known: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}$path?version=latest&channel=stable"
        val publisher = "https://github.com/example/patches"
        val saved = ExternalBundleMetadata(1085, "https://github.com/mirror/files/releases/download/v1/test.rvp",
            ownerName = "example", repoName = "patches", sourceUrl = publisher.takeIf { known }, version = "old")
        ExternalBundleMetadataStore.write(directory, saved)
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests += body
            val reply = if ("mirror/files" in body) lookup(1086, "mirror", "files").replace("example/patches", "mirror/files")
                else lookup(1086, "example", "patches")
            reply.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }) {
            val source = numericBundle(saved, directory, endpoint)
            val result = runCatching { source.fetchLatestReleaseInfo(refresh = true) }
            val reopened = ExternalBundleMetadataStore.read(directory)
            if (known) {
                assertEquals("v1", result.getOrThrow().version)
                assertTrue(requests.single().contains("example/patches"))
                assertEquals(publisher, reopened?.sourceUrl)
            } else {
                assertTrue(requests.isEmpty(), "Unresolved source queried an artifact publisher: ${reopened?.ownerName}")
                assertTrue(result.isFailure)
                assertEquals(saved, reopened)
            }
        }
    }

    @Test fun inferredStableRejectsPendingPreview() = checkInferredChannel(5111, "stable", true, reject = true)
    @Test fun inferredDevRejectsPendingStable() = checkInferredChannel(5112, "dev", false, reject = true)
    @Test fun inferredStableRejectsUnforcedPreview() = checkInferredChannel(5113, "stable", true, pending = false, reject = true)
    @Test fun inferredDevRejectsUnforcedStable() = checkInferredChannel(5114, "dev", false, pending = false, reject = true)
    @Test fun inferredStableRejectsPendingUnknown() = checkInferredChannel(5115, "stable", null, reject = true)
    @Test fun inferredStableDropsMislabelledHistory() = checkInferredChannel(5116, "stable", true, reject = true, history = true)
    @Test fun inferredStableKeepsPendingStable() = checkInferredChannel(5117, "stable", false)
    @Test fun inferredDevKeepsUnforcedPreview() = checkInferredChannel(5118, "dev", true, pending = false)
    @Test fun inferredAnyKeepsPendingPreview() = checkInferredChannel(5119, "any", true)
    @Test fun inferredOmittedChannelKeepsPreview() = checkInferredChannel(5120, null, true)
    @Test fun numericKeepsPendingPreview() = checkInferredChannel(5121, null, true, numeric = true)

    private fun checkInferredChannel(
        id: Int, channel: String?, preview: Boolean?, pending: Boolean = true, reject: Boolean = false,
        history: Boolean = false, numeric: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.REGISTRY_HOST
        val endpoint = if (numeric) "https://$host/api/v1/bundle/$id" else
            "https://$host/api/v3/bundle?version=latest" + (channel?.let { "&channel=$it" } ?: "")
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
            description = "saved notes", isPrerelease = preview, pendingDiscoveryEndpoint = endpoint.takeIf { pending })
        ExternalBundleMetadataStore.write(directory, saved)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
        val source = reopen()
        val selected = channel == "dev"
        val store = BundleChangelogStore(directory)
        if (history) {
            val old = "$endpoint|history|owner=example|repo=patches|prerelease=$selected"
            store.write(old, entries)
            assertEquals(entries, store.read(old))
            assertTrue(store.read(source.changelogHistoryIdentity()).isEmpty(), "Reused mislabelled preview history")
        }
        val requests = mutableListOf<String>()
        val reply: (Request) -> String = { request ->
            requests += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val pre = if (requests.size == 1) !selected else selected
            lookup(id, "example", "patches").replace("\"version\"", "\"is_prerelease\":$pre,\"version\"")
                .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }
        suspend fun rejectMismatch() {
            val result = runCatching {
                if (pending) source.fetchLatestReleaseInfo(refresh = true) else source.fetchLatestChangelog().asset
            }
            assertTrue(result.isFailure, "Accepted ${result.getOrNull()?.downloadUrl} for $channel")
            assertEquals(1, requests.size)
            assertEquals(null, source.latestPublishedRelease())
            assertEquals(0, githubLookups.get())
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
        }
        if (history) withRegistry(reply) { rejectMismatch() }
        withRegistry(reply) {
            if (reject && !history) rejectMismatch()
            val reader = if (history) reopen() else source
            val asset = reader.fetchLatestChangelog().asset
            assertEquals(if (reject) "registry notes" else "saved notes", asset.description)
            assertEquals(if (reject) "https://example.org/$id.rvp" else saved.downloadUrl, asset.downloadUrl)
            assertEquals(asset, reader.fetchLatestReleaseInfo())
            assertEquals(asset, reader.latestPublishedRelease()?.asset)
            assertEquals(if (reject) 2 else 0, requests.size)
            assertTrue(requests.all { "RegistrySourceBundles" in it && "github.com/example/patches" in it &&
                "\"is_prerelease\":{\"_eq\":$selected}" in it })
            val persisted = requireNotNull(ExternalBundleMetadataStore.read(directory))
            if (reject) {
                assertEquals(selected, persisted.isPrerelease)
                assertEquals(asset.downloadUrl, persisted.downloadUrl)
                assertEquals(asset.description, persisted.description)
            } else assertEquals(saved, persisted)
            if (history) {
                val cold = reopen().changelogHistoryIdentity()
                assertTrue(store.read(cold).isEmpty())
                store.write(cold, entries)
                assertEquals(entries, store.read(reopen().changelogHistoryIdentity()))
            }
        }
    }

    @Test fun inferredPublisherRejectsHydration() = checkInferredPublisher(4912, "hydration")
    @Test fun inferredPublisherRejectsConflictingLatest() = checkInferredPublisher(4901, "latest")
    @Test fun inferredPublisherRejectsPendingRelease() = checkInferredPublisher(4902, "pending")
    @Test fun inferredPublisherRejectsWarmRelease() = checkInferredPublisher(4903, "warm")
    @Test fun inferredPublisherRejectsVerifiedDiskHistory() = checkInferredPublisher(4904, "disk")
    @Test fun inferredPublisherRejectsHistoryLookup() = checkInferredPublisher(4905, "history")
    @Test fun inferredPublisherRejectsStaleSelection() = checkInferredPublisher(4906, "selection")
    @Test fun inferredPublisherRejectsStalePicker() = checkInferredPublisher(4907, "picker")
    @Test fun inferredPublisherRejectsPartialOwner() = checkInferredPublisher(4908, "owner")
    @Test fun inferredPublisherRejectsPartialRepo() = checkInferredPublisher(4909, "repo")
    @Test fun inferredPublisherAcceptsPartialAlias() = checkInferredPublisher(4910, "alias")
    @Test fun explicitPublisherOverridesStaleSidecar() = checkInferredPublisher(4911, "explicit")

    private fun checkInferredPublisher(id: Int, scenario: String) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.REGISTRY_HOST
        val publisher = "https://github.com/example/patches"
        val stale = "https://github.com/stale/page"
        val endpoint = "https://$host/api/v3/bundle?version=latest&channel=stable" +
            if (scenario == "explicit") "&source_url=$publisher" else ""
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "example".takeUnless { scenario == "repo" },
            repoName = "patches".takeUnless { scenario == "owner" || scenario == "alias" },
            sourceUrl = if (scenario == "alias") "https://github.com/Example/Patches.git" else stale,
            isPrerelease = false, description = "original", apiHost = host, resolvedFromLookup = scenario != "pending",
            pendingDiscoveryEndpoint = endpoint.takeIf { scenario == "pending" })
        val store = BundleChangelogStore(directory)
        if (scenario == "disk") store.write(
            "$endpoint|history|owner=example|repo=patches|prerelease=false|verifiedPath", entries)
        val requests = mutableListOf<String>()
        val reply: (Request) -> String = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests += body
            val valid = "example/patches" in body.lowercase()
            val row = (if (valid) lookup(id, "example", "patches") else
                lookup(id, "stale", "page").replace(publisher, stale))
                .replace("\"version\":", "\"is_prerelease\":false,\"bundle_type\":\"patches\",\"version\":")
            if ("/patches" in body.lowercase() || "stale/page" in body)
                row.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
            else row
        }
        fun open() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
        if (scenario == "warm") withRegistry(reply) {
            ExternalBundleMetadataStore.write(directory, saved.copy(sourceUrl = publisher))
            assertEquals("v1", open().fetchLatestReleaseInfo(refresh = true).version)
            assertEquals(1, requests.size)
            requests.clear()
        }
        ExternalBundleMetadataStore.write(directory, saved)
        repeat(if (scenario in listOf("alias", "explicit")) 1 else 2) {
            withRegistry(reply) {
                val bundle = open()
                when (scenario) {
                    "alias", "explicit" -> {
                        assertEquals("v1", bundle.fetchLatestReleaseInfo(refresh = true).version)
                        assertTrue(requests.single().contains("example/patches", ignoreCase = true))
                        assertEquals(publisher, ExternalBundleMetadataStore.read(directory)?.sourceUrl)
                        return@withRegistry
                    }
                    "disk" -> assertTrue(store.read(bundle.changelogHistoryIdentity()).isEmpty(), "Reused stale history")
                    "history" -> {
                        val result = runCatching { bundle.fetchScopedHistory(10) }
                        assertEquals(0, requests.size, "History queried a conflicting publisher")
                        assertEquals(null, result.getOrThrow())
                    }
                    "hydration" -> {
                        registryBundleIconSource(endpoint, saved.sourceUrl, saved.ownerName, saved.repoName,
                            saved.isPrerelease)?.let { selected ->
                            val target = DiscoveryRegistryMigration(endpoint, selected.sourceUrl, selected.prerelease)
                            val api = org.koin.core.context.GlobalContext.get().get<ExternalBundlesApi>()
                            val result = requireNotNull(api.lookupDiscoveryHydration(target, "latest"))
                            bundle.hydrateDiscoveryMetadata(target,
                                result.selected?.toExternalBundleMetadata(target.prerelease), result.icons, null)
                        }
                    }
                    "selection" -> {
                        val selected = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(host, stale, true))
                        assertFailsWith<IOException> { numericBundle(saved, directory, selected).stageReleaseSelection(endpoint) }
                    }
                    "picker" -> assertFailsWith<IllegalArgumentException> {
                        app.universal.patch.manager.ui.component.bundle.discoveryPickerSnapshot(
                            org.koin.core.context.GlobalContext.get().get(), endpoint, stale, saved)
                    }
                    else -> {
                        val result = runCatching { bundle.fetchLatestReleaseInfo(refresh = scenario !in listOf("warm", "pending")) }
                        assertTrue(result.isFailure, "Accepted $scenario release: ${result.getOrNull()?.version}, " +
                            "saved owner: ${ExternalBundleMetadataStore.read(directory)?.ownerName}")
                        assertEquals(null, bundle.latestPublishedRelease())
                    }
                }
                assertEquals(0, requests.size, "Queried conflicting $scenario publisher")
                assertEquals(0, githubLookups.get())
                assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            }
        }
    }

    private enum class SelectionFailure {
        SETTINGS, METADATA, COMMIT, REFRESH, REPLACEMENT, FIRST_INSTALL, READ, LATE_READ, CANCEL_READ, UNRESOLVED, LATE_UNRESOLVED
    }

    @Test fun finalCommitReadFaultRestoresSignedFiles() = checkSelectionFailure(SelectionFailure.READ)
    @Test fun committedReadFaultKeepsSignedFiles() = checkSelectionFailure(SelectionFailure.LATE_READ)
    @Test fun cancelledCommitReadFaultRestoresSignedFiles() = checkSelectionFailure(SelectionFailure.CANCEL_READ)
    @Test fun unresolvedCommitReadKeepsArchiveBackup() = checkSelectionFailure(SelectionFailure.UNRESOLVED)
    @Test fun deferredCommittedSelectionKeepsSignedFiles() = checkSelectionFailure(SelectionFailure.LATE_UNRESOLVED)

    @Test fun failedSelectionSidecarKeepsInstalledArchiveAndUrl() = checkSelectionFailure(SelectionFailure.METADATA)
    @Test fun failedSelectionSettingsKeepsInstalledArchiveAndUrl() = checkSelectionFailure(SelectionFailure.SETTINGS)
    @Test fun finalSelectionCommitRestoresSignedArchiveSidecarsAndRetry() = checkSelectionFailure(SelectionFailure.COMMIT)
    @Test fun finalSelectionCommitPreservesNewerSettingsAndIcons() = checkSelectionFailure(SelectionFailure.REFRESH)
    @Test fun finalSelectionCommitCannotUndoReplacement() = checkSelectionFailure(SelectionFailure.REPLACEMENT)
    @Test fun finalSelectionCommitRemovesFirstInstallAndRetries() = checkSelectionFailure(SelectionFailure.FIRST_INSTALL)

    private fun signedSelection(bytes: ByteArray): ByteArray {
        val key = org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters(java.security.SecureRandom())
        val message = "MorpheSig1".toByteArray() + java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val signature = org.bouncycastle.crypto.signers.Ed25519Signer().apply {
            init(true, key)
            update(message, 0, message.size)
        }.generateSignature()
        val encoder = java.util.Base64.getEncoder()
        val comment = "MorpheSig1 ${encoder.encodeToString(key.generatePublicKey().encoded)} ${encoder.encodeToString(signature)}".toByteArray()
        return bytes.copyOf(bytes.size - 2) + byteArrayOf(comment.size.toByte(), (comment.size ushr 8).toByte()) + comment
    }

    private fun checkSelectionFailure(failure: SelectionFailure) = runBlocking {
        val deferred = failure == SelectionFailure.UNRESOLVED || failure == SelectionFailure.LATE_UNRESOLVED
        val committed = failure == SelectionFailure.LATE_READ || failure == SelectionFailure.LATE_UNRESOLVED
        var recover: (suspend () -> Unit)? = null
        val readFault = deferred || failure in listOf(SelectionFailure.READ, SelectionFailure.LATE_READ,
            SelectionFailure.CANCEL_READ)
        var checks = 0
        val settingsFailure = failure == SelectionFailure.SETTINGS
        val commitFailure = !settingsFailure && failure != SelectionFailure.METADATA
        val newer = failure == SelectionFailure.REFRESH
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.REGISTRY_HOST
        val publisher = "https://github.com/example/patches"
        val endpoint = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(host, publisher, true))
        val saved = ExternalBundleMetadata(588, "https://example.org/old.rvp", version = "old",
            ownerName = "example", repoName = "patches", sourceUrl = publisher, isPrerelease = false)
        ExternalBundleMetadataStore.write(directory, saved)
        val archive = directory.resolve("patches.jar").apply { writeBytes(discoveryArchive("old")) }
        directory.resolve("installed_artifact_url").writeText(saved.downloadUrl)
        val next = if (commitFailure) signedSelection(discoveryArchive("v1")) else discoveryArchive("v1")
        val pin = directory.resolve("morphe-signing.key")
        val newerSettings = RepositoryBundleSettings(useLatest = true)
        if (commitFailure) {
            pin.writeText("")
            directory.resolve("installed-repository.sha256").writeText("old hash")
            directory.resolve("installed-gitlab-release").writeText("old link")
        }
        val target = RepositoryBundleSettings(usePrereleases = true)
        RepositoryBundleSettingsStore.write(directory, RepositoryBundleSettings())
        val sidecar = directory.resolve(if (settingsFailure) "repository_bundle_settings.json" else "external_bundle.json")
        val backup = directory.resolve("active.json")
        var injections = 0
        fun bytes() = directory.listFiles()!!.associate { it.name to it.readBytes().toList() }
        if (failure == SelectionFailure.FIRST_INSTALL) {
            directory.listFiles()!!.forEach { check(it.delete()) }
        }
        val before = bytes()
        val replacement = discoveryArchive("replacement")
        withRegistry(reply = {
            lookup(589, "example", "patches").replace("\"version\"", "\"is_prerelease\":true,\"version\"")
                .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
        }, artifact = next) {
            var durableChanges = 0
            suspend fun select(block: Boolean) {
                val candidate = numericBundle(saved, directory, endpoint)
                candidate.stageReleaseSelection(endpoint)
                candidate.fetchLatestReleaseInfo(refresh = true)
                assertEquals("v1", candidate.downloadLatest().versionSignature)
                if (block && !commitFailure) {
                    check(sidecar.renameTo(backup) && sidecar.mkdir())
                    injections++
                }
                try {
                    candidate.commitReleaseSelection(target, rolledBack = {
                        checks++
                        if (readFault && (checks == 1 || deferred && checks == 2)) throw IOException("row read")
                        !committed
                    }, onDurableChange = { durableChanges++ }, onUnresolved = { recover = it }) { publish ->
                        publish()
                        if (block && commitFailure) {
                            assertTrue(next.contentEquals(archive.readBytes()))
                            assertTrue(pin.readText().isNotBlank())
                            assertEquals(target, RepositoryBundleSettingsStore.read(directory))
                            val selected = requireNotNull(ExternalBundleMetadataStore.read(directory))
                            assertEquals("v1", selected.version)
                            if (failure == SelectionFailure.REPLACEMENT) {
                                val other = directory.resolve("replacement.jar").apply { writeBytes(replacement) }
                                archive.setWritable(true)
                                java.nio.file.Files.move(other.toPath(), archive.toPath(),
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                                directory.resolve("installed_artifact_url").writeText("replacement")
                            }
                            if (newer) {
                                RepositoryBundleSettingsStore.write(directory, newerSettings)
                                ExternalBundleMetadataStore.write(directory, selected.copy(iconUrl = "new icon"))
                            }
                            injections++
                            if (failure == SelectionFailure.CANCEL_READ) throw kotlinx.coroutines.CancellationException("final commit")
                            throw IOException("final commit")
                        }
                    }
                } finally {
                    if (block && !commitFailure) check(sidecar.delete() && backup.renameTo(sidecar))
                }
            }
            try {
                val error = if (failure == SelectionFailure.CANCEL_READ) {
                    assertFailsWith<kotlinx.coroutines.CancellationException> { select(true) }
                } else assertFailsWith<IOException> { select(true) }
                assertTrue(error.message.orEmpty().contains(if (commitFailure) "final commit" else sidecar.name), error.toString())
                assertEquals(1, injections)
                assertEquals(if (committed && !deferred) 1 else 0, durableChanges)
                if (readFault) assertEquals(2, checks, "Recheck the durable row before deciding")
                if (deferred) {
                    assertTrue(error.suppressed.any { it.message == "row read" })
                    assertTrue(next.contentEquals(archive.readBytes()))
                    assertTrue(directory.listFiles()!!.any { it.readBytes().toList() == before["patches.jar"] },
                        "Lost the only backup while the durable row was unreadable")
                    requireNotNull(recover).invoke()
                    assertEquals(3, checks)
                } else assertTrue(error.suppressed.isEmpty(), error.suppressed.contentToString())
                if (committed) {
                    assertTrue(next.contentEquals(archive.readBytes()))
                    assertEquals(target, RepositoryBundleSettingsStore.read(directory))
                    assertEquals("v1", ExternalBundleMetadataStore.read(directory)?.version)
                    assertEquals("https://example.org/589.rvp", directory.resolve("installed_artifact_url").readText())
                    assertTrue(pin.readText().isNotBlank())
                    assertTrue(directory.listFiles()!!.none { it.readBytes().toList() == before["patches.jar"] })
                    return@withRegistry
                }
                if (failure == SelectionFailure.REPLACEMENT) {
                    assertTrue(replacement.contentEquals(archive.readBytes()))
                    assertEquals("replacement", directory.resolve("installed_artifact_url").readText())
                    assertTrue(pin.readText().isNotBlank())
                    assertEquals(target, RepositoryBundleSettingsStore.read(directory))
                    return@withRegistry
                }
                if (newer) {
                    assertEquals(newerSettings, RepositoryBundleSettingsStore.read(directory))
                    assertEquals(saved.copy(iconUrl = "new icon"), ExternalBundleMetadataStore.read(directory))
                    val skip = setOf("repository_bundle_settings.json", "external_bundle.json")
                    assertTrue(before - skip == bytes() - skip)
                } else {
                    val after = bytes()
                    val changed = (before.keys + after.keys).filter { before[it] != after[it] }
                    assertTrue(changed.isEmpty(), "Selection changed $changed")
                }
                select(false)
                if (commitFailure) assertTrue(pin.readText().isNotBlank())
                assertEquals(target, RepositoryBundleSettingsStore.read(directory))
                assertTrue(next.contentEquals(archive.readBytes()))
                assertEquals("https://example.org/589.rvp", directory.resolve("installed_artifact_url").readText())
                assertEquals("v1", ExternalBundleMetadataStore.read(directory)?.version)
            } finally {
                archive.setWritable(true)
            }
        }
    }

    @Test fun namedCloneRequiresOneLiteralSuffixOnTheSameRepository() {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/v2/bundle/example/patches.git/latest?channel=stable"
        val legacy = requireNotNull(legacyDiscoveryEndpoint(endpoint))
        for (path in listOf("Example/patches", "example/Patches", "example/patches.git.git",
            "example/sub/patches", "example/patches.GIT", "example/patches%2Egit", "example/other")) {
            assertEquals(legacy.sourceUrl, discoveryRegistryMigration(legacy, "https://gitlab.com/$path")?.sourceUrl, path)
        }
        val repeated = requireNotNull(legacyDiscoveryEndpoint(endpoint.replace("patches.git", "patches.git.git")))
        assertEquals(repeated.sourceUrl,
            discoveryRegistryMigration(repeated, "https://gitlab.com/example/patches.git")?.sourceUrl)
    }

    @Test fun namedV1MixedGitLabOriginReopensOffline() = checkMixedGitLabMigration("v1")
    @Test fun namedV2MixedGitLabOriginReopensOffline() = checkMixedGitLabMigration("v2")
    @Test fun namedV2MixedGitLabReplyReopensAfterHydration() = checkMixedGitLabMigration("v2", online = true)

    private fun checkMixedGitLabMigration(api: String, online: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/$api/bundle/Group/Patches/latest?channel=stable"
        val alias = "HTTPS://GitLab.COM/Group/Patches.git/"
        val canonical = "https://gitlab.com/Group/Patches"
        val saved = ExternalBundleMetadata(303, "https://example.org/selected.rvp", version = "v2",
            ownerName = "Group", repoName = "Patches", isPrerelease = false, apiHost = host,
            sourceUrl = if (online) canonical else alias)
        val store = ExternalBundleMetadataStore
        store.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val legacy = requireNotNull(legacyDiscoveryEndpoint(endpoint))
        val target = requireNotNull(discoveryRegistryMigration(legacy, saved.sourceUrl))
        assertEquals(saved.sourceUrl?.trimEnd('/'), target.sourceUrl)
        val reply = if (online) saved.copy(apiHost = ExternalBundlesEndpoints.REGISTRY_HOST,
            bundleId = 404, sourceUrl = alias, resolvedFromLookup = true) else null
        assertTrue(source.hydrateDiscoveryMetadata(target, reply, null, target.endpoint))

        val cold = temporary.newFolder()
        directory.resolve(store.FILE_NAME).copyTo(cold.resolve(store.FILE_NAME))
        assertEquals(null, store.migrationTarget(cold, source.uid, endpoint))
        val updated = requireNotNull(store.read(cold))
        assertEquals(target.endpoint, store.migrationTarget(cold, source.uid, endpoint))
        assertEquals(reply?.sourceUrl ?: target.sourceUrl, updated.sourceUrl)
        assertEquals(reply?.bundleId ?: 0, updated.bundleId)
        assertEquals(saved.downloadUrl, updated.downloadUrl)
        val reopened = numericBundle(updated, cold, target.endpoint)
        assertEquals("gitlab.com", reopened.changelogOrigin().forge)
    }

    @Test fun namedCloneV1KeepsScopedGitLabHistory() = checkNamedClone("v1")
    @Test fun namedCloneV2KeepsScopedGitLabHistory() = checkNamedClone("v2")

    @Test fun namedV1IgnoresMatchingMirror() = checkNamedMirror("v1")
    @Test fun namedV2IgnoresMatchingMirror() = checkNamedMirror("v2")

    private fun checkNamedMirror(api: String) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/$api/bundle/group/patches.git/latest?channel=stable"
        val saved = ExternalBundleMetadata(304, "https://mirror.example/group/patches/releases/v1.rvp", version = "v1",
            ownerName = "group", repoName = "patches", isPrerelease = false, apiHost = host)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        assertEquals("github.com", source.changelogOrigin().forge)
        val legacy = requireNotNull(legacyDiscoveryEndpoint(endpoint))
        val target = requireNotNull(discoveryRegistryMigration(legacy, downloadUrl = saved.downloadUrl))
        assertTrue(source.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
        assertEquals(legacy.sourceUrl, target.sourceUrl, "Unexpected publisher: ${target.sourceUrl.substringAfter("://")}")
        val updated = requireNotNull(ExternalBundleMetadataStore.read(directory))
        assertEquals(legacy.sourceUrl, updated.sourceUrl)
        assertEquals("github.com", numericBundle(updated, directory, target.endpoint).changelogOrigin().forge)
    }

    @Test fun namedCloneKeepsPortScopedGitLabHistory() = checkNamedClone("v1", "gitlab.com:8443")

    private fun checkNamedClone(api: String, forge: String = "gitlab.com") = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/$api/bundle/example/patches.git/latest?channel=stable"
        val publisher = "https://$forge/example/patches"
        val saved = ExternalBundleMetadata(303, "https://example.org/selected.rvp", version = "v2",
            ownerName = "example", repoName = "patches", isPrerelease = false, apiHost = host, sourceUrl = publisher)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val key = source.changelogHistoryIdentity()
        assertTrue(key.endsWith("|forge=$forge"))
        BundleChangelogStore(directory).write(key, entries)
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint)), publisher))
        assertEquals(publisher, target.sourceUrl, "Migrated to ${target.sourceUrl.substringAfter("://")}")
        assertEquals(false, target.prerelease)
        assertTrue(source.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
        val updated = requireNotNull(ExternalBundleMetadataStore.read(directory))
        val reopened = ExternalGraphqlPatchBundle("Test", source.uid, null, null, null, null, null, directory,
            target.endpoint, false, true, null, true, updated)
        assertEquals(forge, reopened.changelogOrigin().forge)
        assertEquals(entries, BundleChangelogStore(directory).read(reopened.changelogHistoryIdentity()))
    }

    @Test fun numericMigrationRejectsPartialOwner() = checkPartialMigration("new", "", "github.com/new/patches")
    @Test fun numericMigrationRejectsPartialRepo() = checkPartialMigration("", "new", "github.com/old/new")
    @Test fun numericMigrationRejectsPartialPath() = checkPartialMigration("old", "", "github.com/new/patches")
    @Test fun numericMigrationRejectsPartialOwnerDespiteUrl() = checkPartialMigration("new", "", "github.com/old/patches")
    @Test fun numericMigrationRejectsPartialRepoDespiteUrl() = checkPartialMigration("", "new", "github.com/old/patches")
    @Test fun numericMigrationRejectsPartialGitLabCase() = checkPartialMigration("OLD", "", "gitlab.com/old/patches")
    @Test fun numericMigrationAcceptsPartialGitHubAlias() =
        checkPartialMigration("", "PATCHES.git", "github.com/Old/Patches.git", accepted = true)
    @Test fun numericMigrationAcceptsPartialGitLabClone() =
        checkPartialMigration("old", "", "gitlab.com/old/patches.git", accepted = true)
    @Test fun numericMigrationAcceptsCompleteRename() =
        checkPartialMigration("new", "patches", "github.com/new/patches", accepted = true)

    @Test fun numericMigrationRejectsSavedOwnerMove() =
        checkPartialMigration("new", "", "github.com/new/patches", savedRepo = null)
    @Test fun numericMigrationRejectsSavedRepoMove() =
        checkPartialMigration("", "new", "github.com/old/new", savedOwner = null)
    @Test fun numericMigrationRejectsOwnerMoveInUrl() =
        checkPartialMigration("", "patches", "github.com/new/patches", savedRepo = null)
    @Test fun numericMigrationRejectsRepoMoveInUrl() =
        checkPartialMigration("old", "", "github.com/old/new", savedOwner = null)
    @Test fun numericMigrationAcceptsSavedOwnerAlias() =
        checkPartialMigration("", "PATCHES.git", "github.com/Old/Patches.git", accepted = true, savedRepo = null)
    @Test fun numericMigrationAcceptsSavedRepoAlias() =
        checkPartialMigration("old", "", "gitlab.com/old/patches.git", accepted = true, savedOwner = null)

    private fun checkPartialMigration(
        owner: String, repo: String, path: String, accepted: Boolean = false,
        savedOwner: String? = "old", savedRepo: String? = "patches"
    ) = runBlocking {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/v1/bundle/151"
        val legacy = requireNotNull(legacyDiscoveryEndpoint(endpoint))
        val saved = ExternalBundleMetadata(151, "https://example.org/selected.rvp", version = "v9",
            ownerName = savedOwner, repoName = savedRepo, apiHost = host, isPrerelease = true)
        val first = ExternalBundleSnapshot(apiHost = host, bundleId = 151, sourceUrl = "https://$path",
            ownerName = owner, repoName = repo, version = "v9", downloadUrl = saved.downloadUrl, isPrerelease = true)
        val corrected = first.copy(sourceUrl = "https://gitlab.com/old/patches", ownerName = "old", repoName = "patches")
        var calls = 0
        suspend fun migrate() = resolveNumericDiscoveryMigration(legacy, saved) {
            if (++calls == 1) first else corrected
        }
        if (!accepted) {
            assertEquals(null, migrate(), "Unexpected numeric migration for $owner/$repo at $path")
            assertEquals(1, calls)
        }
        val target = requireNotNull(migrate())
        assertEquals(if (accepted) first.sourceUrl else corrected.sourceUrl, target.sourceUrl)
        assertEquals(true, target.prerelease)
        assertEquals(if (accepted) 1 else 2, calls)
    }

    @Test fun numericMigrationRequiresOriginalCatalogWithoutSavedUrl() = runBlocking {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val legacy = requireNotNull(legacyDiscoveryEndpoint("https://$host/api/v1/bundle/151"))
        val mirror = "https://github.com/mirror/files/releases/download/v1/test.rvp"
        val publisher = "https://gitlab.com/example/patches"
        val snapshot = ExternalBundleSnapshot(apiHost = host, bundleId = 151, sourceUrl = publisher,
            downloadUrl = mirror, ownerName = "example", repoName = "patches", isPrerelease = true)
        for (owner in listOf(null, "example")) {
            val saved = ExternalBundleMetadata(151, mirror, version = "v1", ownerName = owner,
                repoName = owner?.let { "patches" }, apiHost = host)
            assertEquals(null, resolveNumericDiscoveryMigration(legacy, saved) { null })
            assertEquals(null, resolveNumericDiscoveryMigration(legacy, saved) { snapshot.copy(sourceUrl = "") })
            assertFailsWith<CancellationException> {
                resolveNumericDiscoveryMigration(legacy, saved) { throw CancellationException() }
            }
            val resolved = requireNotNull(resolveNumericDiscoveryMigration(legacy, saved) { snapshot })
            assertEquals(publisher, resolved.sourceUrl)
            assertEquals(null, resolved.prerelease)
            assertEquals(resolved, resolveNumericDiscoveryMigration(legacy, saved.copy(sourceUrl = publisher)) {
                error("A saved source must work offline")
            })
        }
    }

    @Test fun interruptedPreparationAllowsOldRefresh() = checkPreparedHistory()
    @Test fun interruptedPreparationAllowsOldTrim() = checkPreparedHistory(trim = true)
    @Test fun failedMetadataAllowsOldRestore() = checkPreparedHistory(restore = true)
    @Test fun publishedMetadataBlocksLateRefresh() = checkPreparedHistory(published = true)
    @Test fun publishedMetadataBlocksLateTrim() = checkPreparedHistory(published = true, trim = true)

    @Test fun refreshedExplicitPreparationAllowsOldRefresh() = checkPreparedHistory(explicit = true, refreshed = true)
    @Test fun refreshedExplicitPreparationAllowsOldTrim() = checkPreparedHistory(explicit = true, refreshed = true, trim = true)
    @Test fun refreshedExplicitPublicationBlocksOldTrim() =
        checkPreparedHistory(explicit = true, refreshed = true, published = true, trim = true)
    @Test fun interruptedExplicitPreparationAllowsOldRefresh() = checkPreparedHistory(explicit = true)
    @Test fun publishedExplicitMetadataBlocksLateRefresh() = checkPreparedHistory(explicit = true, published = true)

    @Test fun interruptedNamedV1AllowsOldRefresh() = checkPreparedHistory(named = "v1")
    @Test fun interruptedNamedV2AllowsOldTrim() = checkPreparedHistory(named = "v2", trim = true)
    @Test fun publishedNamedV1BlocksLateTrim() = checkPreparedHistory(named = "v1", published = true, trim = true)
    @Test fun publishedNamedV2BlocksLateRefresh() = checkPreparedHistory(named = "v2", published = true)

    private fun checkPreparedHistory(
        trim: Boolean = false, restore: Boolean = false, published: Boolean = false,
        explicit: Boolean = false, named: String? = null, refreshed: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = when {
            named == "v1" -> "https://$host/api/v1/bundle/example/patches/latest?prerelease=false"
            named == "v2" -> "https://$host/api/v2/bundle/example/patches/latest?channel=any"
            explicit -> "https://$host/api/v3/bundle?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=latest&channel=any"
            else -> "https://$host/api/v1/bundle/171"
        }
        val publisher = "https://github.com/example/patches"
        // A normal named refresh can already have saved a registry snapshot before migration.
        val saved = ExternalBundleMetadata(171, "https://example.org/test.rvp", version = "v2",
            ownerName = "example", repoName = "patches", sourceUrl = publisher,
            resolvedFromLookup = refreshed, apiHost = if (named != null || refreshed) ExternalBundlesEndpoints.REGISTRY_HOST else host)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint)), publisher))
        val key = source.changelogHistoryIdentity()
        val migrated = requireNotNull(source.migratedHistoryIdentity(target.endpoint, saved))
        val original = listOf(PatchBundleChangelogEntry("v2", "second")) + entries
        val store = BundleChangelogStore(directory)
        store.write(key, original)
        when {
            published -> assertTrue(source.hydrateDiscoveryMetadata(target, null, null, target.endpoint.takeUnless { explicit }))
            restore -> assertFailsWith<IllegalArgumentException> {
                // The wrong host fails writeMigration's validation after history preparation.
                source.hydrateDiscoveryMetadata(target, saved, null, target.endpoint)
            }
            else -> store.prepareDiscoveryMigration(source, target.endpoint, saved)
        }
        assertEquals(original, store.read(migrated))
        val disk = requireNotNull(ExternalBundleMetadataStore.read(directory))
        if (!published) assertEquals(saved, disk)
        val old = numericBundle(if (published) saved else disk, directory, endpoint).changelogHistoryIdentity()
        val updated = if (trim) original.take(1) else listOf(PatchBundleChangelogEntry("v3", "fresh"))
        val reopened = BundleChangelogStore(directory)
        if (restore) assertTrue(reopened.restore(old, updated, 10)) else reopened.write(old, updated)
        val expected = if (published) original else updated
        assertEquals(expected, BundleChangelogStore(directory).read(old))
        if (!published) {
            assertTrue(numericBundle(disk, directory, endpoint).hydrateDiscoveryMetadata(target, null, null, target.endpoint.takeUnless { explicit }))
        }
        assertEquals(expected, BundleChangelogStore(directory).read(migrated))
        val fresh = expected + PatchBundleChangelogEntry("v4", "new catalog")
        reopened.write(migrated, fresh)
        BundleChangelogStore(directory).write(old, emptyList())
        assertEquals(fresh, BundleChangelogStore(directory).read(migrated))
    }

    @Test fun pendingConflictRetriesFailedPublication() = checkPublicationFailure(172)
    @Test fun pendingMatchingRetriesFailedPublication() = checkPublicationFailure(173, matching = true)
    @Test fun legacyRefreshKeepsIdentityOnFailure() = checkPublicationFailure(174, refresh = true)

    private fun checkPublicationFailure(id: Int, matching: Boolean = false, refresh: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val host = if (refresh) ExternalBundlesEndpoints.STABLE_HOST else ExternalBundlesEndpoints.REGISTRY_HOST
        val endpoint = "https://$host/api/v1/bundle/$id"
        val target = "https://gitlab.com/example/patches"
        val selected = ExternalBundleMetadata(id, "https://example.org/selected.rvp", version = "v9",
            sourceUrl = if (matching) target else null, ownerName = if (matching) "example" else "other",
            apiHost = host, pendingDiscoveryEndpoint = endpoint.takeUnless { refresh })
        ExternalBundleMetadataStore.write(directory, selected)
        val source = numericBundle(selected, directory, endpoint)
        val original = source.changelogHistoryIdentity()
        val file = directory.resolve("external_bundle.json")
        val backup = directory.resolve("original.json")
        val calls = AtomicInteger()
        withRegistry(reply = {
            calls.incrementAndGet()
            lookup(id, "example", "patches").replace("github.com", "gitlab.com")
        }) {
            suspend fun resolve() {
                if (refresh) source.fetchLatestReleaseInfo(refresh = true) else source.resolveNumericForge()
            }
            check(file.renameTo(backup) && file.mkdir())
            try {
                assertFailsWith<IOException> { resolve() }
                assertTrue(calls.get() > 0)
            } finally {
                check(file.delete() && backup.renameTo(file))
            }
            assertEquals(selected, ExternalBundleMetadataStore.read(directory))
            val afterFailure = source.changelogHistoryIdentity()
            resolve()
            val disk = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(target, disk.sourceUrl)
            assertEquals("patches", disk.repoName)
            assertEquals(if (matching) "v9" else "v1", disk.version)
            assertEquals(selected.pendingDiscoveryEndpoint, disk.pendingDiscoveryEndpoint)
            assertEquals(original, afterFailure)
            val offline = numericBundle(disk, directory, endpoint)
            assertEquals(source.changelogHistoryIdentity(), offline.changelogHistoryIdentity())
            assertTrue(!offline.mayResolveHistoryIdentity())
        }
    }


    @Test fun failedHistoryPublicationKeepsOriginalIdentity() = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/v1/bundle/151"
        val github = "https://github.com/example/patches"
        val saved = ExternalBundleMetadata(151, "https://example.org/test.rvp", version = "v2",
            ownerName = "example", repoName = "patches", sourceUrl = github, apiHost = host)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val key = source.changelogHistoryIdentity()
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint)), github))
        BundleChangelogStore(directory).write(key, entries)
        var publications = 0
        val broken = BundleChangelogStore(directory) { _, _, _ -> publications++ }
        assertFailsWith<IllegalStateException> {
            broken.prepareDiscoveryMigration(source, target.endpoint, saved)
        }
        assertEquals(1, publications)
        assertEquals(entries, BundleChangelogStore(directory).read(key))
        assertEquals(saved, ExternalBundleMetadataStore.read(directory))
    }

    @Test fun numericMigrationKeepsSkippedReleaseOffline() = checkLegacyMigration()
    @Test fun namedMigrationKeepsSkippedReleaseOffline() = checkLegacyMigration(named = true)
    @Test fun numericMigrationRejectsStalePath() = checkLegacyMigration(stale = true)
    @Test fun numericMigrationRejectsOtherChannel() = checkLegacyMigration(suffix = "|prerelease=false")
    @Test fun numericMigrationRejectsCredentialHistory() = checkLegacyMigration(suffix = "|prerelease=true|credential=other")
    @Test fun numericMigrationRejectsForeignForge() = checkLegacyMigration(suffix = "|prerelease=true|forge=gitlab.com")

    @Test fun numericMigrationKeepsScopedGitLabHistory() = checkLegacyMigration(gitLab = true)
    @Test fun numericMigrationRejectsUnscopedGitLabHistory() =
        checkLegacyMigration(gitLab = true, suffix = "|prerelease=true")
    @Test fun numericMigrationRejectsOtherGitLabChannel() =
        checkLegacyMigration(gitLab = true, suffix = "|prerelease=false|forge=gitlab.com")
    @Test fun numericMigrationRejectsStaleGitLabPath() = checkLegacyMigration(gitLab = true, stale = true)

    @Test fun explicitMigrationKeepsSkippedReleaseWithoutSidecarUrl() = checkLegacyMigration(explicit = true, savedUrl = null)
    @Test fun explicitMigrationKeepsSkippedReleaseWithBlankUrl() = checkLegacyMigration(explicit = true, savedUrl = "  ")
    @Test fun explicitMigrationRejectsForeignSidecar() =
        checkLegacyMigration(explicit = true, savedUrl = "https://gitlab.com/Example/Patches", conflict = true)
    @Test fun explicitMigrationRejectsOtherChannel() =
        checkLegacyMigration(explicit = true, savedUrl = null, suffix = "|prerelease=false")
    @Test fun explicitGitLabMigrationKeepsScopedHistoryWithoutUrl() =
        checkLegacyMigration(explicit = true, gitLab = true, savedUrl = null)
    @Test fun explicitGitLabMigrationKeepsScopedHistoryWithBlankUrl() =
        checkLegacyMigration(explicit = true, gitLab = true, savedUrl = "  ")
    @Test fun explicitGitLabMigrationRejectsUnscopedHistory() =
        checkLegacyMigration(explicit = true, gitLab = true, savedUrl = null, suffix = "|prerelease=true")
    @Test fun explicitGitLabMigrationRejectsUnknownForge() =
        checkLegacyMigration(explicit = true, gitLab = true, savedUrl = null, suffix = "|prerelease=true|forge=unknown")
    @Test fun explicitGitLabMigrationRejectsOtherChannel() =
        checkLegacyMigration(explicit = true, gitLab = true, savedUrl = " ", suffix = "|prerelease=false|forge=gitlab.com")
    @Test fun explicitGitLabMigrationRejectsForeignSidecar() =
        checkLegacyMigration(explicit = true, gitLab = true, savedUrl = "https://github.com/Example/Patches", conflict = true)
    @Test fun numericMigrationRejectsUnknownForge() = checkLegacyMigration(savedUrl = null, conflict = true)

    @Test fun explicitGitLabStableWithoutSavedChannel() =
        checkLegacyMigration(explicit = true, gitLab = true, stable = true, savedChannel = null)
    @Test fun explicitGitLabPrereleaseWithoutSavedChannel() =
        checkLegacyMigration(explicit = true, gitLab = true, savedUrl = null, savedChannel = null)
    @Test fun explicitGitLabStableRejectsDifferentSavedChannel() =
        checkLegacyMigration(explicit = true, gitLab = true, stable = true, savedChannel = true)
    @Test fun explicitGitLabStableRejectsDifferentHistoryChannel() =
        checkLegacyMigration(explicit = true, gitLab = true, stable = true, savedChannel = null,
            suffix = "|prerelease=true|forge=gitlab.com")
    @Test fun explicitGitLabStableRequiresScopedHistory() =
        checkLegacyMigration(explicit = true, gitLab = true, stable = true, savedChannel = null,
            suffix = "|prerelease=false")

    private fun checkLegacyMigration(
        named: Boolean = false, stale: Boolean = false, suffix: String? = null, gitLab: Boolean = false,
        explicit: Boolean = false, savedUrl: String? = if (gitLab) "https://gitlab.com/Example/Patches.git"
            else "https://github.com/Example/Patches.git", conflict: Boolean = false,
        stable: Boolean = false, savedChannel: Boolean? = !stable
    ) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val forge = if (gitLab) "gitlab.com" else "github.com"
        val channel = if (stable) "stable" else "prerelease"
        val endpoint = when {
            explicit -> "https://$host/api/v3/bundle?source_url=https%3A%2F%2F$forge%2FExample%2FPatches&version=latest&channel=$channel"
            named -> "https://$host/api/v2/bundle/Example/Patches/latest?channel=$channel"
            else -> "https://$host/bundles/id?id=151"
        }
        val publisher = "https://$forge/Example/Patches.git"
        val saved = ExternalBundleMetadata(151, "https://github.com/mirror/files/releases/download/v2/test.rvp",
            version = "v2", ownerName = if (stale) "other" else "Example", repoName = "Patches",
            isPrerelease = savedChannel, sourceUrl = savedUrl, apiHost = host)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val legacy = requireNotNull(legacyDiscoveryEndpoint(endpoint))
        val target = requireNotNull(discoveryRegistryMigration(legacy, publisher, isPrerelease = true))
        val scope = if (gitLab) "|forge=gitlab.com" else ""
        val key = "$endpoint|history|owner=Example|repo=Patches" + (suffix ?: "|prerelease=${!stable}$scope")
        val history = BundleChangelogStore(directory)
        history.write(key, entries)
        assertEquals(entries, history.read(key))
        val original = if (stale || conflict || suffix != null) emptyList() else entries
        assertEquals(original, history.read(source.changelogHistoryIdentity()))
        if (explicit && conflict) {
            assertTrue(!source.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            val selected = saved.copy(bundleId = 152, sourceUrl = target.sourceUrl,
                apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, downloadUrl = "https://example.org/152.rvp")
            assertTrue(source.hydrateDiscoveryMetadata(target, selected, null, target.endpoint))
        } else assertTrue(source.hydrateDiscoveryMetadata(target, null, null, target.endpoint.takeUnless { explicit }))
        suspend fun reopen(): String {
            val updated = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(NumericDiscoveryMigration(source.uid, endpoint, target.endpoint), updated.numericMigration)
            return ExternalGraphqlPatchBundle("Test", source.uid, null, null, null, null, null, directory,
                target.endpoint, false, true, null, true, updated).changelogHistoryIdentity()
        }
        val expected = if (savedChannel != null && savedChannel != target.prerelease) emptyList() else original
        val migrated = reopen()
        val prior = BundleChangelogStore(directory).read(migrated)
        assertEquals(expected, prior, "Offline after migration")
        val next = PatchBundleChangelogEntry("v3", "fresh")
        history.write(migrated, mergePatchBundleChangelogs(prior, listOf(next), 10))
        assertEquals((expected + next).toSet(), BundleChangelogStore(directory).read(reopen()).toSet())
    }

    @Test fun hydrationRejectsOldForge() = checkHydration()
    @Test fun iconFallbackRejectsOldForge() = checkHydration(fallback = true)
    @Test fun hydrationChecksLatestDiskSource() = checkHydration(staleReader = true)
    @Test fun markerFailureBlocksHydration() = checkHydration(blockMarker = true)
    @Test fun hydrationPreservesGitHubAlias() = checkHydration(alias = true)
    @Test fun iconFallbackPreservesGitHubAlias() = checkHydration(fallback = true, alias = true)

    private fun checkHydration(
        fallback: Boolean = false, alias: Boolean = false, staleReader: Boolean = false, blockMarker: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val github = "https://github.com/example/patches"
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v3/bundle" +
            "?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=latest&channel=any"
        val saved = if (alias) "http://github.com/Example/Patches.git/" else "https://gitlab.com/example/patches"
        val old = ExternalBundleMetadata(42, "https://example.org/old.rvp", version = "v1",
            sourceUrl = saved, apiHost = ExternalBundlesEndpoints.REGISTRY_HOST)
        ExternalBundleMetadataStore.write(directory, old)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
        val source = if (staleReader) numericBundle(old.copy(sourceUrl = github), directory, endpoint) else reopen()
        source.patchesJarFile.writeText("installed")
        val legacy = "$endpoint|history|owner=example|repo=patches|prerelease=null"
        val history = BundleChangelogStore(directory)
        history.write(legacy, entries)
        assertEquals(entries, history.read(legacy))
        val expected = if (alias) entries else emptyList()
        val initial = reopen().changelogHistoryIdentity()
        assertEquals(expected, history.read(initial))
        val selected = requireNotNull(registryBundleIconSource(endpoint, saved))
        assertEquals(github, selected.sourceUrl)
        val resolved = DiscoveryRegistryMigration(endpoint, selected.sourceUrl, selected.prerelease)
        val snapshot = ExternalBundleSnapshot(apiHost = ExternalBundlesEndpoints.REGISTRY_HOST,
            sourceUrl = github, bundleId = 43, version = "v2", downloadUrl = "https://example.org/new.rvp",
            iconUrl = "https://example.org/icon.png")
        suspend fun publish() = source.hydrateDiscoveryMetadata(
            resolved, if (fallback) null else snapshot.toExternalBundleMetadata(resolved.prerelease),
            if (fallback) snapshot else null, migrationEndpoint = null
        )
        if (blockMarker) {
            assertTrue(directory.resolve("changelog_history_verified_path").mkdir())
            assertTrue(runCatching { publish() }.isFailure, "Published without a durable history marker")
            assertEquals(old, ExternalBundleMetadataStore.read(directory))
            return@runBlocking
        }
        assertTrue(publish())
        val updated = requireNotNull(ExternalBundleMetadataStore.read(directory))
        assertEquals(github, updated.sourceUrl)
        assertEquals(snapshot.iconUrl, updated.iconUrl)
        assertEquals(if (fallback) old.downloadUrl else snapshot.downloadUrl, updated.downloadUrl)
        assertEquals(if (fallback) 0 else snapshot.bundleId, updated.bundleId)
        val cold = reopen().changelogHistoryIdentity()
        assertEquals(expected, BundleChangelogStore(directory).read(cold), "Cold hydration history")
        assertEquals(initial, cold)
        assertEquals(expected, history.read(source.changelogHistoryIdentity()))
    }

    @Test fun namedV1DropsOldGitLabMirrorHistory() = checkNamedUpgrade(85, "v1", "gitlab.com")
    @Test fun namedV1DropsOldGitHubMirrorHistory() = checkNamedUpgrade(86, "v1", "github.com")
    @Test fun namedV2DropsOldGitLabMirrorHistory() = checkNamedUpgrade(87, "v2", "gitlab.com")
    @Test fun namedV2DropsOldGitHubMirrorHistory() = checkNamedUpgrade(88, "v2", "github.com")

    @Test fun explicitV3DropsOldMirrorHistory() = checkNamedUpgrade(90, "v3", "github.com")
    @Test fun explicitV3DropsOldSamePathGitLabHistory() = checkNamedUpgrade(91, "v3", "gitlab.com", "example/patches")

    @Test fun latestFirstNamedRejectsMirror() = checkNamedUpgrade(100, "v1", "github.com", latestFirst = true)
    @Test fun latestFirstExplicitRejectsOtherForge() =
        checkNamedUpgrade(101, "v3", "gitlab.com", "example/patches", latestFirst = true)
    @Test fun latestFirstChecksDiskBeforeRepair() =
        checkNamedUpgrade(103, "v3", "gitlab.com", "example/patches", latestFirst = true, staleReader = true)
    @Test fun latestFirstMatchingKeepsSkippedRelease() =
        checkNamedUpgrade(102, "v3", "github.com", "example/patches", latestFirst = true)

    private fun checkNamedUpgrade(
        id: Int, apiVersion: String, host: String, path: String = "mirror/files",
        latestFirst: Boolean = false, staleReader: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val base = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/$apiVersion/bundle"
        val endpoint = if (apiVersion == "v3") {
            "$base?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=latest&channel=any"
        } else "$base/example/patches/latest"
        val legacy = "$endpoint|history|owner=example|repo=patches|prerelease=null"
        val mirror = "https://$host/$path"
        val metadata = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v3",
            sourceUrl = mirror, resolvedFromLookup = latestFirst)
        ExternalBundleMetadataStore.write(directory, metadata)
        fun reopen() = ExternalGraphqlPatchBundle(
            "Test", 731000 + id, null, null, null, null, null, directory, endpoint,
            false, true, null, true, requireNotNull(ExternalBundleMetadataStore.read(directory))
        )
        val foreign = listOf(PatchBundleChangelogEntry("v1", "mirror notes", pageUrl = mirror))
        BundleChangelogStore(directory).write(legacy, foreign)
        assertEquals(foreign, BundleChangelogStore(directory).read(legacy))
        val source = if (staleReader) {
            numericBundle(metadata.copy(sourceUrl = "https://github.com/example/patches"), directory, endpoint)
        } else reopen()
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            requests += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val reply = lookup(id, "example", "patches").replace("v1", "v2")
            if ("RegistrySourceBundles" in requests.last()) {
                reply.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
            } else reply
        }) {
            val github = "https://github.com/example/patches"
            if (latestFirst) {
                assertEquals("registry notes", source.fetchLatestReleaseInfo(refresh = true).description)
                assertEquals(github, ExternalBundleMetadataStore.read(directory)?.sourceUrl)
                assertEquals(1, requests.size)
                val live = BundleChangelogStore(directory).read(source.changelogHistoryIdentity())
                val cold = BundleChangelogStore(directory).read(reopen().changelogHistoryIdentity())
                if (mirror == github) {
                    assertEquals(foreign, live)
                    assertEquals(foreign, cold)
                    return@withRegistry
                }
                assertTrue(live.isEmpty() && cold.isEmpty(), "Reopened foreign release after latest lookup")
                requests.clear()
            }
            val key = source.changelogHistoryIdentity()
            val cached = BundleChangelogStore(directory).read(key)
            val fresh = source.fetchHistoricalChangelogEntries()
            assertTrue(requests.any { it.contains("$github.git") } && requests.none { it.contains(mirror) })
            assertEquals("registry notes", fresh.single().description)
            assertEquals("$github/releases/tag/v2", fresh.single().pageUrl)
            BundleChangelogStore(directory).write(key, mergePatchBundleChangelogs(cached, fresh, 20))
            val reloaded = BundleChangelogStore(directory).read(reopen().changelogHistoryIdentity())
            assertEquals(fresh, reloaded, "Foreign skipped release survived refresh")
            assertTrue(cached.isEmpty(), "Foreign skipped release reopened before refresh")
        }
    }

    @Test fun namedHistoryKeepsMatchingAndUnspecifiedSources() = runBlocking {
        val directory = temporary.newFolder()
        val github = "https://github.com/example/patches"
        for (apiVersion in listOf("v1", "v2")) {
            val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/$apiVersion/bundle/example/patches/latest"
            val legacy = "$endpoint|history|owner=example|repo=patches|prerelease=null"
            for (saved in listOf(null, " ", github, "$github.git/", "https://gitlab.com/example/patches.git/")) {
                val key = if (saved?.contains("gitlab.com") == true) "$legacy|forge=gitlab.com" else legacy
                BundleChangelogStore(directory).write(key, entries)
                ExternalBundleMetadataStore.write(directory, ExternalBundleMetadata(
                    89, "https://example.org/89.rvp", version = "v3", sourceUrl = saved
                ))
                val source = ExternalGraphqlPatchBundle(
                    "Test", 731089, null, null, null, null, null, directory, endpoint,
                    false, true, null, true, requireNotNull(ExternalBundleMetadataStore.read(directory))
                )
                val store = BundleChangelogStore(directory)
                if (apiVersion == "v1") {
                    // The old unselected stream could include previews. Only reuse stable notes.
                    assertTrue(store.read(source.changelogHistoryIdentity()).isEmpty(), "$apiVersion $saved")
                    store.write(key.replace("prerelease=null", "prerelease=false"), entries)
                }
                assertEquals(entries, store.read(source.changelogHistoryIdentity()), "$apiVersion $saved")
            }
        }
    }

    @Test fun namedV1RejectsSamePairOnGitLab() = checkNamedHistory(73, "v1", null)
    @Test fun namedV2RejectsSamePairOnGitLab() = checkNamedHistory(74, "v2", " ")
    @Test fun namedSourceKeepsMatchingGitLabMetadata() = checkNamedHistory(75, "v2", "https://gitlab.com/example/patches.git")
    @Test fun namedSourceIgnoresUnrelatedMetadata() = checkNamedHistory(76, "v1", "https://gitlab.com/mirror/files")

    private fun checkNamedHistory(id: Int, apiVersion: String, saved: String?) = runBlocking {
        val source = ExternalGraphqlPatchBundle(
            "Test", 731000 + id, null, null, null, null, null, temporary.newFolder(),
            "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/$apiVersion/bundle/example/patches/latest",
            false, true, null, true, ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v1", sourceUrl = saved)
        )
        val github = "https://github.com/example/patches"
        val gitlab = "https://gitlab.com/example/patches"
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            requests += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            lookup(id, "example", "patches").replace(github, gitlab)
        }) {
            val history = runCatching { source.fetchHistoricalChangelogEntries() }
            if (saved == "$gitlab.git") {
                assertEquals(gitlab, history.getOrThrow().single().pageUrl)
                assertEquals(0, githubLookups.get())
                assertTrue(requests[1].contains(gitlab))
            } else {
                assertTrue(history.isFailure, "Accepted GitLab notes for a GitHub source")
                assertEquals(github, source.discoveryChangelogRepository())
                assertEquals(1, githubLookups.get())
                assertTrue(requests[1].contains("$github.git"))
                assertTrue(!requests[1].contains("gitlab.com"))
            }
        }
    }

    @Test fun invalidGitAliasesCannotRedirectTheProvider() {
        for (repo in listOf(".git", "..git", "...git", "patches.git.git", "nested/patches.git")) {
            val bundle = numericBundle(ExternalBundleMetadata(77, "https://example.org/77.rvp", version = "v1",
                ownerName = "example", repoName = repo, sourceUrl = "https://github.com/example/$repo"))
            assertEquals(null, bundle.discoveryChangelogRepository(), repo)
        }
    }

    @Test fun explicitSourceKeepsHistoryWhenIdFails() = checkKnownForge(70, named = false)
    @Test fun namedLegacyEndpointKeepsGitHubWhenIdFails() = checkKnownForge(71, named = true)

    private fun checkKnownForge(id: Int, named: Boolean) = runBlocking {
        val url = if (named) "https://github.com/example/patches" else "https://gitlab.com/example/patches"
        val metadata = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v1",
            ownerName = "example", repoName = "patches", sourceUrl = url.takeUnless { named })
        val source = if (named) ExternalGraphqlPatchBundle(
            "Test", 731000 + id, null, null, null, null, null, temporary.newFolder(),
            "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/example/patches",
            false, true, null, true, metadata
        ) else numericBundle(metadata)
        val requests = AtomicInteger()
        withRegistry(reply = {
            if (requests.incrementAndGet() == 1) """{"data":{"catalog_generation":1,"bundle":[]}}"""
            else lookup(id, "example", "patches").replace("https://github.com/example/patches", url)
        }) {
            assertEquals("v1", source.fetchLatestChangelog().asset.version)
            assertEquals(0, requests.get())
            val row = source.fetchHistoricalChangelogEntries().single()
            assertEquals(if (named) "$url/releases/tag/v1" else url, row.pageUrl)
            assertEquals(if (named) 2 else 0, githubLookups.get())
        }
    }

    @Test fun missingForgeLatestRetriesById() = checkFailedForge(66, latest = true)
    @Test fun missingForgeHistoryRetriesById() = checkFailedForge(67, latest = false)

    private fun checkFailedForge(id: Int, latest: Boolean) = runBlocking {
        val directory = temporary.newFolder()
        val metadata = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v1",
            ownerName = "example", repoName = "patches", description = "selected")
        val source = numericBundle(metadata, directory)
        val gitlab = "https://gitlab.com/example/patches"
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests += Json.parseToJsonElement(body).jsonObject.getValue("variables").toString()
            if (requests.size == 1) """{"data":{"catalog_generation":1,"bundle":[]}}"""
            else lookup(id, "example", "patches").replace("github.com", "gitlab.com")
        }) {
            val initial = source.changelogHistoryIdentity()
            val failed = runCatching {
                if (latest) source.fetchLatestChangelog() else source.fetchHistoricalChangelogEntries()
            }
            assertEquals(0, githubLookups.get(), "Unresolved forge reached GitHub")
            assertEquals(1, requests.size, "Unresolved forge reached history")
            assertTrue(failed.exceptionOrNull() is APIFailure)
            assertEquals(initial, source.changelogHistoryIdentity())
            if (latest) assertEquals("selected", source.fetchLatestChangelog().asset.description)
            assertEquals(gitlab, source.fetchHistoricalChangelogEntries().single().pageUrl)
            assertEquals(requests.first(), requests[1])
            assertTrue(requests[2].contains(gitlab))
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(gitlab, saved.sourceUrl)
            assertEquals(source.changelogHistoryIdentity(), numericBundle(saved, directory).changelogHistoryIdentity())
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun conflictingPendingHistoryRetryUsesResolvedRelease() = checkPendingLookup(92)
    @Test fun conflictingPendingHistoryRestartUsesResolvedRelease() = checkPendingLookup(93, reopen = true)
    @Test fun conflictingPendingGenericUsesResolvedRelease() = checkPendingLookup(94, latestFirst = true)
    @Test fun conflictingPendingOwnerUsesResolvedRelease() = checkPendingLookup(95, owner = "other", host = "gitlab.com")
    @Test fun conflictingPendingPathUsesResolvedRelease() = checkPendingLookup(97, host = "gitlab.com", repo = "other")
    @Test fun conflictingPendingWithoutForgeUsesResolvedRelease() = checkPendingLookup(98, owner = "other", host = null)
    @Test fun matchingPendingHistoryKeepsSelectedRelease() = checkPendingLookup(96, host = "gitlab.com")

    @Test fun pendingCloneAliasKeepsSelectedHistory() =
        checkPendingLookup(117, host = "gitlab.com", repo = "patches.git", missingOwner = true)
    @Test fun pendingCloneAliasKeepsSelectedGeneric() =
        checkPendingLookup(118, latestFirst = true, host = "gitlab.com", repo = "patches.git", missingOwner = true)
    @Test fun pendingCloneAliasKeepsSelectedAfterRestart() =
        checkPendingLookup(119, reopen = true, host = "gitlab.com", repo = "patches.git", missingOwner = true)
    @Test fun repeatedCloneSuffixCannotKeepForeignSelection() =
        checkPendingLookup(120, host = "gitlab.com", repo = "patches.git.git", missingOwner = true)

    @Test fun supersededSummaryKeepsItsPublisher() = checkPublisherHandoff(241)
    @Test fun supersededSummaryIsNotDisplayed() = checkPublisherHandoff(242, display = true)
    @Test fun samePublisherKeepsOriginalEvidence() = checkPublisherHandoff(243, same = true)
    @Test fun supersededSummaryKeepsProvisionalStatus() = checkPublisherHandoff(244, same = true, provisional = true)

    private fun checkPublisherHandoff(
        id: Int, display: Boolean = false, same: Boolean = false, provisional: Boolean = false
    ) = runBlocking {
        val github = "https://github.com/example/patches"
        val target = if (same) github else "https://gitlab.com/example/patches"
        val directory = temporary.newFolder()
        val metadata = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v1",
            ownerName = "example", repoName = "patches", sourceUrl = github, description = "original notes",
            resolvedFromLookup = !provisional)
        ExternalBundleMetadataStore.write(directory, metadata)
        val source = numericBundle(metadata, directory)
        val original = source.changelogOrigin()
        val requests = AtomicInteger()
        // Stop the first caller after IO publishes metadata but before it receives the asset.
        val queued = CompletableDeferred<Runnable>()
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (!queued.complete(block)) block.run()
            }
        }
        withRegistry(reply = {
            val first = requests.incrementAndGet() == 1 && !provisional
            lookup(id, "example", "patches").replace(github, if (first) github else target)
                .replace("registry notes", if (first) "original notes" else "replacement notes")
        }) {
            val pending = async(dispatcher, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                if (display) source.fetchLatestChangelog() else source.fetchLatestChangelogAsset()
            }
            val resume = withTimeout(10_000) { queued.await() }
            val replacement = try {
                assertEquals(if (provisional) 0 else 1, requests.get())
                assertEquals("original notes", ExternalBundleMetadataStore.read(directory)?.description)
                source.fetchLatestReleaseInfo(refresh = true)
            } finally {
                resume.run()
            }
            val result = pending.await()
            val current = source.changelogOrigin()
            assertEquals(if (same) "github.com" else "gitlab.com", current.forge)
            assertEquals(current, numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory).changelogOrigin())
            assertSame(replacement, source.fetchLatestChangelogAsset().asset)
            assertEquals(if (provisional) 1 else 2, requests.get())
            assertEquals(if (display) "replacement notes" else "original notes", result.asset.description)
            assertEquals(if (display) current else original, result.discoveryOrigin)
            assertEquals(provisional, result.provisional)
            assertEquals(display || same, result.matchesSource(source))
        }
    }

    @Test fun resolvedLatestRetainsOriginAfterForcedRefresh() = runBlocking {
        val id = 223
        val github = "https://github.com/example/patches"
        val gitlab = "https://gitlab.com/example/patches"
        val directory = temporary.newFolder()
        val metadata = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v1",
            ownerName = "example", repoName = "patches", sourceUrl = github, resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, metadata)
        val source = numericBundle(metadata, directory)
        val switched = CompletableDeferred<Unit>()
        withRegistry(reply = {
            lookup(id, "example", "patches").replace(github, if (switched.isCompleted) gitlab else github)
        }) {
            val latest = source.fetchLatestChangelog()
            val origin = source.changelogOrigin()
            assertEquals("github.com", origin.forge)
            assertEquals(1, githubLookups.get())
            switched.complete(Unit)
            assertTrue(!latest.provisional && !latest.hasReleaseBody)
            val warm = source.fetchLatestChangelogAsset()
            source.fetchLatestReleaseInfo(refresh = true)
            val reopened = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory)
            assertEquals("gitlab.com", reopened.changelogOrigin().forge)
            assertEquals(origin, latest.discoveryOrigin)
            assertEquals(origin, warm.discoveryOrigin)
            assertTrue(!origin.matches(reopened.changelogOrigin()))
        }
    }

    @Test fun lateGitHubHistoryCannotFollowForcedRefresh() = checkRefreshRace(211)
    @Test fun lateProvisionalHistoryCannotFollowForcedRefresh() = checkRefreshRace(212, provisional = true)
    @Test fun historyBeforeForcedRefreshKeepsItsOriginalKey() = checkRefreshRace(213, historyFirst = true)
    @Test fun provisionalHistoryBeforeRefreshUsesResolvedKey() =
        checkRefreshRace(214, provisional = true, historyFirst = true)

    private fun checkRefreshRace(id: Int, provisional: Boolean = false, historyFirst: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val github = "https://github.com/example/patches"
        val gitlab = "https://gitlab.com/example/patches"
        val resolved = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v9",
            ownerName = "example", repoName = "patches", sourceUrl = github)
        val initial = if (provisional) resolved.copy(ownerName = null, repoName = null, sourceUrl = null) else resolved
        ExternalBundleMetadataStore.write(directory, initial)
        val source = numericBundle(initial, directory)
        val oldKey = numericBundle(resolved, directory).changelogHistoryIdentity()
        val store = BundleChangelogStore(directory)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val switched = CompletableDeferred<Unit>()
        // Catalog reads share a mutex. Suspend the GitHub backfill after the registry
        // rows arrive so the same bundle can publish a forced refresh in the meantime.
        withRegistry(reply = {
            val reply = lookup(id, "example", "patches")
            if (switched.isCompleted) reply.replace(github, gitlab).replace("registry notes", "GitLab history")
            else reply.replace("registry notes", "GitHub history")
        }, beforeGitHub = {
            started.complete(Unit)
            check(release.await(15, TimeUnit.SECONDS))
        }) {
            val pending = async(Dispatchers.IO) { source.fetchHistoricalChangelogEntries(21) }
            try {
                withTimeout(8000) { started.await() }
                assertEquals(oldKey, source.changelogHistoryIdentity())
                if (historyFirst) {
                    release.countDown()
                    val rows = pending.await()
                    assertEquals("GitHub history", rows.single().description)
                    store.write(oldKey, rows)
                }
                switched.complete(Unit)
                source.fetchLatestReleaseInfo(refresh = true)
                val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
                assertEquals(gitlab, saved.sourceUrl)
                val key = source.changelogHistoryIdentity()
                assertTrue(key != oldKey)
                release.countDown()
                if (!historyFirst) assertTrue(pending.await().none { it.description == "GitHub history" }, "stale display")
                val reopened = numericBundle(saved, directory)
                assertEquals(key, reopened.changelogHistoryIdentity())
                assertTrue(BundleChangelogStore(directory).read(key).none { it.description == "GitHub history" })
                val rows = reopened.fetchHistoricalChangelogEntries(21)
                assertEquals("GitLab history", rows.single().description)
                assertEquals(rows, source.fetchHistoricalChangelogEntries(21))
                assertEquals(1, githubLookups.get())
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun forcedRefreshRejectsPartialOwnerMove() = checkForcedPartial(215, "new", "", "github.com/new/patches")
    @Test fun forcedRefreshRejectsPartialRepoMove() = checkForcedPartial(216, "", "new", "github.com/old/new")
    @Test fun forcedRefreshRejectsConflictingUrl() = checkForcedPartial(217, "old", "", "github.com/new/patches")
    @Test fun forcedRefreshRejectsConflictingName() = checkForcedPartial(218, "new", "", "github.com/old/patches")
    @Test fun forcedRefreshKeepsGitHubAlias() = checkForcedPartial(219, "OLD", "", "github.com/Old/Patches.git", true)
    @Test fun forcedRefreshKeepsGitLabAlias() = checkForcedPartial(220, "", "patches.git", "gitlab.com/old/patches", true)
    @Test fun forcedRefreshRejectsGitLabCaseChange() = checkForcedPartial(221, "OLD", "", "gitlab.com/old/patches")
    @Test fun legacyRefreshRejectsPartialMove() = checkForcedPartial(222, "new", "", "github.com/new/patches", legacy = true)

    @Test fun forcedRefreshRejectsSavedOwnerMove() =
        checkForcedPartial(251, "new", "", "github.com/new/patches", savedRepo = null)
    @Test fun forcedRefreshRejectsSavedRepoMove() =
        checkForcedPartial(252, "", "new", "github.com/old/new", savedOwner = null)
    @Test fun forcedRefreshRejectsOwnerMoveInUrl() =
        checkForcedPartial(253, "", "patches", "github.com/new/patches", savedRepo = null)
    @Test fun forcedRefreshRejectsRepoMoveInUrl() =
        checkForcedPartial(254, "old", "", "github.com/old/new", savedOwner = null)
    @Test fun forcedRefreshKeepsSavedOwnerAlias() =
        checkForcedPartial(255, "", "PATCHES.git", "github.com/Old/Patches.git", accepted = true, savedRepo = null)
    @Test fun forcedRefreshKeepsSavedRepoAlias() =
        checkForcedPartial(256, "old", "", "gitlab.com/old/patches.git", accepted = true, savedOwner = null)

    @Test fun forcedOwnerOnlyRejectsChangedRepoPath() =
        checkForcedPartial(324, "example", "", "github.com/example/new", savedOwner = "example", savedRepo = null,
            savedUrl = "https://github.com/example/old")
    @Test fun forcedRepoOnlyRejectsChangedOwnerPath() =
        checkForcedPartial(325, "", "patches", "gitlab.com/new/patches", savedOwner = null,
            savedUrl = "https://gitlab.com/old/patches")
    @Test fun forcedUrlOnlyRejectsChangedRepoPath() =
        checkForcedPartial(326, "example", "", "github.com/example/new", savedOwner = null, savedRepo = null,
            savedUrl = "https://github.com/example/old")
    @Test fun forcedOwnerOnlyKeepsPathAlias() =
        checkForcedPartial(327, "EXAMPLE", "", "github.com/example/old", accepted = true, savedOwner = "example",
            savedRepo = null, savedUrl = "https://github.com/Example/Old.git")
    @Test fun forcedCompleteRenameReplacesPartialPath() =
        checkForcedPartial(328, "example", "new", "github.com/example/new", accepted = true, savedOwner = "example",
            savedRepo = null, savedUrl = "https://github.com/example/old")

    private fun checkForcedPartial(
        id: Int, owner: String, repo: String, path: String, accepted: Boolean = false, legacy: Boolean = false,
        savedOwner: String? = "old", savedRepo: String? = "patches", savedUrl: String? = null
    ) = runBlocking {
        val directory = temporary.newFolder()
        val host = if (legacy) ExternalBundlesEndpoints.STABLE_HOST else ExternalBundlesEndpoints.REGISTRY_HOST
        val endpoint = "https://$host/api/v1/bundle/$id"
        val selected = ExternalBundleMetadata(id, "https://example.org/selected.rvp", version = "v9",
            ownerName = savedOwner, repoName = savedRepo, sourceUrl = savedUrl)
        ExternalBundleMetadataStore.write(directory, selected)
        val source = numericBundle(selected, directory, endpoint)
        val key = source.changelogHistoryIdentity()
        val calls = AtomicInteger()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val reply = if (calls.incrementAndGet() == 1) lookup(id, owner, repo).replace("github.com/example/patches", path)
            else lookup(id, "old", "patches").replace("github.com/example/patches", "gitlab.com/old/patches")
            if ("RegistrySourceBundles" in body) {
                reply.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
            } else reply
        }) {
            if (!accepted) {
                assertFailsWith<IOException> { source.fetchLatestReleaseInfo(refresh = true) }
                assertEquals(selected, ExternalBundleMetadataStore.read(directory))
                assertEquals(key, source.changelogHistoryIdentity())
                assertEquals(1, calls.get())
                if (legacy) return@withRegistry
            }
            assertEquals("v1", source.fetchLatestReleaseInfo(refresh = true).version)
            assertEquals(if (accepted) 1 else 2, calls.get())
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(if (accepted) "https://$path" else "https://gitlab.com/old/patches", saved.sourceUrl)
            val complete = owner.isNotBlank() && repo.isNotBlank()
            assertEquals(if (!accepted) "old" else if (!complete) savedOwner else owner, saved.ownerName)
            assertEquals(if (!accepted) "patches" else if (!complete) savedRepo else repo, saved.repoName)
            assertEquals(source.changelogHistoryIdentity(), numericBundle(saved, directory, endpoint).changelogHistoryIdentity())
        }
    }

    @Test fun numericHistoryRejectsContradictoryId() = checkHistoryId(3901)
    @Test fun numericHistoryRejectsContradictoryIdAfterReopen() = checkHistoryId(3902, restart = true)
    @Test fun numericHistoryRejectsContradictoryIdWithoutNames() = checkHistoryId(3903, nameless = true)
    @Test fun numericHistoryRejectsContradictoryGitLabId() = checkHistoryId(3904, gitLab = true)
    @Test fun numericHistoryKeepsMatchingPartialId() = checkHistoryId(3905, partial = true)
    @Test fun numericHistoryFollowsConsistentRename() = checkHistoryId(3906, rename = true)
    @Test fun numericLatestRejectsContradictoryId() = checkNumericLatestRetry(3907, "mirror", "files")
    @Test fun numericLatestRejectsContradictoryIdAfterReopen() =
        checkNumericLatestRetry(3908, "mirror", "files", restart = true)

    private fun checkHistoryId(
        id: Int, restart: Boolean = false, nameless: Boolean = false, gitLab: Boolean = false,
        partial: Boolean = false, rename: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(id, "https://example.org/selected.rvp", version = "v9",
            ownerName = if (nameless) null else "example", repoName = if (nameless) null else "patches",
            isPrerelease = false)
        ExternalBundleMetadataStore.write(directory, saved)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory)
        val source = reopen()
        val initial = source.changelogHistoryIdentity()
        val rejectFirst = !partial && !rename
        val owner = if (rename) "new" else "example"
        val repo = if (rename) "project" else "patches"
        val url = "https://github.com/$owner/$repo"
        val corrected = lookup(id, owner, repo).replace("https://github.com/example/patches", url)
        val ids = AtomicInteger()
        val history = mutableListOf<String>()
        val reply: (Request) -> String = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val variables = Json.parseToJsonElement(body).jsonObject.getValue("variables").jsonObject
            val byId = variables["where"]?.jsonObject?.get("id")?.jsonObject?.get("_eq")
            if (byId != null) {
                assertEquals(id.toString(), byId.toString())
                when {
                    ids.incrementAndGet() == 1 && rejectFirst -> lookup(id, "mirror", "files")
                        .replace("registry notes", "rejected ID notes")
                        .replace("github.com", if (gitLab) "gitlab.com" else "github.com")
                    partial -> lookup(id, "EXAMPLE", "")
                    else -> corrected
                }
            } else {
                history += variables.toString()
                corrected.replace("registry notes", "confirmed notes")
            }
        }
        suspend fun reject() {
            val result = runCatching { source.fetchHistoricalChangelogEntries() }
            assertEquals(1, ids.get())
            assertTrue(history.isEmpty(), "Unexpected history requests: $history")
            assertEquals(0, githubLookups.get())
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            assertEquals(initial, source.changelogHistoryIdentity())
            assertEquals(initial, reopen().changelogHistoryIdentity())
            assertTrue(temporary.root.walkTopDown().filter { it.isFile }.none { "rejected ID notes" in it.readText() })
        }
        if (restart) withRegistry(reply) { reject() }
        withRegistry(reply) {
            if (rejectFirst && !restart) reject()
            val reader = if (restart) reopen() else source
            val row = reader.fetchHistoricalChangelogEntries().single()
            assertEquals(if (rejectFirst) 2 else 1, ids.get())
            assertEquals("confirmed notes", row.description)
            assertEquals("$url/releases/tag/v1", row.pageUrl)
            assertEquals(1, githubLookups.get())
            assertTrue(history.any { url in it } && history.none { "mirror/files" in it })
            val updated = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(url, updated.sourceUrl)
            assertEquals(owner, updated.ownerName)
            assertEquals(repo, updated.repoName)
            if (partial) assertEquals(saved.copy(sourceUrl = url), updated)
            if (rename) assertEquals("https://example.org/$id.rvp", updated.downloadUrl)
            assertEquals(reader.changelogHistoryIdentity(), reopen().changelogHistoryIdentity())
        }
    }

    @Test fun numericPartialOwnerConflictRetries() = checkPartialForge(201, "new", "", "github.com/new/patches")
    @Test fun numericPartialRepoConflictRetries() = checkPartialForge(202, "", "new", "github.com/old/new")
    @Test fun numericPartialOwnerContradictsUrl() = checkPartialForge(203, "new", "", "github.com/old/patches")
    @Test fun numericPartialRepoContradictsUrl() = checkPartialForge(204, "", "new", "github.com/old/patches")
    @Test fun numericPartialUrlConflictRetriesHistory() =
        checkPartialForge(205, "old", "", "github.com/new/patches", history = true)
    @Test fun numericPartialGitLabRejectsCaseChange() = checkPartialForge(206, "OLD", "", "gitlab.com/old/patches")
    @Test fun numericPartialOwnerAcceptsCaseAlias() = checkPartialForge(207, "OLD", "", "github.com/Old/Patches.git", accepted = true)
    @Test fun numericPartialRepoAcceptsCloneAlias() = checkPartialForge(208, "", "PATCHES.git", "github.com/old/patches", accepted = true)
    @Test fun numericPartialGitLabAcceptsCloneAlias() = checkPartialForge(209, "", "patches.git", "gitlab.com/old/patches", accepted = true)

    private fun checkPartialForge(
        id: Int, owner: String, repo: String, path: String, history: Boolean = false, accepted: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val selected = ExternalBundleMetadata(id, "https://example.org/selected.rvp", version = "v9",
            ownerName = "old", repoName = "patches", description = "selected notes")
        ExternalBundleMetadataStore.write(directory, selected)
        val source = numericBundle(selected, directory)
        val initial = source.changelogHistoryIdentity()
        val calls = AtomicInteger()
        withRegistry(reply = {
            if (calls.incrementAndGet() == 1) lookup(id, owner, repo).replace("github.com/example/patches", path)
            else lookup(id, "old", "patches").replace("github.com/example/patches", "gitlab.com/old/patches")
        }) {
            if (!accepted) {
                assertFailsWith<IOException> {
                    if (history) source.fetchHistoricalChangelogEntries() else source.fetchLatestChangelogAsset()
                }
                assertEquals(1, calls.get())
                assertEquals(0, githubLookups.get())
                assertEquals(initial, source.changelogHistoryIdentity())
                assertEquals(selected, ExternalBundleMetadataStore.read(directory))
            }
            source.resolveNumericForge()
            assertEquals(if (accepted) 1 else 2, calls.get())
            val url = if (accepted) "https://$path" else "https://gitlab.com/old/patches"
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(selected.copy(sourceUrl = url), saved)
            assertEquals(source.changelogHistoryIdentity(), numericBundle(saved, directory).changelogHistoryIdentity())
        }
    }

    @Test fun pendingOwnerConflictRetriesIncompleteLookup() = checkIncompletePending(181, owner = true)
    @Test fun pendingRepoConflictRetriesIncompleteLookup() = checkIncompletePending(182, owner = false)
    @Test fun pendingOwnerConflictRetriesHistory() = checkIncompletePending(183, owner = true, history = true)
    @Test fun pendingRepoConflictRetriesHistory() = checkIncompletePending(184, owner = false, history = true)
    @Test fun pendingOwnerAliasSurvivesIncompleteLookup() = checkIncompletePending(185, owner = true, alias = true)
    @Test fun pendingRepoAliasSurvivesIncompleteLookup() = checkIncompletePending(186, owner = false, alias = true)
    @Test fun pendingCompletePairRejectsPartialOwnerConflict() = checkIncompletePending(187, owner = true, pair = true)
    @Test fun pendingCompletePairRejectsPartialRepoConflict() = checkIncompletePending(188, owner = false, pair = true)

    private fun checkIncompletePending(
        id: Int, owner: Boolean, history: Boolean = false, alias: Boolean = false, pair: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/$id"
        val selected = ExternalBundleMetadata(id, "https://example.org/selected.rvp", version = "v9",
            description = "selected notes", pendingDiscoveryEndpoint = endpoint, resolvedFromLookup = true,
            ownerName = if (!owner && !pair) null else if (owner && !alias) "other" else "Example",
            repoName = if (owner && !pair) null else if (!owner && !alias) "other" else "Patches.git",
            sourceUrl = if (alias) "https://github.com/Example/Patches.git" else null)
        ExternalBundleMetadataStore.write(directory, selected)
        val source = numericBundle(selected, directory, endpoint)
        val initial = source.changelogHistoryIdentity()
        val calls = AtomicInteger()
        withRegistry(reply = {
            if (calls.incrementAndGet() == 1) lookup(id, if (owner) "example" else "", if (owner) "" else "patches")
            else lookup(id, "example", "patches")
        }) {
            assertEquals("v9", source.fetchLatestReleaseInfo().version)
            assertFailsWith<IOException> {
                if (history) source.fetchHistoricalChangelogEntries() else source.fetchLatestChangelog()
            }
            assertEquals(1, calls.get())
            assertEquals(0, githubLookups.get())
            assertEquals(initial, source.changelogHistoryIdentity())
            assertEquals(selected, ExternalBundleMetadataStore.read(directory))
            if (history) assertEquals("registry notes", source.fetchHistoricalChangelogEntries().single().description)
            val latest = source.fetchLatestChangelog().asset
            // Two ID lookups, then the history index and its release notes for the filtered path.
            assertEquals(if (history) 4 else 2, calls.get())
            assertEquals(if (alias) "selected notes" else "registry notes", latest.description)
            assertEquals(if (alias) selected.downloadUrl else "https://example.org/$id.rvp", latest.downloadUrl)
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals("example", saved.ownerName)
            assertEquals("patches", saved.repoName)
            assertEquals(latest.downloadUrl, saved.downloadUrl)
            assertEquals(latest, numericBundle(saved, directory, endpoint).fetchLatestChangelog().asset)
        }
    }

    @Test fun pendingGitHubOwnerCaseKeepsSelection() = checkPendingGitHub(141, missingOwner = false)
    @Test fun pendingGitHubRepoCaseKeepsSelection() = checkPendingGitHub(142, missingOwner = true)

    private fun checkPendingGitHub(id: Int, missingOwner: Boolean) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/bundles/id?id=$id"
        val selected = ExternalBundleMetadata(id, "https://example.org/selected.rvp", version = "v9",
            description = "selected notes", sourceUrl = "https://github.com/Example/Patches.git",
            ownerName = if (missingOwner) null else "Example", repoName = if (missingOwner) "Patches.git" else null,
            pendingDiscoveryEndpoint = endpoint, resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, selected)
        val bundle = numericBundle(selected, directory, endpoint)
        withRegistry(reply = { lookup(id, "example", "patches") }) {
            if (missingOwner) bundle.fetchHistoricalChangelogEntries() else bundle.fetchLatestChangelog()
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(selected.copy(ownerName = "example", repoName = "patches",
                sourceUrl = "https://github.com/example/patches"), saved, "Selected GitHub release")
            val reopened = numericBundle(saved, directory, endpoint)
            val latest = reopened.fetchLatestChangelog().asset
            assertEquals("v9", latest.version)
            assertEquals(selected.downloadUrl, latest.downloadUrl)
            assertEquals("selected notes", latest.description)
            assertEquals(bundle.changelogHistoryIdentity(), reopened.changelogHistoryIdentity())
        }
    }

    @Test fun partialOwnerHistoryRejectsMovedRepository() = checkPartialPath(311)
    @Test fun partialRepoHistoryRejectsMovedOwner() = checkPartialPath(312, repoOnly = true)
    @Test fun partialOwnerLatestRejectsMovedRepository() = checkPartialPath(313, latestFirst = true)
    @Test fun partialRepoLatestRejectsMovedOwner() = checkPartialPath(314, repoOnly = true, latestFirst = true)
    @Test fun partialOwnerHistoryKeepsAlias() = checkPartialPath(315, alias = true)
    @Test fun partialRepoLatestKeepsAlias() = checkPartialPath(316, repoOnly = true, latestFirst = true, alias = true)

    @Test fun namelessLookupHistoryFollowsIdRename() = checkPartialPath(8011, nameless = true)
    @Test fun namelessLookupReplacesWarmProvisional() = checkPartialPath(8012, nameless = true, latestFirst = true)
    @Test fun namelessLookupKeepsGitHubAlias() = checkPartialPath(8013, nameless = true, alias = true)
    @Test fun namelessLegacyMirrorDoesNotProveRename() = checkPartialPath(8014, nameless = true, legacy = true)

    private fun checkPartialPath(
        id: Int, repoOnly: Boolean = false, latestFirst: Boolean = false, alias: Boolean = false,
        nameless: Boolean = false, legacy: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val path = when {
            alias -> "Example/Patches.git"
            repoOnly -> "old/patches"
            else -> "example/old"
        }
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "v9",
            description = "old notes", sourceUrl = "https://github.com/$path",
            ownerName = "Example".takeUnless { repoOnly || nameless }, repoName = "Patches.git".takeIf { repoOnly })
        val fresh = nameless && !legacy
        val initial = if (fresh) ExternalBundleMetadata(id, "https://example.org/seed.rvp", version = "v0") else saved
        ExternalBundleMetadataStore.write(directory, initial)
        val source = numericBundle(initial, directory)
        val first = lookup(id, "", "").replace("example/patches", path).replace("registry notes", "old notes")
            .replace("$id.rvp", "old.rvp").replace("v1", "v9")
        val resolving = AtomicBoolean(false)
        val lookups = mutableListOf<String>()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val variables = Json.parseToJsonElement(body).jsonObject.getValue("variables").jsonObject
            variables["where"]?.jsonObject?.get("id")?.jsonObject?.get("_eq")?.let { lookups += it.toString() }
            if (fresh && !resolving.get()) first else lookup(id, "example", "patches")
        }) {
            if (fresh) {
                assertEquals("v9", source.fetchLatestReleaseInfo(refresh = true).version)
                assertEquals(listOf(id.toString()), lookups)
                val found = requireNotNull(ExternalBundleMetadataStore.read(directory))
                assertTrue(found.resolvedFromLookup && found.pendingDiscoveryEndpoint == null)
                assertTrue(found.ownerName.isNullOrBlank() && found.repoName.isNullOrBlank())
                assertEquals(saved.sourceUrl, found.sourceUrl)
                assertEquals(saved.description, found.description)
                assertEquals(saved.downloadUrl, found.downloadUrl)
            }
            val warm = if (latestFirst) source.fetchLatestChangelog().also {
                assertTrue(it.provisional)
                assertEquals("v9", it.asset.version)
            }.asset else null
            if (warm != null) {
                assertEquals("old notes", warm.description)
                assertSame(warm, source.cachedDiscoveryChangelog(warm)?.asset)
            }
            resolving.set(true)
            lookups.clear()
            val keep = alias || legacy
            val expected = if (keep) "old notes" else "registry notes"
            val rows = source.fetchHistoricalChangelogEntries()
            assertEquals(listOf(id.toString()), lookups)
            assertTrue(rows.none { it.description == "old notes" } || keep)
            val disk = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals("https://github.com/example/patches", disk.sourceUrl)
            assertEquals("example", disk.ownerName)
            assertEquals("patches", disk.repoName)
            val cold = numericBundle(disk, directory)
            assertEquals(source.changelogHistoryIdentity(), cold.changelogHistoryIdentity())
            assertTrue(!cold.mayResolveHistoryIdentity())
            assertEquals(expected, disk.description, "Offline publisher notes")
            assertEquals(if (keep) saved.downloadUrl else "https://example.org/$id.rvp", disk.downloadUrl)
            assertEquals(if (keep) "v9" else "v1", disk.version)
            if (fresh) {
                if (warm != null) {
                    assertEquals(null, source.cachedDiscoveryChangelog(warm))
                    assertEquals(null, cold.cachedDiscoveryChangelog(warm))
                }
                return@withRegistry
            }
            for (reader in listOf(source, cold)) {
                if (!alias && warm != null) assertEquals(null, reader.cachedDiscoveryChangelog(warm))
                val latest = reader.fetchLatestChangelog().asset
                assertEquals(expected, latest.description)
                assertEquals(disk.downloadUrl, latest.downloadUrl)
                assertEquals(if (keep) "v9" else "v1", latest.version)
            }
        }
    }

    @Test fun namedV1MigratesWithoutSidecar() = checkMissingSidecar("api/v1/bundle/example/patches/latest")
    @Test fun namedV2MigratesWithoutSidecar() = checkMissingSidecar("api/v2/bundle/example/patches/latest?channel=prerelease")
    @Test fun explicitMigratesWithoutSidecar() = checkMissingSidecar(
        "api/v3/bundle?source_url=https%3A%2F%2Fgitlab.com%2Fexample%2Fpatches&version=latest&channel=stable"
    )
    @Test fun numericNeedsResolutionWithoutSidecar() = checkMissingSidecar("bundles/id?id=151", numeric = true)

    private fun checkMissingSidecar(path: String, numeric: Boolean = false) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.STABLE_HOST}/$path"
        val source = JsonPatchBundle("Test", 731151, null, null, null, null, null, directory, endpoint,
            false, true, null, true)
        val legacy = requireNotNull(legacyDiscoveryEndpoint(endpoint))
        val target = requireNotNull(discoveryRegistryMigration(legacy, "https://github.com/example/patches"))
        assertEquals(!numeric, source.hydrateDiscoveryMetadata(target, null, null, target.endpoint))
        val store = ExternalBundleMetadataStore
        assertEquals(null, store.read(directory))
        if (numeric) {
            assertTrue(directory.listFiles().orEmpty().isEmpty())
            assertEquals(null, store.migrationTarget(directory, source.uid, endpoint))
        } else {
            // An empty lookup records the exact handoff without inventing a release.
            val marker = directory.listFiles().orEmpty().single()
            assertEquals(ExternalBundleMetadataStore.FILE_NAME, marker.name)
            val cold = temporary.newFolder()
            marker.copyTo(cold.resolve(marker.name))
            assertEquals(null, store.read(cold))
            assertTrue(store.matchesMigration(cold, source.uid, endpoint, target.endpoint))
            assertEquals(null, store.migrationTarget(cold, source.uid + 1, endpoint))
            val selected = ExternalBundleMetadata(151, "https://example.org/151.rvp", version = "v1",
                sourceUrl = target.sourceUrl, apiHost = ExternalBundlesEndpoints.REGISTRY_HOST,
                isPrerelease = target.prerelease, resolvedFromLookup = true)
            store.write(cold, selected)
            assertEquals(selected.copy(numericMigration = NumericDiscoveryMigration(source.uid, endpoint, target.endpoint)),
                store.read(cold))
        }
    }

    @Test fun pendingGitHubCaseSharesWarmLatest() = runBlocking {
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/146"
        val selected = ExternalBundleMetadata(146, "https://example.org/selected.rvp", version = "v9",
            ownerName = "Example", sourceUrl = "https://github.com/Example/Patches.git",
            pendingDiscoveryEndpoint = endpoint, resolvedFromLookup = true)
        withRegistry(reply = { error("Unexpected lookup") }) {
            val warm = numericBundle(selected).fetchLatestReleaseInfo()
            val alias = selected.copy(ownerName = "example", sourceUrl = "https://github.com/example/patches")
            assertSame(warm, numericBundle(alias).fetchLatestReleaseInfo(), "Warm pending GitHub alias")
            val complete = numericBundle(alias.copy(repoName = "patches")).changelogOrigin()
            for (path in listOf("Example/Patches.git.git", "Example/Patches/extra", "Example/Patches%2Fextra",
                "Other/Patches", "Example/Other")) {
                val unsafe = numericBundle(selected.copy(sourceUrl = "https://github.com/$path")).changelogOrigin()
                assertTrue(!unsafe.matches(complete) && !complete.matches(unsafe), path)
            }
        }
    }

    @Test fun completeGitHubCaseSharesWarmLatest() = runBlocking {
        val original = ExternalBundleMetadata(143, "https://example.org/143.rvp", version = "v4",
            ownerName = "example", repoName = "patches", sourceUrl = "https://github.com/example/patches",
            resolvedFromLookup = true)
        withRegistry(reply = { lookup(143, "example", "patches") }) {
            val warm = numericBundle(original).fetchLatestReleaseInfo()
            val alias = numericBundle(original.copy(ownerName = "Example", repoName = "Patches.git",
                sourceUrl = "https://github.com/Example/Patches.git", resolvedFromLookup = false))
            assertSame(warm, alias.fetchLatestChangelog().asset, "Warm GitHub alias")
        }
    }

    @Test fun completeGitHubCaseSharesDiskKey() = checkNumericUpgrade(144, "Patches", "Example/Patches", "Example")

    @Test fun githubCaseAliasesRequireSafeNamesAndMatchingForge() {
        val origin = DiscoveryChangelogOrigin("example", "patches", null, "github.com")
        val alias = origin.copy(owner = "Example", repo = "Patches.git")
        for (forge in listOf("gitlab.com", "invalid", null)) {
            assertTrue(!origin.copy(forge = forge).matches(alias.copy(forge = forge)))
        }
        for (repo in listOf("Patches.git.git", "Patches.GIT.git", "Patches%2Fmore", "Patches/extra")) {
            assertTrue(!origin.matches(alias.copy(repo = repo)), repo)
        }
    }

    private fun checkPendingLookup(
        id: Int, reopen: Boolean = false, latestFirst: Boolean = false,
        owner: String = "example", host: String? = "github.com", repo: String = "patches",
        missingOwner: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val target = "https://gitlab.com/example/patches"
        val original = host?.let { "https://$it/$owner/$repo" }
        val selected = ExternalBundleMetadata(
            id, "https://example.org/selected.rvp", version = "v9", description = "selected notes",
            sourceUrl = original, ownerName = owner.takeUnless { missingOwner },
            repoName = repo.takeIf { missingOwner || host == null }, resolvedFromLookup = true,
            pendingDiscoveryEndpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/$id"
        )
        ExternalBundleMetadataStore.write(directory, selected)
        val bundle = numericBundle(selected, directory)
        withRegistry(reply = { lookup(id, "example", "patches").replace("github.com", "gitlab.com") }) {
            if (!reopen) assertEquals("v9", bundle.fetchLatestReleaseInfo().version)
            val rows = if (latestFirst) emptyList() else bundle.fetchHistoricalChangelogEntries()
            val source = if (reopen) numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory) else bundle
            val latest = source.fetchLatestChangelog().asset
            val matching = original == target || original == "$target.git"
            assertEquals(if (matching) "selected notes" else "registry notes", latest.description, "Wrong pending summary")
            assertEquals(if (matching) "v9" else "v1", latest.version)
            assertEquals(if (matching) selected.downloadUrl else "https://example.org/$id.rvp", latest.downloadUrl)
            if (missingOwner && matching) {
                val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
                assertEquals(selected.copy(ownerName = "example", repoName = "patches", sourceUrl = target), saved)
            }
            assertEquals(target, latest.pageUrl)
            assertEquals(0, githubLookups.get())
            assertTrue(source.changelogHistoryIdentity().endsWith("|owner=example|repo=patches|prerelease=null|forge=gitlab.com"))
            if (!latestFirst && !matching) {
                assertEquals("registry notes", rows.single().description)
                assertEquals(bundle.changelogHistoryIdentity(), source.changelogHistoryIdentity())
            }
        }
    }

    @Test fun partialReaderRejectsForeignLatest() = checkPartialOrigin(68, partialReader = true)
    @Test fun partialWriterCannotSupplyForeignLatest() = checkPartialOrigin(69, partialReader = false)

    private fun checkPartialOrigin(id: Int, partialReader: Boolean) = runBlocking {
        val directory = temporary.newFolder()
        val old = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v9", ownerName = "example",
            repoName = if (partialReader) "patches" else null, description = "foreign",
            sourceUrl = "https://github.com/example/patches")
        val current = old.copy(ownerName = if (partialReader) null else "example", repoName = "patches",
            sourceUrl = "https://gitlab.com/example/patches", version = "v2", description = "current")
        ExternalBundleMetadataStore.write(directory, current)
        withRegistry(reply = { lookup(id, "example", "patches").replace("github.com", "gitlab.com") }) {
            val warm = numericBundle(old).fetchLatestReleaseInfo()
            val reopened = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory)
            val latest = reopened.fetchLatestChangelog()
            assertEquals("current", latest.asset.description)
            assertEquals(current.sourceUrl, latest.asset.pageUrl)
            assertEquals(null, reopened.cachedDiscoveryChangelog(warm))
            assertEquals("v1", reopened.fetchHistoricalChangelogEntries().single().version)
            assertEquals("v2", reopened.fetchLatestReleaseInfo().version)
            val fresh = reopened.fetchLatestReleaseInfo(refresh = true)
            assertEquals("registry notes", fresh.description)
            assertSame(fresh, reopened.fetchLatestChangelog().asset)
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun explicitSourceRepairsMissingOwner() = checkExplicitReply(331, "", "patches")
    @Test fun explicitSourceRepairsMissingRepo() = checkExplicitReply(332, "example", "")
    @Test fun explicitSourceRepairsMissingNames() = checkExplicitReply(333, "", "")
    @Test fun explicitSourceRejectsConflictingPair() = checkExplicitReply(346, "wrong", "patches", conflict = true)
    @Test fun explicitSourceRejectsConflictingOwner() = checkExplicitReply(334, "wrong", "", conflict = true)
    @Test fun explicitSourceRejectsConflictingRepo() = checkExplicitReply(335, "", "wrong", conflict = true)

    @Test fun emptyExplicitChannelCanStillBeCached() = runBlocking {
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v3/bundle" +
            "?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=latest&channel=stable"
        val saved = nestedMetadata(379).copy(resolvedFromLookup = true)
        val calls = AtomicInteger()
        repeat(2) {
            withRegistry(reply = {
                calls.incrementAndGet()
                """{"data":{"catalog_generation":"g","source":[]}}"""
            }) {
                assertFailsWith<NoAvailableBundleException> {
                    numericBundle(saved, endpoint = endpoint).fetchLatestReleaseInfo()
                }
            }
        }
        assertEquals(1, calls.get())
    }

    @Test fun numericStableRejectsPrereleaseLatest() = checkNumericChannel(971, false)
    @Test fun numericPrereleaseRejectsStableLatest() = checkNumericChannel(972, true, restart = true)
    @Test fun numericStableRejectsPrereleaseHistory() = checkNumericChannel(973, false, history = true, restart = true)
    @Test fun numericPrereleaseRejectsStableHistory() = checkNumericChannel(974, true, history = true)
    @Test fun numericRegistryRejectsPrereleaseLatest() = checkNumericChannel(975, false, registry = true)
    @Test fun numericRegistryRejectsStableHistory() = checkNumericChannel(976, true, registry = true, history = true)
    @Test fun numericKnownSourceRejectsStableIdFallback() = checkNumericChannel(977, true, known = true)
    @Test fun numericHistoryKeepsRefreshedRegistryIdOnRegistry() = checkCatalogHistory(false)
    @Test fun numericHistoryKeepsRegistryRenameAcrossReopen() = checkCatalogHistory(null, rename = true)
    @Test fun numericHistoryWithoutCatalogUsesOriginalEndpointId() = checkCatalogHistory(true, oldSidecar = true)
    @Test fun numericLatestWithoutCatalogUsesOriginalEndpointId() = checkCatalogHistory(false, oldSidecar = true, latest = true)
    @Test fun numericLatestKeepsRegistryIdOnRegistry() = checkCatalogHistory(false, latest = true)

    private fun checkCatalogHistory(
        pre: Boolean?, rename: Boolean = false, oldSidecar: Boolean = false, latest: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val registry = ExternalBundlesEndpoints.REGISTRY_HOST
        val legacy = if (pre == true) ExternalBundlesEndpoints.DEV_HOST else ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = if (rename) "https://$legacy/bundles/id?id=42" else "https://$legacy/api/v1/bundle/42"
        val original = ExternalBundleMetadata(42, "https://example.org/old.rvp", version = "old",
            ownerName = "example", sourceUrl = "https://github.com/example/patches", apiHost = legacy, isPrerelease = pre)
        ExternalBundleMetadataStore.write(directory, original)
        fun saved() = requireNotNull(ExternalBundleMetadataStore.read(directory))
        fun reopen() = numericBundle(saved(), directory, endpoint)
        var refreshed = false
        val ids = mutableListOf<Pair<String, Int>>()
        val indexes = mutableListOf<String>()
        val details = mutableListOf<String>()
        val expected = if (oldSidecar) legacy to 42 else registry to 901
        val publisher = if (rename) "new/project" else "example/patches"
        fun row(id: Int, path: String) = lookup(id, path.substringBefore('/'), path.substringAfter('/'))
            .replace("example/patches", path).replace("registry notes", path)
            .replace("\"version\"", "\"is_prerelease\":${pre ?: true},\"version\"")
        val reply: (Request) -> String = { request ->
            val query = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val where = Json.parseToJsonElement(query).jsonObject.getValue("variables").jsonObject["where"]?.jsonObject
            val id = where?.get("id")?.jsonObject?.get("_eq")?.toString()?.toIntOrNull()
            when {
                id != null -> {
                    val key = request.url.host to id
                    ids += key
                    row(id, if (key == expected) publisher else "unrelated/files")
                }
                "RegistrySourceBundles" in query -> {
                    assertEquals(registry, request.url.host)
                    if (refreshed) """{"data":{"catalog_generation":"g","source":[]}}"""
                    else row(901, "example/patches")
                        .replace("\"repo_name\":\"patches\"", "\"repo_name\":\"\"")
                        .replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
                }
                else -> {
                    assertEquals(registry, request.url.host)
                    val selected = where?.get("id")?.jsonObject?.get("_in")
                    if (selected != null) details += selected.toString() else indexes += where.toString()
                    row(902, if ("unrelated/files" in query) "unrelated/files" else publisher)
                }
            }
        }
        withRegistry(reply) {
            val reader = reopen()
            assertEquals("https://example.org/901.rvp", reader.fetchLatestReleaseInfo(true).downloadUrl)
            assertEquals(registry to 901, saved().apiHost to saved().bundleId)
            assertTrue(saved().repoName.isNullOrBlank())
            assertEquals(pre, saved().isPrerelease)
            refreshed = true
            if (oldSidecar) ExternalBundleMetadataStore.write(directory, saved().copy(apiHost = null))
        }
        withRegistry(reply) {
            val reader = reopen()
            val result = runCatching {
                if (latest) reader.fetchLatestReleaseInfo(true).description
                else reader.fetchHistoricalChangelogEntries().single().description
            }
            val updated = saved()
            assertEquals(listOf(expected), ids,
                "Requests $ids published ${updated.ownerName}/${updated.repoName} as ${updated.bundleId}")
            assertEquals(publisher, result.getOrThrow())
            if (!latest) {
                assertTrue(indexes.isNotEmpty() && indexes.all { "github.com/$publisher" in it }, indexes.toString())
                assertEquals(listOf("[902]"), details)
            }
            assertEquals("https://github.com/$publisher", updated.sourceUrl)
            assertEquals(pre, updated.isPrerelease)
            assertEquals(expected, updated.apiHost to updated.bundleId)
            assertEquals("https://example.org/${expected.second}.rvp", updated.downloadUrl)
            assertEquals(reader.changelogHistoryIdentity(), reopen().changelogHistoryIdentity())
            val migration = resolveNumericDiscoveryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint)), updated) {
                error("A confirmed publisher should migrate offline")
            }
            assertEquals(updated.sourceUrl, migration?.sourceUrl)
            assertEquals(pre, migration?.prerelease)
            assertTrue(temporary.root.walkTopDown().filter { it.isFile }.none { "unrelated/files" in it.readText() })
        }
    }

    @Test fun numericAnyAllowsPrereleaseRename() = checkNumericChannel(978, null)
    @Test fun numericAnyAllowsStableHistoryRename() = checkNumericChannel(979, null, history = true)

    private fun checkNumericChannel(
        id: Int, pre: Boolean?, history: Boolean = false, registry: Boolean = false,
        known: Boolean = false, restart: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val host = when {
            registry -> ExternalBundlesEndpoints.REGISTRY_HOST
            pre == true -> ExternalBundlesEndpoints.DEV_HOST
            else -> ExternalBundlesEndpoints.STABLE_HOST
        }
        val endpoint = "https://$host/api/v1/bundle/$id"
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "old",
            ownerName = "old", repoName = "patches", description = "saved notes", isPrerelease = pre,
            sourceUrl = if (known) "https://github.com/old/patches" else null, apiHost = host)
        ExternalBundleMetadataStore.write(directory, saved)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
        val source = reopen()
        source.patchesJarFile.writeText("installed")
        val key = source.changelogHistoryIdentity()
        val calls = AtomicInteger()
        val reply: (Request) -> String = { request ->
            val query = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            if ("RegistrySourceBundles" in query) {
                """{"data":{"catalog_generation":"g","source":[{"bundles":[]}]}}"""
            } else {
                val where = Json.parseToJsonElement(query).jsonObject.getValue("variables").jsonObject.getValue("where")
                val byId = where.jsonObject["id"]?.jsonObject?.containsKey("_eq") == true
                if (byId) assertEquals(host, request.url.host)
                val wrong = byId && calls.incrementAndGet() == 1 && pre != null
                val channel = if (wrong) pre != true else pre ?: !history
                lookup(id, "example", "patches").replace("\"version\"", "\"is_prerelease\":$channel,\"version\"")
                    .replace("registry notes", if (wrong) "wrong channel" else "corrected notes")
                    .replace("/$id.rvp", if (wrong) "/wrong.rvp" else "/corrected.rvp")
            }
        }
        suspend fun read(reader: ExternalGraphqlPatchBundle): String? = if (history) {
            reader.fetchHistoricalChangelogEntries().single().description
        } else reader.fetchLatestReleaseInfo().description
        suspend fun reject() {
            val result = runCatching { read(source) }
            assertEquals(1, calls.get())
            assertTrue(result.exceptionOrNull() is IOException,
                "Expected channel rejection, got $result and ${ExternalBundleMetadataStore.read(directory)?.description}")
            assertEquals(null, source.latestPublishedRelease())
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            assertEquals(key, source.changelogHistoryIdentity())
            assertEquals(key, reopen().changelogHistoryIdentity())
            assertTrue(BundleChangelogStore(directory).read(key).isEmpty())
            assertTrue(temporary.root.walkTopDown().filter { it.isFile }.none { "wrong channel" in it.readText() })
        }
        if (restart) withRegistry(reply) { reject() }
        withRegistry(reply) {
            if (pre != null && !restart) reject()
            val reader = if (restart) reopen() else source
            assertEquals("corrected notes", read(reader))
            assertEquals(if (pre == null) 1 else 2, calls.get())
            val updated = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(pre, updated.isPrerelease)
            assertEquals("https://example.org/corrected.rvp", updated.downloadUrl)
            assertEquals("corrected notes", updated.description)
            assertEquals("https://github.com/example/patches", updated.sourceUrl)
            assertEquals(reader.changelogHistoryIdentity(), reopen().changelogHistoryIdentity())
            assertEquals("installed", source.patchesJarFile.readText())
        }
    }

    @Test fun numericLatestOwnerConflictRetriesUnforced() = checkNumericLatestRetry(381, "wrong", "")
    @Test fun numericLatestRepoConflictRetriesUnforced() = checkNumericLatestRetry(382, "", "wrong")
    @Test fun numericLatestOwnerConflictRetriesAfterRestart() = checkNumericLatestRetry(383, "wrong", "", restart = true)
    @Test fun numericLatestRepoConflictRetriesAfterRestart() = checkNumericLatestRetry(384, "", "wrong", restart = true)
    @Test fun staleGitLabHistoryRetriesWrongForge() = checkHistoryRetry(385, "example", "patches", gitLab = true)
    @Test fun staleGitLabHistoryRetriesWrongForgeAfterRestart() =
        checkHistoryRetry(386, "example", "patches", restart = true, gitLab = true)
    @Test fun numericLatestRetainsGoodReplyAfterConflict() = checkNumericLatestRetry(387, "wrong", "", warm = true)

    private fun checkNumericLatestRetry(
        id: Int, owner: String, repo: String, restart: Boolean = false, warm: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "v0",
            ownerName = "example", repoName = "patches")
        ExternalBundleMetadataStore.write(directory, saved)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory)
        val source = reopen()
        source.patchesJarFile.writeText("installed")
        val calls = AtomicInteger()
        val reply: (Request) -> String = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val where = Json.parseToJsonElement(body).jsonObject.getValue("variables").jsonObject.getValue("where")
            assertEquals(id.toString(), where.jsonObject.getValue("id").jsonObject.getValue("_eq").toString())
            if (calls.incrementAndGet() == (if (warm) 2 else 1)) lookup(id, owner, repo)
            else lookup(id, "example", "patches").replace("registry notes", "corrected notes")
        }
        suspend fun reject() {
            if (warm) {
                val prior = numericBundle(saved)
                prior.patchesJarFile.writeText("installed")
                assertEquals("corrected notes", prior.latestDiscoveryRelease(false).asset.description)
            }
            assertFailsWith<IOException> { source.fetchLatestReleaseInfo(refresh = true) }
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            assertEquals(if (warm) 2 else 1, calls.get())
        }
        if (restart) withRegistry(reply) { reject() }
        withRegistry(reply) {
            if (!restart) reject()
            val reader = if (restart) reopen() else source
            val retry = runCatching { reader.fetchLatestReleaseInfo() }
            assertEquals("corrected notes", retry.getOrNull()?.description, "ID requests: ${calls.get()}")
            assertEquals(2, calls.get())
            assertEquals("https://github.com/example/patches", ExternalBundleMetadataStore.read(directory)?.sourceUrl)
        }
    }

    @Test fun numericLatestCachesGenuineMissAcrossRestart() = runBlocking {
        val saved = ExternalBundleMetadata(388, "https://example.org/old.rvp", version = "v0")
        val calls = AtomicInteger()
        repeat(2) {
            withRegistry(reply = {
                calls.incrementAndGet()
                """{"data":{"catalog_generation":"g","bundle":[]}}"""
            }) {
                val reader = numericBundle(saved)
                reader.patchesJarFile.writeText("installed")
                assertFailsWith<NoAvailableBundleException> { reader.fetchLatestReleaseInfo() }
            }
        }
        assertEquals(1, calls.get())
    }

    @Test fun explicitOwnerConflictRetriesUnforced() = checkExplicitReply(371, "wrong", "", true, forced = false)
    @Test fun explicitRepoConflictRetriesAfterRestart() = checkExplicitReply(372, "", "wrong", true, restart = true)
    @Test fun explicitOwnerConflictRetriesAfterRestart() =
        checkExplicitReply(373, "wrong", "", true, forced = false, restart = true)
    @Test fun explicitRepoConflictRetriesUnforced() = checkExplicitReply(374, "", "wrong", true, forced = false)

    @Test fun nestedConflictRetriesHistory() = checkHistoryRetry(375, "different/files", "patches")
    @Test fun nestedPartialRetriesHistory() = checkHistoryRetry(376, "mirror/files", "")
    @Test fun nestedConflictRetriesAfterRestart() = checkHistoryRetry(377, "mirror/files", "other", restart = true)
    @Test fun nestedPartialRetriesAfterRestart() = checkHistoryRetry(378, "", "patches", restart = true)

    @Test fun numericHistorySkipsCachedContradictoryGitLabId() =
        checkHistoryRetry(3909, "mirror", "files", gitLab = true, poisoned = true)
    @Test fun numericHistoryRejectsContradictoryGitLabConfirmation() =
        checkHistoryRetry(3910, "mirror", "files", gitLab = true, sameForge = true)

    private fun checkHistoryRetry(
        id: Int, owner: String, repo: String, restart: Boolean = false, gitLab: Boolean = false,
        sameForge: Boolean = false, poisoned: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val saved = if (gitLab) ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "v0",
            ownerName = "example", repoName = "patches", sourceUrl = "https://gitlab.com/stale/page")
        else nestedMetadata(id)
        val expected = if (gitLab) "https://gitlab.com/example/patches" else requireNotNull(saved.sourceUrl)
        val corrected = lookup(id, if (gitLab) "example" else "mirror/files", "patches")
            .replace("https://github.com/example/patches", expected)
        ExternalBundleMetadataStore.write(directory, saved)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory)
        val source = reopen()
        val ids = AtomicInteger()
        val history = AtomicInteger()
        val reply: (Request) -> String = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val where = Json.parseToJsonElement(body).jsonObject.getValue("variables").jsonObject["where"]?.jsonObject
            if (where?.get("id")?.jsonObject?.containsKey("_eq") == true) {
                if (ids.incrementAndGet() == 1) {
                    val first = lookup(id, owner, repo)
                    if (sameForge || poisoned) first.replace("github.com", "gitlab.com") else first
                } else corrected
            } else {
                history.incrementAndGet()
                assertTrue("mirror/files" !in body)
                if (where?.containsKey("id") == true) {
                    assertEquals("[$id]", where.getValue("id").jsonObject.getValue("_in").toString())
                } else assertTrue(expected in body)
                corrected.replace("registry notes", "confirmed notes")
            }
        }
        suspend fun reject() {
            assertFailsWith<IOException> { source.fetchHistoricalChangelogEntries() }
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            assertEquals(1, ids.get())
            assertEquals(0, history.get())
        }
        if (restart) withRegistry(reply) { reject() }
        withRegistry(reply) {
            if (poisoned) {
                val api = org.koin.core.context.GlobalContext.get().get<ExternalBundlesApi>()
                val first = api.getBundleById(id)
                assertEquals(owner, (first as APIResponse.Success).data?.ownerName)
                assertEquals(1, ids.get())
            } else if (!restart) reject()
            val reader = if (restart) reopen() else source
            val retry = runCatching { reader.fetchHistoricalChangelogEntries() }
            assertEquals(2, ids.get(), "Retry reused a rejected ID response")
            val row = retry.getOrThrow().single()
            assertEquals("confirmed notes", row.description)
            assertEquals(expected, row.pageUrl)
            assertEquals(2, history.get())
            assertEquals(row, reopen().fetchHistoricalChangelogEntries().single())
            assertEquals(2, ids.get())
            assertEquals(0, githubLookups.get())
        }
    }

    private fun checkExplicitReply(
        id: Int, owner: String, repo: String, conflict: Boolean = false,
        forced: Boolean = true, restart: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v3/bundle" +
            "?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches&version=latest&channel=any"
        val saved = ExternalBundleMetadata(id, "https://example.org/old.rvp", version = "v0",
            ownerName = "mirror", repoName = "files", sourceUrl = "https://gitlab.com/mirror/files",
            iconUrl = "https://example.org/icon.png", resolvedFromLookup = true)
        ExternalBundleMetadataStore.write(directory, saved)
        val source = numericBundle(saved, directory, endpoint)
        val requests = mutableListOf<String>()
        val response: (Request) -> String = { request ->
            requests += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val reply = if (requests.size == 1) lookup(id, owner, repo) else lookup(id, "example", "patches")
            if ("RegistrySourceBundles" in requests.last()) {
                reply.replace("\"bundle\":[", "\"source\":[{\"bundles\":[").removeSuffix("}}") + "}]}}"
            } else reply
        }
        suspend fun reject() {
            assertFailsWith<IOException> { source.fetchLatestReleaseInfo(refresh = forced) }
            assertEquals(saved, ExternalBundleMetadataStore.read(directory))
            assertEquals(1, requests.size)
        }
        if (restart) withRegistry(response) { reject() }
        withRegistry(response) {
            if (conflict && !restart) reject()
            val reader = if (restart) {
                numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
            } else source
            val release = runCatching { reader.fetchLatestReleaseInfo(refresh = forced && !restart) }
            assertEquals(if (conflict) 2 else 1, requests.size, "Retry reused a rejected source response")
            assertEquals("registry notes", release.getOrThrow().description)
            assertEquals("registry notes", reader.fetchLatestReleaseInfo().description)
            assertEquals(if (conflict) 2 else 1, requests.size)
            assertTrue(requests.all { "github.com/example/patches" in it && "gitlab.com" !in it })
            val repaired = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals("https://github.com/example/patches", repaired.sourceUrl)
            assertEquals("example", repaired.ownerName)
            assertEquals("patches", repaired.repoName)
            assertEquals(saved.iconUrl, repaired.iconUrl)
            assertEquals(reader.changelogHistoryIdentity(), numericBundle(repaired, directory, endpoint).changelogHistoryIdentity())
            // A different UID bypasses the shared release cache and exercises the registry cache.
            val second = numericBundle(saved.copy(bundleId = id + 1000), endpoint = endpoint)
            assertEquals("registry notes", second.fetchLatestReleaseInfo().description)
            assertEquals(if (conflict) 2 else 1, requests.size)
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun clearedDiscoveryRejectsNewNumericLookup() = checkRemovedDiscovery()
    @Test fun clearedDiscoveryRejectsNewRefresh() = checkRemovedDiscovery(refresh = true)
    @Test fun clearedDiscoveryRejectsHydration() = checkRemovedDiscovery(hydrate = true)
    @Test fun firstDiscoveryPublicationWithoutSidecar() = checkRemovedDiscovery(first = true)

    private fun checkRemovedDiscovery(
        refresh: Boolean = false, hydrate: Boolean = false, first: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(346, "https://example.org/346.rvp", version = "v1",
            ownerName = "example", repoName = "patches")
        if (!first) ExternalBundleMetadataStore.write(directory, saved)
        val old = numericBundle(saved, directory)
        if (!first) ExternalBundleMetadataStore.clear(directory)
        val json = JsonPatchBundle("Test", old.uid, null, null, null, null, null, directory,
            "https://example.org/manifest.json", false, true, null, true)
        val history = BundleChangelogStore(directory)
        if (!first) {
            history.write(json.changelogHistoryIdentity(), entries)
        }
        val publisher = "https://github.com/example/patches"
        if (hydrate) {
            val resolved = DiscoveryRegistryMigration(old.endpoint, publisher, null)
            assertTrue(!old.hydrateDiscoveryMetadata(resolved, saved.copy(sourceUrl = publisher), null, null))
        } else {
            val calls = AtomicInteger()
            withRegistry(reply = { calls.incrementAndGet(); lookup(346, "example", "patches") }) {
                val outcome = runCatching {
                    if (refresh) old.fetchLatestReleaseInfo(refresh = true) else old.resolveNumericForge()
                }
                assertEquals(1, calls.get())
                if (first) outcome.getOrThrow() else assertTrue(outcome.exceptionOrNull() is IOException, "$outcome")
            }
        }
        if (first) assertEquals(publisher, ExternalBundleMetadataStore.read(directory)?.sourceUrl) else {
            assertEquals(null, ExternalBundleMetadataStore.read(directory))
            assertEquals(entries, history.read(json.changelogHistoryIdentity()))
        }
    }

    @Test fun obsoleteNumericRetryCannotClaimNewPublisher() = runBlocking {
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(345, "https://example.org/345.rvp", version = "v1",
            ownerName = "example", repoName = "patches")
        ExternalBundleMetadataStore.write(directory, saved)
        val old = numericBundle(saved, directory)
        val fresh = saved.copy(sourceUrl = "https://gitlab.com/example/patches")
        val calls = AtomicInteger()
        withRegistry(reply = {
            val reply = lookup(345, "example", "patches")
            if (calls.incrementAndGet() == 1) reply else reply.replace("github.com", "gitlab.com")
        }) {
            ExternalBundleMetadataStore.write(directory, fresh)
            assertFailsWith<IOException> { old.resolveNumericForge() }
            assertEquals(fresh, ExternalBundleMetadataStore.read(directory))
            assertTrue(old.mayResolveHistoryIdentity())
            val current = numericBundle(fresh, directory)
            assertEquals("v1", current.fetchLatestReleaseInfo(refresh = true).version)
            assertEquals(2, calls.get())
            assertEquals(fresh.sourceUrl, ExternalBundleMetadataStore.read(directory)?.sourceUrl)
        }
    }

    @Test fun equivalentResolutionAllowsNumericHistory() = checkReplacement(347, resolved = true)
    @Test fun lateNumericLatestCannotMarkReplacementHistory() = checkReplacement(348, latest = true, renamed = true)
    @Test fun replacementBlocksLateNumericHistory() = checkReplacement(336)
    @Test fun replacementBlocksLateNumericLatest() = checkReplacement(337, latest = true)
    @Test fun replacementFollowsEarlyNumericHistory() = checkReplacement(338, early = true)
    @Test fun equivalentReplacementAllowsNumericHistory() = checkReplacement(339, equivalent = true)
    @Test fun numericResolutionKeepsConcurrentIcons() = checkReplacement(340, icons = true)
    @Test fun selectionBlocksLateNumericHistory() = checkReplacement(341, selection = true)

    private fun checkReplacement(
        id: Int, latest: Boolean = false, early: Boolean = false, equivalent: Boolean = false,
        icons: Boolean = false, selection: Boolean = false, resolved: Boolean = false, renamed: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val saved = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v1",
            ownerName = "example", repoName = "patches")
        ExternalBundleMetadataStore.write(directory, saved)
        val old = numericBundle(saved, directory)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val github = "https://github.com/example/patches"
        val gitlab = "https://gitlab.com/example/patches"
        withRegistry(reply = {
            calls.incrementAndGet()
            started.complete(Unit)
            check(release.await(15, TimeUnit.SECONDS))
            lookup(id, "example", "patches")
        }) {
            val pending = async(Dispatchers.IO) {
                try {
                    if (latest) old.fetchLatestReleaseInfo(refresh = true) else old.resolveNumericForge()
                    true
                } catch (_: IOException) {
                    false
                }
            }
            try {
                withTimeout(8000) { started.await() }
                if (early) {
                    release.countDown()
                    assertTrue(pending.await())
                    assertEquals(github, ExternalBundleMetadataStore.read(directory)?.sourceUrl)
                }
                val replacement = when {
                    selection -> saved.copy(isPrerelease = true, pendingDiscoveryEndpoint = old.endpoint)
                    resolved -> saved.copy(sourceUrl = github)
                    renamed -> saved.copy(sourceUrl = "https://gitlab.com/new/files", ownerName = "new", repoName = "files")
                    equivalent -> saved.copy()
                    icons -> saved.copy(iconUrl = "https://example.org/icon.png", ownerAvatarUrl = "https://example.org/avatar.png")
                    else -> saved.copy(sourceUrl = gitlab)
                }
                if (icons) ExternalBundleMetadataStore.updateIcons(directory, saved, replacement.iconUrl, replacement.ownerAvatarUrl)
                else ExternalBundleMetadataStore.write(directory, replacement)
                val live = numericBundle(replacement, directory)
                assertEquals(old.uid, live.uid)
                assertEquals(old.endpoint, live.endpoint)
                release.countDown()
                val completed = pending.await()
                assertTrue(!directory.resolve("changelog_history_verified_path").exists(), "Unexpected history marker")
                val expected = if (equivalent || icons || resolved) replacement.copy(sourceUrl = github) else replacement
                val disk = requireNotNull(ExternalBundleMetadataStore.read(directory))
                assertEquals(expected, disk)
                val cold = numericBundle(disk, directory)
                assertEquals(1, calls.get())
                if (equivalent || icons || resolved) {
                    assertTrue(completed)
                    assertEquals(old.changelogOrigin(), cold.changelogOrigin())
                } else {
                    assertEquals(live.changelogOrigin(), cold.changelogOrigin())
                    if (!early) assertTrue(!completed)
                }
            } finally {
                release.countDown()
            }
        }
    }


    @Test fun lateNumericHistoryCannotReplaceMigration() = checkLookupMigration(161)
    @Test fun numericHistoryBeforeMigrationSavesForge() = checkLookupMigration(162, lookupFirst = true)
    @Test fun lateNumericRefreshCannotReplaceMigration() = checkLookupMigration(163, refresh = true)
    @Test fun latePartialHistoryCannotReplaceMigration() = checkLookupMigration(164, partial = true)

    private fun checkLookupMigration(
        id: Int, lookupFirst: Boolean = false, refresh: Boolean = false, partial: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val endpoint = "https://$host/api/v1/bundle/$id"
        val saved = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v1",
            ownerName = if (partial) null else "example", repoName = "patches", apiHost = host)
        ExternalBundleMetadataStore.write(directory, saved)
        val old = numericBundle(saved, directory, endpoint)
        val publisher = "https://github.com/example/patches"
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(endpoint)), publisher))
        val registry = saved.copy(bundleId = 900, version = "v9", downloadUrl = "https://example.org/900.rvp",
            ownerName = "example", sourceUrl = publisher, apiHost = ExternalBundlesEndpoints.REGISTRY_HOST)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        withRegistry(reply = {
            started.complete(Unit)
            check(release.await(15, TimeUnit.SECONDS))
            lookup(id, "example", "patches")
        }) {
            val pending = async(Dispatchers.IO) {
                if (refresh) assertEquals("v1", old.fetchLatestReleaseInfo(refresh = true).version)
                else assertEquals("registry notes", old.fetchHistoricalChangelogEntries().single().description)
            }
            try {
                withTimeout(8000) { started.await() }
                if (lookupFirst) {
                    release.countDown()
                    pending.await()
                    assertEquals(publisher, ExternalBundleMetadataStore.read(directory)?.sourceUrl)
                }
                val migrating = numericBundle(saved, directory, endpoint)
                assertTrue(migrating.hydrateDiscoveryMetadata(target, registry, null, target.endpoint))
                val migrated = requireNotNull(ExternalBundleMetadataStore.read(directory))
                fun reopen(value: ExternalBundleMetadata) = ExternalGraphqlPatchBundle(
                    "Test", old.uid, null, null, null, null, null, directory, target.endpoint,
                    false, true, null, true, value
                )
                val live = reopen(migrated)
                val row = PatchProfilePayload.Bundle(old.uid, listOf("Patch"), emptyMap(), sourceEndpoint = endpoint)
                fun mapped(source: ExternalGraphqlPatchBundle) =
                    ProfileSourceIndex(mapOf(old.uid to source)).resolve(row)
                assertEquals(old.uid, mapped(live))
                release.countDown()
                pending.await()
                assertEquals(old.uid, mapped(live), "lost live profile mapping")
                val reopened = requireNotNull(ExternalBundleMetadataStore.read(directory))
                assertEquals(old.uid, mapped(reopen(reopened)))
                assertEquals(registry.copy(numericMigration = NumericDiscoveryMigration(old.uid, endpoint, target.endpoint)), reopened)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun numericNamesAloneDoNotEstablishTheForge() = checkNumericForge(60, latestFirst = true)
    @Test fun historyAloneResolvesTheMissingForge() = checkNumericForge(65, latestFirst = false)

    @Test fun mirrorV1PathCannotSelectChangelogProvider() =
        checkNumericForge(189, true, "https://mirror.example/api/v1/bundle/other/repo/latest")
    @Test fun mirrorV2PathCannotSelectHistoryChannel() =
        checkNumericForge(190, false, "https://mirror.example/api/v2/bundle/other/repo/latest?channel=stable")

    @Test fun mirrorV3PathCannotSelectHistorySource() = checkNumericForge(191, true,
        "https://mirror.example/api/v3/bundle?source_url=https%3A%2F%2Fgithub.com%2Fother%2Frepo&channel=stable")

    private fun checkNumericForge(
        id: Int, latestFirst: Boolean, downloadUrl: String = "https://example.org/$id.rvp"
    ) = runBlocking {
        val github = "https://github.com/example/patches"
        val gitlab = "https://gitlab.com/example/patches"
        val directory = temporary.newFolder()
        val metadata = ExternalBundleMetadata(id, downloadUrl, version = "v1",
            ownerName = "example", repoName = "patches", description = "selected")
        ExternalBundleMetadataStore.write(directory, metadata)
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests += Json.parseToJsonElement(body).jsonObject.getValue("variables").toString()
            lookup(id, "example", "patches").replace(github, gitlab)
        }) {
            val source = numericBundle(metadata, directory)
            assertEquals(null, source.discoveryChangelogRepository(), "Artifact supplied a GitHub repository")
            assertEquals(DiscoveryChangelogOrigin("example", "patches", null, null), source.changelogOrigin())
            if (latestFirst) assertEquals("selected", source.fetchLatestChangelog().asset.description)
            val row = source.fetchHistoricalChangelogEntries().single()
            assertEquals(0, githubLookups.get())
            assertEquals(gitlab, row.pageUrl)
            assertTrue(requests[1].contains(gitlab), "$requests")
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(gitlab, saved.sourceUrl)
            val reopened = numericBundle(saved, directory)
            reopened.fetchLatestChangelog()
            assertEquals(source.changelogHistoryIdentity(), reopened.changelogHistoryIdentity())
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun knownGitHubLatestDoesNotCrossToGitLab() = checkLatestOrigin(61, "github.com", "gitlab.com")
    @Test fun knownGitLabLatestDoesNotCrossToGitHub() = checkLatestOrigin(62, "gitlab.com", "github.com")
    @Test fun legacySummaryRetainsItsKnownOrigin() = checkLatestOrigin(63, "github.com", "gitlab.com", legacy = true)
    @Test fun unresolvedReaderKeepsAuthoritativeLatest() = runBlocking {
        val metadata = ExternalBundleMetadata(103, "https://example.org/103.rvp", version = "v1", ownerName = "example",
            repoName = "patches", sourceUrl = "https://github.com/example/patches", resolvedFromLookup = true,
            isPrerelease = false)
        val calls = AtomicInteger()
        withRegistry(reply = { calls.incrementAndGet(); lookup(103, "example", "patches") }) {
            val fresh = numericBundle(metadata).fetchLatestReleaseInfo(refresh = true)
            assertEquals("registry notes", fresh.description)
            val reader = numericBundle(metadata.copy(ownerName = null, repoName = null, sourceUrl = null))
            val fallback = reader.fetchLatestChangelogAsset()
            assertSame(fresh, fallback.asset)
            assertTrue(fallback.provisional && fallback.discoveryOrigin?.hasNames == true)
            val resolved = numericBundle(metadata).fetchLatestChangelog()
            assertSame(fresh, resolved.asset)
            assertEquals(1, calls.get())
            assertTrue(!resolved.provisional, "Reader demoted a verified latest release")
        }
    }

    @Test fun warmLatestSurvivesSameSourceRead() = checkLatestOrigin(64, "github.com", "github.com")

    private fun checkLatestOrigin(id: Int, from: String, to: String, legacy: Boolean = false) = runBlocking {
        val old = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v4", ownerName = "example",
            repoName = "patches", description = "original", sourceUrl = "https://$from/example/patches",
            resolvedFromLookup = !legacy, isPrerelease = false)
        val current = old.copy(version = "v2", description = "current", sourceUrl = "https://$to/example/patches",
            resolvedFromLookup = false)
        withRegistry(reply = { lookup(id, "example", "patches").replace("github.com", from) }) {
            val warm = numericBundle(old).fetchLatestReleaseInfo()
            assertEquals(if (legacy) "original" else "registry notes", warm.description)
            numericBundle(current.copy(ownerName = null, repoName = null, sourceUrl = null)).fetchLatestChangelogAsset()
            val reopened = numericBundle(current)
            val result = reopened.fetchLatestChangelog()
            if (from == to) assertSame(warm, result.asset) else {
                assertEquals("current", result.asset.description)
                assertEquals("v2", result.asset.version)
                assertEquals(current.sourceUrl, result.asset.pageUrl)
                assertEquals(result.asset, reopened.fetchLatestReleaseInfo())
            }
        }
    }

    @Test fun numericGitLabSourceSurvivesSidecarReload() = runBlocking {
        val url = "https://gitlab.com/group/patches"
        val directory = temporary.newFolder()
        val bundle = numericBundle(ExternalBundleMetadata(57, "https://example.org/57.rvp", version = "v1"), directory)
        withRegistry(reply = { lookup(57, "group", "patches").replace("https://github.com/example/patches", url) }) {
            val row = bundle.fetchHistoricalChangelogEntries().single()
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            numericBundle(saved, directory).fetchLatestChangelog()
            assertEquals(0, githubLookups.get())
            assertEquals(url, saved.sourceUrl)
            assertEquals(url, row.pageUrl)
            assertEquals("registry notes", row.description)
        }
    }

    @Test fun numericHistoryDoesNotShareNotesAcrossForges() = runBlocking {
        val github = "https://github.com/example/patches"
        val gitlab = "https://gitlab.com/example/patches"
        val metadata = ExternalBundleMetadata(59, "https://example.org/59.rvp", version = "v1",
            ownerName = "example", repoName = "patches", sourceUrl = github)
        var url = github
        withRegistry(reply = { lookup(59, "example", "patches").replace(github, url) }) {
            val row = numericBundle(metadata).fetchHistoricalChangelogEntries().single()
            assertEquals("$github/releases/tag/v1", row.pageUrl)
            assertEquals(1, githubLookups.get())
            url = gitlab
            val other = numericBundle(metadata.copy(sourceUrl = gitlab))
            assertEquals(gitlab, other.fetchHistoricalChangelogEntries().single().pageUrl)
            assertEquals(1, githubLookups.get())
        }
    }

    @Test fun coldLegacySelectionDoesNotBecomeResolvedNotes() = runBlocking {
        val directory = temporary.newFolder()
        val metadata = ExternalBundleMetadata(
            58, "https://github.com/mirror/files/58.rvp", version = "v1", description = "mirror notes"
        )
        withRegistry(reply = { lookup(58, "example", "patches") }) {
            // Resolve history without priming the shared latest cache.
            val original = numericBundle(metadata, directory)
            val rows = original.fetchHistoricalChangelogEntries()
            val key = original.changelogHistoryIdentity()
            BundleChangelogStore(directory).write(key, rows)
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertTrue(!saved.resolvedFromLookup)
            val reopened = numericBundle(saved, directory)
            assertEquals(key, reopened.changelogHistoryIdentity())
            val fallback = reopened.fetchLatestChangelog()
            assertEquals("mirror notes", fallback.asset.description)
            assertTrue(fallback.provisional, "Cold mirror summary became authoritative")
            assertTrue(reopened.fetchLatestChangelogAsset().provisional)
            assertEquals(rows, BundleChangelogStore(directory).read(key))
            val fresh = reopened.fetchLatestReleaseInfo(refresh = true)
            assertEquals("registry notes", fresh.description)
            assertEquals(PatchBundleChangelogResult(fresh, discoveryOrigin = reopened.changelogOrigin()),
                reopened.fetchLatestChangelog())
        }
    }

    @Test fun nestedOwnerCannotRedirectLatestToAnotherRepository() = runBlocking {
        val bundle = numericBundle(ExternalBundleMetadata(
            53, "https://example.org/53.rvp", version = "v1",
            ownerName = "mirror/files", repoName = "patches", sourceUrl = "https://github.com/mirror/files"
        ))
        withRegistry(reply = { error("Unexpected registry lookup") }) {
            assertTrue(!bundle.fetchLatestChangelog().hasReleaseBody)
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun nestedOwnerCannotRedirectHistoryToAnotherRepository() = runBlocking {
        val bundle = numericBundle(ExternalBundleMetadata(
            54, "https://github.com/mirror/files/releases/download/v1/54.rvp", version = "v1",
            ownerName = "mirror/files", repoName = "patches"
        ))
        withRegistry(reply = { lookup(54, "mirror/files", "patches") }) {
            val row = bundle.fetchHistoricalChangelogEntries().single()
            assertEquals("registry notes", row.description)
            assertEquals(0, githubLookups.get())
            assertEquals("https://github.com/example/patches", row.pageUrl)
        }
    }

    @Test fun nestedOwnerLatestFirstKeepsRegistryHistory() = checkNestedHistory(111, latestFirst = true)
    @Test fun nestedOwnerRepeatsRegistryHistory() = checkNestedHistory(112)
    @Test fun nestedOwnerReloadsRegistryHistoryAfterExpiry() = checkNestedHistory(113, expire = true)
    @Test fun nestedOwnerReopensRegistryHistory() = checkNestedHistory(114, reopen = true)

    private fun checkNestedHistory(
        id: Int, latestFirst: Boolean = false, expire: Boolean = false, reopen: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val bundle = numericBundle(ExternalBundleMetadata(
            id, "https://github.com/mirror/files/releases/download/v1/$id.rvp", version = "v1",
            ownerName = "mirror/files", repoName = "patches"
        ), directory)
        val source = "https://github.com/example/patches"
        val requests = mutableListOf<String>()
        var notes = "registry notes"
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests += Json.parseToJsonElement(body).jsonObject.getValue("variables").toString()
            lookup(id, "mirror/files", "patches").replace("registry notes", notes)
        }) {
            if (latestFirst) {
                assertTrue(!bundle.fetchLatestChangelog().hasReleaseBody)
            } else {
                assertEquals(notes, bundle.fetchHistoricalChangelogEntries().single().description)
            }
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(source, saved.sourceUrl)
            val reader = if (reopen) numericBundle(saved, directory) else bundle
            assertEquals(bundle.changelogHistoryIdentity(), reader.changelogHistoryIdentity())
            if (expire || reopen) {
                val files = temporary.root.resolve("registry_graphql").listFiles().orEmpty()
                assertTrue(files.isNotEmpty())
                files.forEach { assertTrue(it.setLastModified(1L)) }
                notes = "updated registry notes"
            }
            val row = reader.fetchHistoricalChangelogEntries().single()
            assertEquals(notes, row.description)
            assertEquals(source, row.pageUrl)
            assertEquals(if (expire || reopen) 2 else 1, requests.count { it.contains("\"_eq\":$id") })
            assertTrue(requests.any { it.contains("$source.git") } && requests.none { it.contains("mirror/files") })
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun nestedOwnerCannotShareHistoryWithAnotherSavedPath() = runBlocking {
        val metadata = ExternalBundleMetadata(116, "https://example.org/116.rvp", version = "v1",
            ownerName = "mirror/files", repoName = "patches", sourceUrl = "https://github.com/example/patches")
        val directory = temporary.newFolder()
        val key = numericBundle(metadata, directory).changelogHistoryIdentity()
        val stale = numericBundle(metadata.copy(sourceUrl = "https://github.com/stale/page"), directory)
        BundleChangelogStore(directory).write(key, entries)
        assertEquals(entries, BundleChangelogStore(directory).read(key))
        assertTrue(BundleChangelogStore(directory).read(stale.changelogHistoryIdentity()).isEmpty(),
            "Nested source reopened another saved path")
        val calls = AtomicInteger()
        withRegistry(reply = {
            calls.incrementAndGet()
            lookup(116, "mirror/files", "patches")
        }) {
            assertFailsWith<IOException> { stale.fetchHistoricalChangelogEntries() }
            assertEquals(1, calls.get())
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun nestedOwnerSeparatesWarmLatestByRegistryPath() = runBlocking {
        val metadata = ExternalBundleMetadata(121, "https://example.org/121.rvp", version = "v9",
            ownerName = "mirror/files", repoName = "patches", sourceUrl = "https://github.com/example/patches",
            description = "foreign")
        val first = numericBundle(metadata)
        val current = numericBundle(metadata.copy(sourceUrl = "https://github.com/stale/page", description = "current"))
        withRegistry(reply = { error("Unexpected registry lookup") }) {
            val warm = first.fetchLatestReleaseInfo()
            assertSame(warm, numericBundle(metadata).fetchLatestReleaseInfo())
            assertEquals(null, current.cachedDiscoveryChangelog(warm), "Wrong nested download")
            assertEquals("current", current.fetchLatestChangelog().asset.description)
            assertTrue(first.latestPublicationKey() != current.latestPublicationKey())
            assertSame(warm, first.latestPublishedRelease()?.asset)
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun cloneEndpointReopensLegacyHistoryOffline() = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v3/bundle" +
            "?source_url=https%3A%2F%2Fgithub.com%2Fexample%2Fpatches.git&version=latest&channel=any"
        val metadata = ExternalBundleMetadata(127, "https://example.org/127.rvp", version = "v2",
            ownerName = "example", repoName = "patches.git", sourceUrl = "https://github.com/example/patches.git")
        ExternalBundleMetadataStore.write(directory, metadata)
        // The pre-upgrade key used the literal endpoint component, not a normalized clone name.
        val legacy = "$endpoint|history|owner=example|repo=patches.git|prerelease=null"
        BundleChangelogStore(directory).write(legacy, entries)
        fun reopen() = ExternalGraphqlPatchBundle(
            "Test", 731127, null, null, null, null, null, directory, endpoint,
            false, true, null, true, requireNotNull(ExternalBundleMetadataStore.read(directory))
        )
        assertEquals(entries, BundleChangelogStore(directory).read(reopen().changelogHistoryIdentity()),
            "Legacy clone history")
        for (foreign in listOf("https://github.com/stale/page", "https://gitlab.com/example/patches.git")) {
            ExternalBundleMetadataStore.write(directory, metadata.copy(sourceUrl = foreign))
            assertTrue(BundleChangelogStore(directory).read(reopen().changelogHistoryIdentity()).isEmpty(), foreign)
        }
    }

    @Test fun numericCloneHistorySurvivesOfflineUpgrade() = checkNumericUpgrade(131, "patches.git", "example/patches.git")
    @Test fun mixedCaseGitHubKeepsOfflineHistory() = checkNumericUpgrade(132, "patches", "Example/Patches")

    @Test fun parsedLegacyNumericEndpointsReopenCloneHistory() {
        val host = ExternalBundlesEndpoints.STABLE_HOST
        val store = BundleChangelogStore(temporary.newFolder())
        for (path in listOf("api/v1/bundle/42", "bundles/id?id=42", "bundles/id/?id=42")) {
            val endpoint = "https://$host/$path"
            assertEquals(42, legacyDiscoveryEndpoint(endpoint)?.bundleId)
            val key = "$endpoint|history|owner=example|repo=patches|prerelease=null"
            store.write(key.replace("patches", "patches.git"), entries)
            assertEquals(entries, store.read(key), path)
        }
    }

    @Test fun queryCloneHistorySurvivesOfflineUpgrade() =
        checkNumericUpgrade(145, "patches.git", "example/patches.git", query = true)

    private fun checkNumericUpgrade(
        id: Int, repo: String, path: String, owner: String = "example", query: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val metadata = ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v2",
            ownerName = owner, repoName = repo, sourceUrl = "https://github.com/$path")
        ExternalBundleMetadataStore.write(directory, metadata)
        val endpoint = if (query) "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/bundles/id?id=$id"
            else "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/$id"
        val legacy = "$endpoint|history|owner=$owner|repo=$repo|prerelease=null"
        BundleChangelogStore(directory).write(legacy, entries)
        suspend fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory, endpoint)
            .changelogHistoryIdentity()
        for (foreign in listOf("https://github.com/stale/page", "https://gitlab.com/$path",
            "https://github.com/example/patches.git.git")) {
            val key = numericBundle(metadata.copy(sourceUrl = foreign), directory, endpoint).changelogHistoryIdentity()
            assertTrue(BundleChangelogStore(directory).read(key).isEmpty(), foreign)
        }
        val key = reopen()
        val saved = BundleChangelogStore(directory).read(key)
        assertEquals(entries, saved, if (repo == "patches") "Matching GitHub history" else "Numeric clone history")
        val fresh = PatchBundleChangelogEntry("v2", "new")
        BundleChangelogStore(directory).write(key, mergePatchBundleChangelogs(saved, listOf(fresh), 10))
        ExternalBundleMetadataStore.write(directory, metadata.copy(ownerName = "example", repoName = "patches",
            sourceUrl = "https://github.com/example/patches"))
        assertEquals(key, reopen())
        assertEquals(setOf(fresh, entries.single()), BundleChangelogStore(directory).read(reopen()).toSet())
    }

    @Test fun mixedCaseGitHubKeepsExactRegistryQuery() = runBlocking {
        val saved = "https://github.com/Example/Patches"
        val metadata = ExternalBundleMetadata(133, "https://example.org/133.rvp", version = "v2",
            ownerName = "example", repoName = "patches", sourceUrl = saved)
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests += Json.parseToJsonElement(body).jsonObject.getValue("variables").toString()
            if (requests.size == 1 || (requests.size == 2 && !requests.last().contains("\"$saved\""))) {
                """{"data":{"catalog_generation":"g","bundle":[]}}"""
            } else lookup(133, "example", "patches").replace("https://github.com/example/patches", saved)
        }) {
            val rows = runCatching { numericBundle(metadata).fetchHistoricalChangelogEntries() }
            assertTrue(requests[1].contains("\"$saved\""), "Registry spelling")
            assertEquals("registry notes", rows.getOrThrow().single().description)
            assertEquals(3, requests.size)
            assertEquals(1, githubLookups.get())
        }
    }

    @Test fun mixedCaseGitHubKeepsFreshSummary() = runBlocking {
        val saved = "https://github.com/Example/Patches"
        val bundle = numericBundle(ExternalBundleMetadata(134, "https://example.org/134.rvp", version = "v1",
            ownerName = "example", repoName = "patches", sourceUrl = saved))
        withRegistry(reply = { lookup(134, "example", "patches").replace("https://github.com/example/patches", saved) }) {
            val fresh = bundle.fetchLatestReleaseInfo(refresh = true)
            assertEquals("registry notes", fresh.description)
            assertTrue(!bundle.fetchLatestChangelog().provisional, "Fresh GitHub summary")
            assertTrue(!bundle.hasProvisionalSummary(fresh.copy(pageUrl = "$saved/releases/tag/v1")))
            for (foreign in listOf("$saved-other", "$saved.git.git", "$saved/extra", "https://gitlab.com/Example/Patches")) {
                assertTrue(bundle.hasProvisionalSummary(fresh.copy(pageUrl = foreign)), foreign)
            }
        }
    }

    @Test fun cloneAliasesShareHistoryIdentity() = runBlocking {
        val metadata = ExternalBundleMetadata(122, "https://example.org/122.rvp", version = "v1",
            ownerName = "example", repoName = "patches", sourceUrl = "https://gitlab.com/example/patches")
        val source = numericBundle(metadata)
        val alias = numericBundle(metadata.copy(repoName = "patches.git", sourceUrl = "${metadata.sourceUrl}.git"))
        assertEquals(source.changelogHistoryIdentity(), alias.changelogHistoryIdentity(), "Clone identity")
        assertTrue(source.changelogOrigin().matches(alias.changelogOrigin()))
        for (repo in listOf(".git", "..git", "...git", "patches.git.git", "nested/patches.git")) {
            val unsafe = numericBundle(metadata.copy(repoName = repo))
            assertTrue(!unsafe.changelogOrigin().matches(alias.changelogOrigin()), repo)
        }
    }

    private fun nestedMetadata(id: Int, source: String = "https://github.com/example/patches") =
        ExternalBundleMetadata(id, "https://example.org/$id.rvp", version = "v1",
            ownerName = "mirror/files", repoName = "patches", sourceUrl = source, description = "registry notes")

    @Test fun confirmedNestedPublicationSupersedesStaleSummary() = runBlocking {
        val directory = temporary.newFolder()
        val bundle = numericBundle(nestedMetadata(128), directory)
        val key = bundle.changelogHistoryIdentity()
        BundleChangelogStore(directory).write(key, entries)
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            requests += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            lookup(128, "mirror/files", "patches")
        }) {
            val fresh = bundle.fetchLatestReleaseInfo(refresh = true)
            val latest = bundle.fetchLatestChangelog()
            assertSame(fresh, latest.asset)
            assertEquals("registry notes", fresh.description)
            assertTrue(requests.single().contains("\"_eq\":128"))
            assertEquals(0, githubLookups.get())
            assertTrue(bundle.hasProvisionalSummary(fresh.copy(pageUrl = "https://github.com/stale/page")))
            assertTrue(!latest.provisional && !latest.hasReleaseBody, "Confirmed registry summary")
            assertTrue(!bundle.hasProvisionalSummary(fresh.copy(pageUrl = "http://github.com/Example/Patches.git/")))
            val stored = BundleChangelogStore(directory).read(bundle.changelogHistoryIdentity())
            assertEquals(entries, stored)
            val incoming = PatchBundleChangelogEntry.fromAsset(latest.asset)
            assertEquals("registry notes", mergePatchBundleChangelogs(stored, listOf(incoming), 10).single().description)
        }
    }

    @Test fun nestedOwnerConfirmsCloneAliasAfterReopen() = runBlocking {
        val source = "https://github.com/example/patches"
        val directory = temporary.newFolder()
        ExternalBundleMetadataStore.write(directory, nestedMetadata(123, "$source.git/"))
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests += Json.parseToJsonElement(body).jsonObject.getValue("variables").toString()
            lookup(123, "mirror/files", "patches")
        }) {
            val reader = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory)
            val row = reader.fetchHistoricalChangelogEntries().single()
            assertEquals("registry notes", row.description)
            assertEquals(source, row.pageUrl)
            assertEquals(1, requests.count { it.contains("\"_eq\":123") })
            assertTrue(requests.any { it.contains("\"$source\"") && it.contains("\"$source.git/\"") })
            assertTrue(requests.none { it.contains("mirror/files") })
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun nestedOwnerSharesWarmCloneAlias() = runBlocking {
        val metadata = nestedMetadata(124)
        val first = numericBundle(metadata)
        val alias = numericBundle(metadata.copy(sourceUrl = "${metadata.sourceUrl}.git/"))
        withRegistry(reply = { error("Unexpected registry lookup") }) {
            val warm = first.fetchLatestReleaseInfo()
            assertSame(warm, alias.fetchLatestReleaseInfo(), "Warm alias")
            assertEquals(first.latestPublicationKey(), alias.latestPublicationKey())
            assertTrue(first.changelogOrigin().matches(alias.changelogOrigin()))
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun nestedOwnerSharesDiskCloneAlias() = runBlocking {
        val directory = temporary.newFolder()
        val metadata = nestedMetadata(125)
        val key = numericBundle(metadata, directory).changelogHistoryIdentity()
        BundleChangelogStore(directory).write(key, entries)
        for (source in listOf("${metadata.sourceUrl}.git/", "http://github.com/Example/Patches.git")) {
            val reader = numericBundle(metadata.copy(sourceUrl = source), directory)
            assertEquals(entries, BundleChangelogStore(directory).read(reader.changelogHistoryIdentity()), "Disk alias")
        }
    }

    @Test fun nestedOwnerRejectsRepeatedCloneAlias() = runBlocking {
        val source = "https://github.com/example/patches.git.git"
        val invalid = numericBundle(nestedMetadata(126, source))
        val valid = numericBundle(nestedMetadata(126))
        assertTrue(!invalid.changelogOrigin().matches(valid.changelogOrigin()))
        assertTrue(invalid.changelogHistoryIdentity() != valid.changelogHistoryIdentity())
        val calls = AtomicInteger()
        withRegistry(reply = {
            calls.incrementAndGet()
            lookup(126, "mirror/files", "patches").replace("https://github.com/example/patches", source)
        }) {
            assertFailsWith<IOException>("Unsafe alias") { invalid.fetchHistoricalChangelogEntries() }
            assertEquals(1, calls.get())
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun nestedOwnerRejectsUnconfirmedSidecar() = runBlocking {
        val metadata = ExternalBundleMetadata(115, "https://example.org/115.rvp", version = "v1",
            ownerName = "mirror/files", repoName = "patches", sourceUrl = "https://github.com/example/patches")
        val calls = AtomicInteger()
        withRegistry(reply = {
            calls.incrementAndGet()
            lookup(115, "different/files", "patches")
        }) {
            assertFailsWith<IOException> { numericBundle(metadata).fetchHistoricalChangelogEntries() }
            assertEquals(1, calls.get())
            assertEquals(0, githubLookups.get())
        }
    }

    @Test fun missingOwnerRetriesIncompleteHistory() = checkIncompleteHistory(257, missingOwner = true)
    @Test fun missingRepoRetriesIncompleteHistory() = checkIncompleteHistory(258, missingOwner = false)
    @Test fun missingBothRetriesIncompleteHistory() = checkIncompleteHistory(259, missingOwner = true, both = true)

    @Test fun reopenedSourceRetriesIncompleteHistory() = checkIncompleteHistory(260, missingOwner = false, restart = true)

    private fun checkIncompleteHistory(
        id: Int, missingOwner: Boolean, both: Boolean = false, restart: Boolean = false
    ) = runBlocking {
        val directory = temporary.newFolder()
        val selected = ExternalBundleMetadata(id, "https://example.org/selected.rvp", version = "v9",
            ownerName = if (missingOwner) null else "example", repoName = if (missingOwner && !both) "patches" else null,
            sourceUrl = if (missingOwner && !both) "https://github.com/example/patches" else null)
        ExternalBundleMetadataStore.write(directory, selected)
        fun reopen() = numericBundle(requireNotNull(ExternalBundleMetadataStore.read(directory)), directory)
        val source = reopen()
        val initial = source.changelogHistoryIdentity()
        val ids = AtomicInteger()
        val history = AtomicInteger()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val where = Json.parseToJsonElement(body).jsonObject.getValue("variables").jsonObject["where"]?.jsonObject
            if (where?.get("id")?.jsonObject?.containsKey("_eq") == true) {
                if (ids.incrementAndGet() == 1) lookup(id, if (missingOwner) "" else "example", if (missingOwner) "patches" else "")
                else lookup(id, "example", "patches")
            } else {
                history.incrementAndGet()
                lookup(id, "example", "patches")
            }
        }) {
            val failed = runCatching { source.fetchHistoricalChangelogEntries() }
            assertEquals(1, ids.get())
            assertEquals(0, history.get())
            assertEquals(0, githubLookups.get())
            assertEquals(initial, source.changelogHistoryIdentity())
            assertEquals(selected, ExternalBundleMetadataStore.read(directory))
            val reader = if (restart) reopen() else source
            val retry = reader.fetchHistoricalChangelogEntries()
            assertEquals(2, ids.get(), "Retry reused the incomplete ID response")
            assertTrue(failed.exceptionOrNull() is IOException, "Incomplete history must offer Retry")
            assertEquals("registry notes", retry.single().description)
            assertEquals(2, history.get())
            val reopened = reopen()
            assertTrue(!reopened.mayResolveHistoryIdentity())
            assertEquals(reader.changelogHistoryIdentity(), reopened.changelogHistoryIdentity())
            assertEquals(retry, reopened.fetchHistoricalChangelogEntries())
            assertEquals(2, ids.get())
        }
    }

    @Test fun partialOwnerUsesBothLookupFields() = checkPartialSource(45, "old", null)
    @Test fun partialSourceDoesNotReuseAnOldRegistryUrl() =
        checkPartialSource(50, "old", null, sourceUrl = "https://github.com/old/patches")
    @Test fun partialRepoUsesBothLookupFields() = checkPartialSource(46, null, "old")
    @Test fun repoOnlyLookupCannotCompleteOldOwner() = checkPartialSource(47, "old", null, "", "patches")
    @Test fun ownerOnlyLookupCannotCompleteOldRepo() = checkPartialSource(48, null, "old", "example", "")

    private fun checkPartialSource(
        id: Int, owner: String?, repo: String?, newOwner: String = "example", newRepo: String = "patches",
        sourceUrl: String? = null
    ) = runBlocking {
        val metadata = ExternalBundleMetadata(
            id, "https://example.org/$id.rvp", version = "v1", ownerName = owner, repoName = repo, sourceUrl = sourceUrl
        )
        val directory = temporary.newFolder()
        val bundle = numericBundle(metadata, directory)
        ExternalBundleMetadataStore.write(directory, metadata)
        val initial = bundle.changelogHistoryIdentity()
        val requests = mutableListOf<String>()
        withRegistry(reply = { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests += Json.parseToJsonElement(body).jsonObject.getValue("variables").toString()
            lookup(id, newOwner, newRepo)
        }) {
            val notes = runCatching { bundle.fetchHistoricalChangelogEntries() }
            if (newOwner.isBlank() || newRepo.isBlank()) {
                assertEquals(1, requests.size)
                assertTrue(notes.exceptionOrNull() is IOException, "Expected retryable incomplete history")
                assertEquals(initial, bundle.changelogHistoryIdentity())
                assertEquals(metadata, ExternalBundleMetadataStore.read(directory))
                assertEquals(0, githubLookups.get())
            } else {
                assertTrue(requests.any { it.contains("example") && it.contains("patches") }, "Missing resolved pair")
                assertTrue(requests.none { it.contains("old") })
                assertEquals("registry notes", notes.getOrThrow().single().description)
                assertTrue(bundle.changelogHistoryIdentity().contains("|owner=example|repo=patches|"))
                val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
                assertEquals(newOwner, saved.ownerName)
                assertEquals(newRepo, saved.repoName)
                assertTrue(saved.sourceUrl == null || saved.sourceUrl == "https://github.com/example/patches")
            }
        }
    }

    @Test fun latestLookupDoesNotCombineIncompleteSources() = runBlocking {
        val directory = temporary.newFolder()
        val bundle = numericBundle(ExternalBundleMetadata(
            49, "https://example.org/49.rvp", version = "v0", ownerName = "example"
        ), directory)
        withRegistry(reply = { lookup(49, "", "patches") }) {
            assertEquals("v1", bundle.fetchLatestReleaseInfo(refresh = true).version)
            assertTrue(bundle.mayResolveHistoryIdentity())
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertTrue(saved.ownerName.isNullOrBlank() || saved.repoName.isNullOrBlank())
        }
    }

    @Test fun numericHistoryResolvesEachInstanceBeforeSavingNotes() = runBlocking {
        val directory = temporary.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v1/bundle/43"
        fun bundle() = ExternalGraphqlPatchBundle(
            "Test", 731043, null, null, null, null, null, directory, endpoint, false, true, null, true,
            ExternalBundleMetadata(43, "https://example.org/43.rvp", version = "v1", isPrerelease = false)
        )
        val first = bundle()
        val second = bundle()
        val provisional = second.changelogHistoryIdentity()
        withRegistry(reply = {
            """{"data":{"catalog_generation":"g","bundle":[{
                "id":43,"version":"v1","description":"registry notes","download_url":"https://example.org/43.rvp",
                "source":{"url":"https://github.com/example/patches",
                    "source_metadatum":{"owner_name":"example","repo_name":"patches"}}
            }]}}"""
        }) {
            val notes = first.fetchHistoricalChangelogEntries(20)
            assertEquals("registry notes", notes.single().description)
            val resolved = first.changelogHistoryIdentity()
            assertTrue(resolved.contains("|owner=example|repo=patches|"))
            BundleChangelogStore(directory).write(resolved, notes)
            assertEquals(notes, BundleChangelogStore(directory).read(resolved))
            assertEquals(provisional, second.changelogHistoryIdentity())
            val refreshed = second.fetchHistoricalChangelogEntries(20)
            assertEquals(notes, refreshed)
            BundleChangelogStore(directory).write(second.changelogHistoryIdentity(), refreshed)
            assertEquals(notes, BundleChangelogStore(directory).read(resolved))
            assertEquals(resolved, second.changelogHistoryIdentity())
            assertTrue(BundleChangelogStore(directory).read(provisional).isEmpty())
        }
    }

    @Test fun registryFailureWithNoMatchingGitHubReleaseIsRetryable() = runBlocking {
        val thrown = assertFailsWith<APIFailure> {
            loadDiscoveryHistory(20, registry = { APIResponse.Failure(unavailable) }, github = { emptyList() })
        }
        assertSame(unavailable, thrown)
    }

    @Test fun emptyHistoryRequiresTwoSuccessfulReads() = runBlocking {
        assertTrue(loadDiscoveryHistory(20, { APIResponse.Success(emptyList()) }, { emptyList() }).isEmpty())
        assertSame(failure, assertFailsWith<IOException> {
            loadDiscoveryHistory(20, { APIResponse.Success(emptyList()) }, { throw failure })
        })
    }

    @Test fun eitherSourceCanSupplyHistoryWhenTheOtherFails() = runBlocking {
        assertEquals(entries, loadDiscoveryHistory(20, { APIResponse.Failure(unavailable) }, { entries }))
        assertEquals(entries, loadDiscoveryHistory(20, { throw failure }, { entries }))
        assertEquals(entries, loadDiscoveryHistory(20, { APIResponse.Success(entries) }, { throw failure }))
    }

    @Test fun cancellationStopsFallbackAndBackfill() = runBlocking {
        assertFailsWith<CancellationException> {
            loadDiscoveryHistory(20, { throw CancellationException() }, { error("unexpected fallback") })
        }
        assertFailsWith<CancellationException> {
            loadDiscoveryHistory(20, { APIResponse.Success(entries) }, { throw CancellationException() })
        }
        Unit
    }
}
