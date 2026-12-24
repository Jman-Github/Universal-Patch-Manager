package app.universal.patch.manager.network.api

import app.universal.patch.manager.domain.bundles.ExternalBundleMetadata
import app.universal.patch.manager.domain.bundles.ExternalBundleMetadataStore
import app.universal.patch.manager.domain.bundles.ExternalGraphqlPatchBundle
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.bundles.toExternalBundleMetadata
import app.universal.patch.manager.network.dto.ExternalBundleSnapshot
import app.universal.patch.manager.network.dto.HistoricalRelease
import app.universal.patch.manager.network.service.BundleHttp
import app.universal.patch.manager.network.service.CatalogRequestPolicy
import app.universal.patch.manager.network.service.HttpService
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.network.utils.getOrNull
import app.universal.patch.manager.network.utils.getOrThrow
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class RegistryRefreshTest {
    @get:Rule val temporary = TemporaryFolder()
    private val source = "https://github.com/example/patches"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val environment = object : CatalogEnvironment {
        override val cacheDir get() = temporary.root
        override fun getString(id: Int, vararg args: Any) = "message $id ${args.joinToString()}"
        override fun networkWarningMessage(error: Throwable): String? = null
    }
    private data class Reply(val body: String, val status: Int = 200, val retryAfter: String? = null,
                             val timeout: Boolean = false, val generation: String? = null,
                             val stale: Boolean = false)
    private val replies = ConcurrentLinkedQueue<Reply>()
    private val requests = ConcurrentLinkedQueue<JsonObject>()
    private val queries = ConcurrentLinkedQueue<String>()
    private val artifacts = mutableMapOf<String, ByteArray>()
    private val rateLimited = ConcurrentLinkedQueue<String>()
    private val downloads = ConcurrentLinkedQueue<String>()
    private lateinit var client: HttpClient
    private lateinit var api: ExternalBundlesApi
    private fun newApi() = ExternalBundlesApi(HttpService(json, client, guardedClient = client), environment)

    @Before fun setup() {
        client = HttpClient(OkHttp) {
            engine {
                addInterceptor { chain ->
                    val request = chain.request()
                    if (request.method != "POST") {
                        val url = request.url.toString()
                        val data = artifacts.getValue(url)
                        // HttpService can probe bytes=0-0 before the actual download.
                        if (request.method == "GET" && request.header("Range") != "bytes=0-0") downloads += url
                        if (rateLimited.remove(url)) {
                            return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                                .code(429).message("busy").header("Retry-After", "0")
                                .body("".toResponseBody(null)).build()
                        }
                        return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK").header("Content-Length", data.size.toString())
                            .body(data.toResponseBody(null)).build()
                    }
                    val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                    val payload = json.parseToJsonElement(body).jsonObject
                    queries += payload.getValue("query").jsonPrimitive.content
                    requests += payload.getValue("variables").jsonObject
                    val reply = replies.poll() ?: Reply("unexpected request", 400)
                    if (reply.timeout) throw java.net.SocketTimeoutException("catalog read timed out")
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(reply.status).message("registry").header("Content-Type", "application/json")
                        .apply {
                            reply.retryAfter?.let { header("Retry-After", it) }
                            reply.generation?.let { header("X-Catalog-Generation", it) }
                            if (reply.stale) header("X-Catalog-Stale", "1")
                        }
                        .body(reply.body.toResponseBody(null)).build()
                }
            }
        }
        api = newApi()
        startKoin { modules(module {
            single { api }
            single { HttpService(json, client, guardedClient = client, retryWarning = {}) }
            single { BundleHttp(get()) }
        }) }
    }

    @After fun teardown() {
        stopKoin()
        client.close()
    }

    private fun row(id: Int, url: String? = "$source/$id.rvp") = buildJsonObject {
        put("id", id); put("version", "v$id"); put("source", buildJsonObject { put("url", source) })
        if (url != null) put("download_url", url)
        put("file_hash", "sha256:" + "bc".repeat(32))
    }

    // A real latest index has at most one release per source and channel.
    private fun catalogRow(id: Int) = JsonObject(row(id) +
        ("source" to buildJsonObject { put("url", "$source-$id") }))

    private fun page(rows: List<JsonObject>, generation: String = "g") = Reply(
        """{"data":{"catalog_generation":"$generation","bundle":${JsonArray(rows)}}}"""
    )
    private fun sourcePage(rows: List<JsonObject>, generation: String = "g") = Reply(
        """{"data":{"catalog_generation":"$generation","source":[{"bundles":${JsonArray(rows)}}]}}"""
    )

    private fun bundle(installed: Boolean = true, exact: String? = null): ExternalGraphqlPatchBundle {
        val metadata = ExternalBundleMetadata(1, "$source/1.rvp", "$source/1.sig", "v1",
            sourceUrl = source, apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, isPrerelease = false)
        val dir = temporary.newFolder()
        ExternalBundleMetadataStore.write(dir, metadata)
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, false)!!
        return ExternalGraphqlPatchBundle("Test", uid.incrementAndGet(), null, null, null, "v1", null,
            dir, exact ?: endpoint, false, true, null, true, metadata).also {
            if (installed) it.patchesJarFile.writeText("installed")
        }
    }

    private fun installedPreview(channel: Boolean? = null): ExternalGraphqlPatchBundle {
        val version = "4.4.0-dev.2"
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, channel)!!
        val metadata = ExternalBundleMetadata(1, "$source/1.rvp", version = version,
            sourceUrl = source, apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, isPrerelease = channel)
        return ExternalGraphqlPatchBundle("Test", uid.incrementAndGet(), null, null, null, version, null,
            temporary.newFolder(), endpoint, true, true, null, true, metadata).also {
            it.patchesJarFile.writeBytes(archive(version))
        }
    }

    private suspend fun remainingStable(bundle: ExternalGraphqlPatchBundle): app.universal.patch.manager.network.dto.ReVancedAsset {
        replies += sourcePage(listOf(JsonObject(row(2) + ("version" to JsonPrimitive("4.3.0")))))
        return bundle.fetchLatestReleaseInfo(refresh = true).also { assertEquals("4.3.0", it.version) }
    }

    private fun browsePage(ids: IntRange, generation: String = "gen", stale: Boolean = false) =
        Reply("""{"data":{"bundle":${JsonArray(ids.map(::catalogRow))}}}""", generation = generation, stale = stale)

    @Test fun browseUsesGenerationHeaderButLookupStaysStrict() = runBlocking {
        replies += browsePage(1..2)
        val result = api.getBundles().getOrThrow()
        assertEquals("gen", result.catalogGeneration)
        assertFalse("catalog_generation" in queries.first())
        replies += page(listOf(row(1)))
        api.getBundleById(1, forceRefresh = true).getOrThrow()
        assertTrue("catalog_generation" in queries.last())
    }

    @Test fun staleBrowseCannotReplaceCompleteIndex() = runBlocking {
        replies += page(listOf(row(1)), "saved")
        api.getBundles().getOrThrow()
        replies += page(listOf(row(2)), "old").copy(stale = true, generation = "old")
        assertIs<APIResponse.Failure<*>>(api.getBundles(forceRefresh = true))
        assertEquals(1, newApi().savedBundles(CatalogFilters())!!.single().bundleId)
    }

    @Test fun conflictingBrowseGenerationRejected() = runBlocking {
        replies += page(listOf(row(1)), "old").copy(generation = "different")
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertNull(newApi().savedBundles(CatalogFilters()))
        replies += browsePage(3..3)
        assertEquals(3, api.getBundles().getOrThrow().bundles.single().bundleId)
        assertEquals(2, requests.size)
    }

    @Test fun overloadedPageResumesAtSameOffset() = runBlocking {
        replies += page((1..100).map(::catalogRow))
        replies += Reply("""{"code":"D1_OVERLOADED"}""", 503, "1")
        replies += page(listOf(catalogRow(101)))
        val start = System.nanoTime()
        api.getBundles(forceRefresh = true).getOrThrow()
        assertTrue(System.nanoTime() - start >= 1_000_000_000L)
        assertEquals(listOf("0", "100", "100"), requests.map { it.getValue("offset").toString() })
        assertEquals(101, newApi().savedBundles(CatalogFilters())!!.size)
    }

    @Test fun oversizedIndexPageShrinksWithoutRestart() = runBlocking {
        replies += page((1..100).map(::catalogRow))
        replies += Reply("""{"code":"response_too_large"}""", 422)
        replies += page((101..150).map(::catalogRow))
        replies += page(listOf(catalogRow(151)))
        api.getBundles().getOrThrow()
        assertEquals(listOf("100", "100", "50", "50"), requests.map { it.getValue("limit").toString() })
        assertEquals(listOf("0", "100", "100", "150"), requests.map { it.getValue("offset").toString() })
        assertEquals(151, newApi().savedBundles(CatalogFilters())!!.size)
    }

    @Test fun resolverBudgetReducesIndexPage() = runBlocking {
        replies += Reply("""{"errors":[{"message":"Query exceeds database budget"}]}""")
        replies += page(listOf(row(1)))
        api.getBundles().getOrThrow()
        assertEquals(listOf("100", "50"), requests.map { it.getValue("limit").toString() })
    }

    @Test fun unsupportedIndexFilterDoesNotFanOut() = runBlocking {
        replies += Reply("""{"error":"Historical query uses an unsupported filter or ordering"}""", 422)
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertEquals(1, requests.size)
    }

    @Test fun sourcesRetryAtSameOffset() = runBlocking {
        replies += Reply("busy", 503, "1")
        replies += sources(1..2, "sources")
        assertEquals(2, api.getSources().getOrThrow().size)
        assertEquals(requests.first(), requests.last())
        assertEquals(2, requests.size)
    }

    @Test fun unfilteredAppsRecoverAfterOverload() = runBlocking {
        replies += Reply("busy", 503, "1")
        replies += Reply("""{"data":{"catalog_generation":"g","packages":[]}}""")
        assertEquals("g", api.getAppsPage(CatalogFilters(release = "all"), 0).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
    }

    @Test fun malformedAppsScopeShapeFailsAndIsNotCached() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[{"package_name":"com.example.app","app_name":"App","bundles":[{"bundle_id":"b1","versions":[],"unrestricted":true}]}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g1","bundle":[{"catalog_id":null}]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(filters, 0, forceRefresh = true))
        replies += Reply("""{"data":{"catalog_generation":"g1","bundle":[{"catalog_id":"b1"}]}}""")
        val page = clientApi.getAppsPage(filters, 0).getOrThrow()
        assertEquals(listOf("com.example.app"), page.apps.map { it.name })
        assertEquals(3, requests.size)
    }

    @Test fun foreignAppsMatchIsRejectedAndNotCached() = runBlocking {
        val filters = CatalogFilters(release = "release")
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[{"package_name":"com.example.app","app_name":"App","bundles":[{"bundle_id":"b1","versions":[],"unrestricted":true}]}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g1","m0":[{"catalog_id":"b2"}]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(filters, 0, forceRefresh = true))
        replies += Reply("""{"data":{"catalog_generation":"g1","m0":[{"catalog_id":"b1"}]}}""")
        val page = clientApi.getAppsPage(filters, 0).getOrThrow()
        assertEquals(listOf("com.example.app"), page.apps.map { it.name })
        assertEquals(3, requests.size)
    }

    @Test fun malformedAppsMatchShapeFailsAndIsNotCached() = runBlocking {
        val filters = CatalogFilters(release = "release")
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[{"package_name":"com.example.app","app_name":"App","bundles":[{"bundle_id":"b1","versions":[],"unrestricted":true}]}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g1","m0":[{"catalog_id":null}]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(filters, 0, forceRefresh = true))
        replies += Reply("""{"data":{"catalog_generation":"g1","m0":[{"catalog_id":"b1"}]}}""")
        val page = clientApi.getAppsPage(filters, 0).getOrThrow()
        assertEquals(listOf("com.example.app"), page.apps.map { it.name })
        assertEquals(3, requests.size)
    }

    @Test fun limitedHistoryRejectsRepeatedPages() = runBlocking {
        val rows = (1..100).map { dated(it, "2025-01-01T00:00:00Z") }
        replies += page(rows)
        replies += page(rows)
        replies += page(emptyList())
        assertIs<APIResponse.Failure<*>>(api.getBundleHistory("example", "patches", limit = 150, includeReleaseNotes = false))
        assertEquals(2, requests.size)
    }

    @Test fun filteredAppsShrinkOversizedIndex() = runBlocking {
        replies += Reply("""{"code":"response_too_large"}""", 422)
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[]}}""")
        assertEquals("g", api.getAppsPage(CatalogFilters(), 0).getOrThrow().catalogGeneration)
        assertEquals(listOf("100", "50"), requests.map { it.getValue("limit").toString() })
    }

    @Test fun filteredAppsRegrowIndexPageAfterShrink() = runBlocking {
        fun apps(start: Int, count: Int, bundle: String) = (start until start + count).joinToString(",") {
            """{"package_name":"org.app$it","bundles":[{"bundle_id":"$bundle","unrestricted":true}]}"""
        }
        replies += Reply("""{"code":"response_too_large"}""", 422)
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[${apps(0, 50, "miss")}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","m0":[]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[${apps(50, 100, "hit")}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","m0":[{"catalog_id":"hit"}]}}""")
        val page = newApi().getAppsPage(CatalogFilters(release = "latest"), 0, forceRefresh = true).getOrThrow()
        assertEquals(30, page.apps.size)
        assertEquals(listOf("100", "50", "100"), requests
            .filter { it.containsKey("offset") && it.containsKey("limit") }
            .map { it.getValue("limit").jsonPrimitive.content })
    }

    @Test fun stalePreviewDoesNotSeedACleanInstall() = runBlocking {
        replies += browsePage(1..2, stale = true)
        var preview: ExternalBundlesPage? = null
        assertIs<APIResponse.Failure<*>>(api.getBundles(onPreview = { preview = it }))
        assertEquals(2, preview?.bundles?.size)
        assertNull(newApi().savedBundles(CatalogFilters()))
    }

    @Test fun browsePreviewPrecedesSecondRequestAndIsNotSavedOnFailure() = runBlocking {
        replies += browsePage(1..100)
        replies += Reply("unsupported", 422)
        var count = 0
        val result = api.getBundles(onPreview = {
            assertEquals(1, requests.size)
            assertEquals(30, it.bundles.size)
            count++
        })
        assertIs<APIResponse.Failure<*>>(result)
        assertEquals(1, count)
        assertNull(newApi().savedBundles(CatalogFilters()))
    }

    @Test fun oversizedSingleRecordStopsAtOne() = runBlocking {
        repeat(10) { replies += Reply("""{"code":"response_too_large"}""", 422) }
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertEquals(listOf(100, 50, 25, 13, 7, 4, 2, 1), requests.map { it.getValue("limit").toString().toInt() })
    }

    @Test fun longCooldownDoesNotBlockOtherHostsOrRetryEarly() = runBlocking {
        replies += Reply("busy", 503, "90")
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertIs<APIResponse.Failure<*>>(api.getBundles(forceRefresh = true))
        assertEquals(1, requests.size)
        replies += page(listOf(row(1)))
        assertEquals(1, api.getBundleById(1, ExternalBundlesEndpoints.STABLE_HOST).getOrThrow()?.bundleId)
    }

    private fun d1Busy(seconds: String, code: String = "D1_OVERLOADED") =
        Reply("""{"error":"Catalog request failed; retry shortly","code":"$code"}""", 503, seconds)

    private inner class RetryClock : CatalogEnvironment by environment {
        var now = System.currentTimeMillis()
        val waits = mutableListOf<Long>()
        val registry = ExternalBundlesApi(HttpService(json, client, guardedClient = client), this)
        override fun retryNow() = now
        override fun retryJitter(maxMillis: Long) = maxMillis
        override suspend fun waitForRetry(millis: Long) {
            waits += millis
            now += millis
        }
    }

    @Test fun d1CooldownThenProbeResumesSamePage() = runBlocking {
        val clock = RetryClock()
        replies += browsePage(1..100)
        replies += d1Busy("11")
        repeat(4) { replies += d1Busy("2") }
        replies += browsePage(101..101)
        val notices = mutableListOf<Int>()
        val result = clock.registry.getBundles(onRetry = { notices += it })
        assertEquals(listOf(11, 2, 4, 8, 16), notices)
        assertEquals(listOf(11_200L, 2_200L, 4_200L, 8_200L, 16_200L), clock.waits)
        assertEquals(listOf(0, 100, 100, 100, 100, 100, 100), requests.map { it.getValue("offset").jsonPrimitive.int })
        assertEquals("gen", result.getOrThrow().catalogGeneration)
        assertEquals(101, newApi().savedBundles(CatalogFilters())!!.size)
    }

    @Test fun inheritedCooldownStillLeavesRoomForProbe() = runBlocking {
        val clock = RetryClock()
        replies += d1Busy("11")
        assertIs<APIResponse.Failure<*>>(clock.registry.getBundleById(1))
        repeat(4) { replies += d1Busy("2") }
        replies += browsePage(1..1)
        val notices = mutableListOf<Int>()
        val result = clock.registry.getBundles(onRetry = { notices += it })
        assertEquals(listOf(11, 2, 4, 8, 16), notices)
        assertEquals(1, result.getOrThrow().bundles.single().bundleId)
        assertEquals(6, requests.size)
    }

    @Test fun probeAndCooldownCapsAreIndependent() = runBlocking {
        val clock = RetryClock()
        repeat(4) { replies += d1Busy("3", "D1_TIMEOUT") }
        repeat(5) { replies += d1Busy("1", "D1_UNAVAILABLE") }
        assertIs<APIResponse.Failure<*>>(clock.registry.getBundles())
        assertEquals(listOf(3_200L, 3_200L, 3_200L, 3_200L, 1_200L, 2_200L, 4_200L, 8_200L), clock.waits)
        assertEquals(9, requests.size)
        assertNull(newApi().savedBundles(CatalogFilters()))
        clock.now += 1_000L
        replies += browsePage(1..1)
        assertEquals(1, clock.registry.getBundles().getOrThrow().bundles.single().bundleId)
        assertEquals(10, requests.size)
    }

    @Test fun repeatedCooldownStopsBeforeBudgetRunsOut() = runBlocking {
        val clock = RetryClock()
        repeat(5) { replies += d1Busy("3") }
        assertIs<APIResponse.Failure<*>>(clock.registry.getBundles())
        assertEquals(List(4) { 3_200L }, clock.waits)
        assertEquals(5, requests.size)
    }

    @Test fun d1WaitBudgetIsSharedAcrossPages() = runBlocking {
        val clock = RetryClock()
        replies += d1Busy("11")
        replies += d1Busy("30")
        replies += browsePage(1..100)
        replies += d1Busy("2")
        val notices = mutableListOf<Int>()
        assertIs<APIResponse.Failure<*>>(clock.registry.getBundles(onRetry = { notices += it }))
        assertEquals(listOf(11, 30), notices)
        assertEquals(listOf(11_200L, 30_200L), clock.waits)
        assertEquals(4, requests.size)
        assertNull(newApi().savedBundles(CatalogFilters()))
    }

    @Test fun onlyRegistryD1AdviceExtendsRetries() = runBlocking {
        for (reply in listOf(d1Busy("2").copy(status = 429), d1Busy("2").copy(status = 502),
            d1Busy("2", "OTHER"), Reply("busy", 503, "2"), d1Busy("0"))) {
            val clock = RetryClock()
            val before = requests.size
            repeat(3) { replies += reply }
            assertIs<APIResponse.Failure<*>>(clock.registry.getBundles())
            assertEquals(2, clock.waits.size)
            assertEquals(before + 3, requests.size)
        }
    }

    @Test fun strictLookupDoesNotJoinProbeLoop() = runBlocking {
        val clock = RetryClock()
        replies += d1Busy("11")
        assertIs<APIResponse.Failure<*>>(clock.registry.getBundleById(1))
        assertTrue(clock.waits.isEmpty())
        assertEquals(1, requests.size)
        assertTrue("catalog_generation" in queries.single())
    }

    @Test fun ordinaryRetryAllowanceIsIndependentOfD1Probes() = runBlocking {
        val clock = RetryClock()
        replies += d1Busy("2")
        replies += Reply("busy", 503, "1")
        replies += Reply("busy", 503, "1")
        replies += browsePage(1..1)
        val result = clock.registry.getBundles()
        assertEquals(listOf(2_200L, 1_200L, 1_200L), clock.waits)
        assertEquals(1, result.getOrThrow().bundles.single().bundleId)
        assertEquals(4, requests.size)
    }

    @Test fun retryAfterRejectsSignedNumbers() {
        for (value in listOf("+2", "-0", "-2")) assertNull(parseRetryAfterMillis(value, 0L), value)
    }

    @Test fun retryNoticeMatchesServerDelay() = runBlocking {
        replies += Reply("busy", 503, "1")
        replies += browsePage(1..2)
        val waits = mutableListOf<Int>()
        api.getBundles(onRetry = { waits += it }).getOrThrow()
        assertEquals(listOf(1), waits)
    }

    @Test fun cancelDuringBackoffStopsRetry() = runBlocking {
        replies += Reply("busy", 503, "11")
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val read = async { api.getBundles(onRetry = { started.complete(Unit) }) }
        kotlinx.coroutines.withTimeout(5_000) { started.await() }
        read.cancel()
        read.join()
        assertTrue(read.isCancelled)
        assertEquals(1, requests.size)
        replies += page(listOf(row(1)))
        assertEquals(1, api.getBundleById(1, ExternalBundlesEndpoints.STABLE_HOST).getOrThrow()?.bundleId)
    }

    @Test fun missingHeaderAndMissingBodyGenerationCannotPublish() = runBlocking {
        replies += browsePage(1..2).copy(generation = null)
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertNull(newApi().savedBundles(CatalogFilters()))
        replies += browsePage(3..3)
        assertEquals(3, api.getBundles().getOrThrow().bundles.single().bundleId)
        assertEquals(2, requests.size)
    }

    @Test fun staleLookupCannotDecideAnUpdate(): Unit = runBlocking {
        replies += sourcePage(listOf(row(2))).copy(stale = true)
        assertIs<APIResponse.Failure<*>>(api.getLatestBundleForSource(source, false, forceRefresh = true))
    }

    @Test fun installedHistoryStopsAtRequestedPage() = runBlocking {
        replies += page((1..100).map { dated(it, "2026-01-01T00:00:00Z") })
        replies += page(emptyList())
        val history = api.getBundleHistory("example", "patches", limit = 30, includeReleaseNotes = false).getOrThrow()
        assertEquals(30, history.size)
        assertEquals(2, requests.size)
        assertTrue("_and" in requests.last().getValue("where").jsonObject)
    }

    @Test fun installedHistoryIgnoresMalformedRowsBeyondLimit() = runBlocking {
        val rows = (1..40).map { dated(it, "2026-01-01T00:00:%02dZ".format(it)) }.toMutableList()
        rows[0] = JsonObject(rows[0] - "version")
        replies += page(rows)
        val history = api.getBundleHistory("example", "patches", limit = 30, includeReleaseNotes = false).getOrThrow()
        assertEquals((40 downTo 11).toList(), history.map { it.bundleId })
    }

    @Test fun installedHistoryIncludesLaterFallbackRows() = runBlocking {
        replies += page((1..100).map { dated(it, "2025-01-01T00:00:00Z") })
        replies += page(listOf(installedDated(101, null, "2027-01-01T00:00:00Z")))
        val history = api.getBundleHistory("example", "patches", prerelease = false, limit = 30,
            sourceUrl = source, includeReleaseNotes = false).getOrThrow()
        assertEquals(30, history.size)
        assertEquals(101, history.first().bundleId)
    }

    @Test fun retryAfterDateIsBounded() {
        val now = 1_700_000_000_000L
        assertEquals(86_400_000L, parseRetryAfterMillis("Fri, 31 Dec 9999 23:59:59 GMT", now))
        assertEquals(86_400_000L, parseRetryAfterMillis("86400", now))
        val soon = java.time.ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(now + 3_000L),
            java.time.ZoneOffset.UTC).format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
        assertEquals(3_000L, parseRetryAfterMillis(soon, now))
        assertNull(parseRetryAfterMillis("not-a-date", now))
    }

    @Test fun retryAfterHeaderStillRetriesInstalledHistoryOnce() = runBlocking {
        replies += Reply("busy", 503, "1")
        replies += page(listOf(dated(1, "2026-01-01T00:00:00Z")))
        val history = api.getBundleHistory("example", "patches", limit = 1, sourceUrl = source,
            includeReleaseNotes = false).getOrThrow()
        assertEquals(1, history.single().bundleId)
        assertEquals(2, requests.size)
    }

    @Test fun retryAfterHeaderStillRetriesLookupOnce() = runBlocking {
        replies += Reply("busy", 503, "1")
        replies += sourcePage(listOf(row(2)))
        assertEquals(2, api.getBundleForSource(source, false, "v2").getOrThrow()?.bundleId)
        assertEquals(2, requests.size)
    }

    @Test fun retryAfterHeaderStillRetriesHttp500Browse() = runBlocking {
        replies += Reply("server error", 500, "1")
        replies += browsePage(1..2)
        assertEquals(2, api.getBundles().getOrThrow().bundles.size)
        assertEquals(2, requests.size)
    }

    @Test fun crossChannelLatestCannotAdvertiseRollback() = runBlocking {
        val bundle = installedPreview()
        val older = remainingStable(bundle)
        assertFalse(bundle.isUpdateAvailable(older, forNotification = true), "advertised rollback")
        assertFalse(bundle.isUpdateAvailable(older))
        assertNull(bundle.update())
        assertTrue(downloads.isEmpty())
    }

    @Test fun crossChannelLatestCannotDownloadRollbackByArtifact() = runBlocking {
        val bundle = installedPreview()
        val older = remainingStable(bundle)
        assertFalse(bundle.artifactDiffers(older, "ab".repeat(32)), "digest bypassed rollback check")
        assertFalse(bundle.artifactDiffers(older.copy(fileHash = null), null))
    }

    @Test fun latestRetainsChangedArtifactsAndNewerStableRelease() = runBlocking {
        val bundle = installedPreview()
        val current = remainingStable(bundle).copy(version = "4.4.0-dev.2")
        assertFalse(bundle.isUpdateAvailable(current))
        assertTrue(bundle.artifactDiffers(current, "ab".repeat(32)))
        assertTrue(bundle.isUpdateAvailable(current.copy(version = "4.4.0")))
        assertTrue(bundle.isUpdateAvailable(current.copy(version = "nightly")))
    }

    @Test fun explicitStableSelectionCanReplaceNewerPreview() = runBlocking {
        val bundle = installedPreview(false)
        val selected = remainingStable(bundle)
        assertTrue(bundle.isUpdateAvailable(selected))
        assertTrue(bundle.artifactDiffers(selected, "ab".repeat(32)))
    }

    @Test fun refreshReachesTheNetworkAndKeepsTheNewArtifactTogether() = runBlocking {
        replies += sourcePage(listOf(row(1)))
        replies += sourcePage(listOf(row(2)))
        val bundle = bundle()
        assertEquals("v1", bundle.fetchLatestReleaseInfo().version)
        val fresh = bundle.fetchLatestReleaseInfo(refresh = true)
        assertEquals("v2", fresh.version)
        assertEquals("$source/2.rvp", fresh.downloadUrl)
        assertNull(fresh.signatureDownloadUrl)
        assertTrue(bundle.artifactDiffers(fresh, "ab".repeat(32)))
        assertEquals(fresh, bundle.fetchLatestReleaseInfo())
        assertEquals(2, requests.size)
    }

    private fun archive(version: String): ByteArray = ByteArrayOutputStream().also { output ->
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes.putValue("Version", version)
        }
        JarOutputStream(output, manifest).use { jar ->
            jar.putNextEntry(JarEntry("classes.dex"))
            jar.write(byteArrayOf(1, 2, 3, 4))
            jar.closeEntry()
        }
    }.toByteArray()

    @Test fun refreshedUpdatePublishesOnlyTheSelectedArtifact() = runBlocking {
        val selected = bundle()
        val expected = archive("v2")
        val digest = MessageDigest.getInstance("SHA-256").digest(expected).joinToString("") { "%02x".format(it) }
        artifacts["$source/2.rvp"] = expected
        replies += sourcePage(listOf(JsonObject(row(2) + ("file_hash" to JsonPrimitive(digest)))))
        selected.fetchLatestReleaseInfo(refresh = true)
        assertEquals("v2", selected.update()?.versionSignature)
        assertContentEquals(expected, selected.patchesJarFile.readBytes())
        assertEquals(listOf("$source/2.rvp"), downloads.toList())
        assertEquals(1, requests.size)
        artifacts["$source/3.rvp"] = archive("wrong")
        replies += sourcePage(listOf(row(3)))
        selected.fetchLatestReleaseInfo(refresh = true)
        val failure = assertFailsWith<java.io.IOException> { selected.downloadLatest() }
        assertTrue(failure.message.orEmpty().contains("SHA-256"), failure.javaClass.simpleName)
        assertContentEquals(expected, selected.patchesJarFile.readBytes())
        assertEquals(listOf("$source/2.rvp", "$source/3.rvp"), downloads.toList())
    }

    @Test fun registryManifestWithoutHydrationChecksDigestBeforePublishing() = runBlocking {
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, false)!!
        val url = "$source/selected.rvp"
        val expected = archive("v2")
        val hash = MessageDigest.getInstance("SHA-256").digest(expected).joinToString("") { "%02x".format(it) }
        artifacts[endpoint] = """{"download_url":"$url","created_at":"2026-03-01T11:00:00Z",
            "description":"test","version":"v2","file_hash":"sha256:$hash"}""".toByteArray()
        val selected = JsonPatchBundle("Test", uid.incrementAndGet(), null, null, null, "v1", null,
            temporary.newFolder(), endpoint, false, true, null, true)
        selected.patchesJarFile.writeText("installed")
        assertEquals("sha256:$hash", selected.fetchLatestReleaseInfo().fileHash)
        artifacts[url] = archive("wrong")
        val failure = assertFailsWith<java.io.IOException> { selected.downloadLatest() }
        assertTrue(failure.message.orEmpty().contains("SHA-256"))
        assertEquals("installed", selected.patchesJarFile.readText())
        artifacts[url] = expected
        assertEquals("v2", selected.downloadLatest().versionSignature)
        assertContentEquals(expected, selected.patchesJarFile.readBytes())
    }

    @Test fun repeatingCatalogPageIsNotACompleteSnapshot() = runBlocking {
        val rows = (1..100).map { row(it) }
        replies += page(rows)
        replies += page(rows)
        replies += page(emptyList())
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertNull(api.savedBundles(CatalogFilters()))
        assertEquals(2, requests.size)
    }

    private fun savedSelection(marked: Boolean, preview: Boolean = false): ExternalGraphqlPatchBundle {
        val dir = temporary.newFolder()
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, false)!!
        val url = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, preview)!!
        dir.resolve("external_bundle.json").writeText(buildJsonObject {
            put("bundleId", 1); put("downloadUrl", "$source/1.rvp"); put("version", "v1")
            put("sourceUrl", source); put("apiHost", ExternalBundlesEndpoints.REGISTRY_HOST)
            put("isPrerelease", false); put("iconUrl", "$source/icon.png")
            if (marked) put("pendingDiscoveryEndpoint", endpoint)
        }.toString())
        return ExternalGraphqlPatchBundle("Test", uid.incrementAndGet(), null, null, null, null, null,
            dir, url, true, true, null, true, checkNotNull(ExternalBundleMetadataStore.read(dir)))
    }

    @Test fun upgradeResumesNeverInstalledLegacySelection() = runBlocking {
        val pending = savedSelection(marked = false)
        replies += sourcePage(listOf(row(2)))
        assertEquals("v1", pending.fetchLatestReleaseInfo(refresh = true).version)
        assertTrue(requests.isEmpty())
    }

    @Test fun hydratedLatestUrlDoesNotBecomeAHistoricalSelection() = runBlocking {
        val dir = temporary.newFolder()
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, false)!!
        val id = uid.incrementAndGet()
        replies += sourcePage(listOf(row(1)), "first")
        val first = assertNotNull(api.getBundleForSource(source, false).getOrThrow())
        ExternalBundleMetadataStore.write(dir, first.toExternalBundleMetadata(false))
        fun reopen() = ExternalGraphqlPatchBundle("Test", id, null, 123L, 123L, null, null,
            dir, endpoint, true, true, null, true, checkNotNull(ExternalBundleMetadataStore.read(dir)))
        val initial = reopen()
        assertEquals("v1", initial.fetchLatestReleaseInfo().version)
        assertFailsWith<java.io.IOException> { initial.downloadLatest { throw java.io.IOException("interrupted") } }
        for (next in 2..3) {
            replies += sourcePage(listOf(row(next)), "new$next")
            val retry = reopen()
            assertEquals("v$next", retry.fetchLatestReleaseInfo(refresh = true).version)
            assertEquals("v$next", ExternalBundleMetadataStore.read(dir)?.version)
            assertFalse(retry.patchesJarFile.exists())
        }
        assertEquals(3, requests.size)
    }

    @Test fun upgradeAfterLegacyReloadSeededTheSelectedVersion() = runBlocking {
        val original = savedSelection(marked = false)
        val dir = original.bundleDirectory
        val saved = checkNotNull(ExternalBundleMetadataStore.read(dir))
        // Older reloads copied the sidecar version into Room even without an archive.
        fun reopen(modified: Long) = ExternalGraphqlPatchBundle("Test", original.uid, null,
            123L, modified, saved.version, null, dir, original.endpoint, true, true, null, true, saved)
        replies += sourcePage(listOf(row(2)))
        assertEquals("v1", reopen(123L).fetchLatestReleaseInfo(refresh = true).version)
        assertTrue(requests.isEmpty())
        assertEquals("v2", reopen(456L).fetchLatestReleaseInfo(refresh = true).version)
    }

    @Test fun candidateLookupCannotReplacePendingSelectionOnDisk() = runBlocking {
        val candidate = savedSelection(marked = true, preview = true)
        replies += sourcePage(listOf(dated(2, "2026-01-01T00:00:00Z", true)))
        assertEquals("v2", candidate.fetchLatestReleaseInfo(refresh = true).version)
        assertFailsWith<java.io.IOException> { candidate.downloadLatest {
            // Inspect storage during the request, before a cancellation handler could roll it back.
            val previous = checkNotNull(ExternalBundleMetadataStore.read(candidate.bundleDirectory))
            assertEquals("v1", previous.version)
            assertNotNull(previous.pendingDiscoveryEndpoint)
            throw java.io.IOException("interrupted")
        } }
        assertTrue(downloads.isEmpty())
    }

    @Test fun markerCleanupFailureCannotUndoArchivePublication() = runBlocking {
        val pending = savedSelection(marked = true)
        val selected = archive("v1")
        artifacts["$source/1.rvp"] = selected
        val file = pending.bundleDirectory.resolve("external_bundle.json")
        val result = pending.downloadLatest {
            if (file.isFile) {
                check(file.delete() && file.mkdir())
                file.resolve("busy").writeText("cannot replace")
            }
        }
        assertContentEquals(selected, pending.patchesJarFile.readBytes())
        assertEquals("v1", result.versionSignature)
    }

    @Test fun interruptedDiscoveryImportKeepsSelectionUntilFirstSuccessfulDownload() = runBlocking {
        val dir = temporary.newFolder()
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, false)!!
        val selected = archive("v1")
        val digest = MessageDigest.getInstance("SHA-256").digest(selected).joinToString("") { "%02x".format(it) }
        // Persist the selection as it would be left by a metered first download, then reopen it.
        val file = dir.resolve("external_bundle.json")
        file.writeText(buildJsonObject {
            put("bundleId", 1); put("downloadUrl", "$source/1.rvp"); put("version", "v1")
            put("sourceUrl", source); put("apiHost", ExternalBundlesEndpoints.REGISTRY_HOST)
            put("isPrerelease", false); put("fileHash", digest); put("iconUrl", "$source/icon.png")
            put("pendingDiscoveryEndpoint", endpoint)
        }.toString())
        val id = uid.incrementAndGet()
        fun reopen() = ExternalGraphqlPatchBundle("Test", id, null, null, null, "v1", null,
            dir, endpoint, true, true, null, true, checkNotNull(ExternalBundleMetadataStore.read(dir)))
        replies += sourcePage(listOf(row(2)))
        val pending = reopen()
        assertEquals("v1", pending.fetchLatestReleaseInfo(refresh = true).version)
        assertTrue(requests.isEmpty())
        assertFailsWith<java.io.IOException> { pending.downloadLatest { throw java.io.IOException("offline") } }
        val retry = reopen()
        assertEquals("v1", retry.fetchLatestReleaseInfo(refresh = true).version)
        artifacts["$source/1.rvp"] = selected
        assertEquals("v1", retry.downloadLatest().versionSignature)
        assertContentEquals(selected, retry.patchesJarFile.readBytes())
        assertEquals(listOf("$source/1.rvp"), downloads.toList())
        assertTrue(retry.patchesJarFile.delete())
        assertEquals("v2", reopen().fetchLatestReleaseInfo(refresh = true).version)
        assertEquals(1, requests.size)
    }

    @Test fun explicitRetryOfMissingFileResolvesLatestButFirstImportKeepsSelection() = runBlocking {
        val bundle = bundle(installed = false)
        assertEquals("v1", bundle.fetchLatestReleaseInfo().version)
        assertTrue(requests.isEmpty())
        replies += sourcePage(listOf(row(2)))
        assertEquals("v2", bundle.fetchLatestReleaseInfo(refresh = true).version)
    }

    @Test fun failuresNeverResolveToAnOldNumericIdOrInstalledMetadata() = runBlocking {
        val bundle = bundle()
        replies += Reply("""{"errors":[{"message":"source lookup failed"}]}""")
        replies += page(listOf(row(1)))
        assertFails { bundle.fetchLatestReleaseInfo(refresh = true) }
        assertEquals(1, requests.size)
        assertEquals("installed", bundle.patchesJarFile.readText())
    }

    @Test fun emptyChannelAndMissingArtifactCannotReplaceMetadata() = runBlocking {
        val bundle = bundle()
        for (rows in listOf(emptyList(), listOf(row(2, null)))) {
            replies += sourcePage(rows)
            assertFails { bundle.fetchLatestReleaseInfo(refresh = true) }
            assertEquals("v1", ExternalBundleMetadataStore.read(bundle.bundleDirectory)?.version)
        }
        assertEquals(2, requests.size)
    }

    private fun dated(id: Int, time: String, preview: Boolean = false) = JsonObject(row(id) + mapOf(
        "created_at" to JsonPrimitive(time), "is_prerelease" to JsonPrimitive(preview)
    ))

    @Test fun latestUnderstandsUtcWithoutAnOffset() = runBlocking {
        replies += sourcePage(listOf(dated(1, "2026-10-31T23:59:00"), dated(2, "2026-10-31T23:50:00Z", true)))
        assertEquals(1, api.getLatestBundleForSource(source, null).getOrThrow()?.bundleId)
    }

    @Test fun historyOrdersOffsetlessDatesBeforeLimiting() = runBlocking {
        replies += sourcePage(listOf(dated(1, "2025-01-01T00:00:00"), dated(2, "2026-01-01T00:00:00")))
        val history = api.getBundleHistory("", "", limit = 1, sourceUrl = source, includeReleaseNotes = false)
        assertEquals(2, history.getOrThrow().single().bundleId)
    }

    @Test fun displayOffsetsAndSavedPagesUseUtcOrder() = runBlocking {
        val earlier = dated(1, "2026-11-01T00:30:00+01:00")
        val later = JsonObject(dated(2, "2026-10-31T23:50:00Z") +
            ("source" to buildJsonObject { put("url", "$source-other") }))
        replies += page(listOf(earlier, later))
        val filters = CatalogFilters(sort = "UPDATED_ASC")
        val ids = (0..1).map { offset ->
            api.getBundles(limit = 1, offset = offset, filters = filters).getOrThrow().bundles.single().bundleId
        }
        assertEquals(listOf(1, 2), ids)
        assertEquals(ids, newApi().savedBundles(filters)?.map { it.bundleId })
        assertEquals(ids.reversed(), api.getBundles().getOrThrow().bundles.map { it.bundleId })
    }

    @Test fun latestComparesBothChannelsByReleaseTimeNotId() = runBlocking {
        val preview = dated(3, "2026-11-01T00:30:00+01:00", true)
        val release = dated(9, "2026-10-31T23:50:00Z")
        for ((candidate, winner) in listOf(
            preview to 9, dated(3, "2026-11-01T00:00:00Z", true) to 3,
            dated(3, "2026-10-31T23:50:00Z", true) to 9
        )) {
            replies += sourcePage(listOf(candidate, release))
            val result = api.getLatestBundleForSource(source, null, forceRefresh = true).getOrThrow()
            assertEquals(winner, result?.bundleId)
            assertEquals("$source/$winner.rvp", result?.downloadUrl)
            val request = requests.remove()
            assertTrue(request.getValue("limit").jsonPrimitive.int >= 2)
            assertTrue(JsonPrimitive(source) in request.getValue("source").jsonObject.getValue("url").jsonObject.getValue("_in").jsonArray)
            assertEquals("[{\"id\":\"asc\"}]", request.getValue("order").toString())
        }
    }

    @Test fun scopedReadsDoNotSortTheGlobalHistory() = runBlocking {
        replies += sourcePage(listOf(row(1)))
        assertEquals(1, api.getBundleForSource(source, false, "v1").getOrThrow()?.bundleId)
        replies += sourcePage(listOf(row(2)))
        assertEquals(2, api.getLatestBundleForSource(source, false).getOrThrow()?.bundleId)
        replies += sourcePage(listOf(row(3)))
        assertEquals(3, api.getBundles(filters = CatalogFilters(sourceUrl = source, release = "all"))
            .getOrThrow().bundles.single().bundleId)
        assertTrue(requests.all { "source" in it && "source" !in it.getValue("where").jsonObject })
        replies += page(listOf(row(4)))
        assertEquals(4, api.getBundleById(4).getOrThrow()?.bundleId)
        assertTrue(requests.all { it.getValue("order").toString() == "[{\"id\":\"asc\"}]" })
    }

    @Test fun refreshedPickerUpdatesAllReleasesInMemoryAndOnDisk() = runBlocking {
        val all = CatalogFilters(sourceUrl = source, release = "all")
        replies += sourcePage(listOf(row(1)), "old")
        assertEquals(1, api.getBundles(filters = all).getOrThrow().bundles.single().bundleId)
        replies += sourcePage(listOf(row(2)), "new")
        api.getBundles(filters = all.copy(release = "latest"), forceRefresh = true).getOrThrow()
        replies += sourcePage(listOf(row(1), row(2)), "new")
        val choices = api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false,
            forceRefresh = true).getOrThrow()
        assertTrue(choices.any { it.version == "v2" })
        val ids = listOf(api, newApi()).map { client ->
            client.getBundles(filters = all.copy(version = "v2")).getOrThrow().bundles.map { it.bundleId }
        }
        assertEquals(listOf(listOf(2), listOf(2)), ids)
        assertEquals(3, requests.size)
    }

    @Test fun pickerUsesTheRefreshedAllReleasesIndex() = runBlocking {
        val all = CatalogFilters(sourceUrl = source, release = "all")
        replies += sourcePage(listOf(row(1)), "old")
        api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false).getOrThrow()
        replies += sourcePage(listOf(row(2)), "new")
        api.getBundles(filters = all, forceRefresh = true).getOrThrow()
        val choices = api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false).getOrThrow()
        assertEquals(listOf("v2"), choices.map { it.version })
        assertEquals(2, requests.size)
    }

    private suspend fun switchAfterRefresh(initial: String, refreshed: String, reopen: Boolean) {
        val filters = CatalogFilters(sourceUrl = source, release = initial)
        replies += sourcePage(listOf(row(1)), "old")
        assertEquals(1, api.getBundles(filters = filters).getOrThrow().bundles.single().bundleId)
        replies += sourcePage(listOf(row(2)), "new")
        api.getBundles(filters = filters.copy(release = refreshed), forceRefresh = true).getOrThrow()
        replies += sourcePage(listOf(row(2)), "new")
        val client = if (reopen) newApi() else api
        val result = client.getBundles(filters = filters).getOrThrow()
        assertEquals(listOf(2), result.bundles.map { it.bundleId })
        assertEquals("new", result.catalogGeneration)
        assertEquals(3, requests.size)
        assertEquals(result, newApi().getBundles(filters = filters).getOrThrow())
        assertEquals(3, requests.size)
    }

    private suspend fun useLatestThenBrowse(reopen: Boolean) {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "old")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(listOf(row(1)), "old")
        api.getBundles(filters = filters.copy(release = "all")).getOrThrow()
        replies += sourcePage(listOf(row(2)), "new")
        assertEquals(2, api.getLatestBundleForSource(source, null, forceRefresh = true).getOrThrow()?.bundleId)
        replies += sourcePage(listOf(row(2)), "new")
        val browser = if (reopen) newApi() else api
        assertEquals(2, browser.getBundles(filters = filters).getOrThrow().bundles.single().bundleId)
        assertEquals(4, requests.size)
    }

    private suspend fun afterEviction(global: Boolean, withdrawn: Boolean) {
        val filters = CatalogFilters(sourceUrl = if (global) "" else source)
        fun response(rows: List<JsonObject>, generation: String) =
            if (global) page(rows, generation) else sourcePage(rows, generation)
        replies += response(listOf(row(1)), "old")
        api.getBundles(filters = filters).getOrThrow()
        replies += response(if (withdrawn) emptyList() else listOf(row(2)), "new")
        api.getBundles(filters = filters.copy(sort = "updated_asc"), forceRefresh = true).getOrThrow()
        for (id in 1..8) {
            replies += sourcePage(listOf(catalogRow(id)), "new")
            api.getBundles(filters = CatalogFilters(sourceUrl = "$source-$id")).getOrThrow()
        }
        val expected = if (withdrawn) emptyList() else listOf(2)
        for (client in listOf(api, newApi())) {
            val page = client.savedScopedPage(filters)
            assertEquals("new", page?.catalogGeneration, "eviction lost complete refresh")
            assertEquals(expected, page?.bundles?.map { it.bundleId })
            assertNull(client.savedBundles(filters, "old"))
        }
        assertEquals(10, requests.size)
    }

    @Test fun evictedSourceKeepsWithdrawal() = runBlocking { afterEviction(false, true) }
    @Test fun evictedSourceKeepsReplacement() = runBlocking { afterEviction(false, false) }
    @Test fun evictedGlobalKeepsWithdrawal() = runBlocking { afterEviction(true, true) }
    @Test fun evictedGlobalKeepsReplacement() = runBlocking { afterEviction(true, false) }

    @Test fun evictedGlobalIndexStillExtendsTheMatchingOfflinePage() = runBlocking {
        val filters = CatalogFilters()
        replies += page((1..40).map(::catalogRow), "saved")
        val first = api.getBundles(limit = 30, filters = filters).getOrThrow()
        assertEquals(30, first.bundles.size)
        for (id in 1..8) {
            replies += sourcePage(listOf(catalogRow(id)), "saved")
            api.getBundles(filters = CatalogFilters(sourceUrl = "$source-$id")).getOrThrow()
        }
        val reopened = newApi()
        assertNull(reopened.savedBundles(filters, "other"))
        assertNull(reopened.savedBundles(filters.copy(sourceUrl = source, release = "all"), "saved"))
        val offline = assertNotNull(reopened.savedBundles(filters, first.catalogGeneration))
        assertEquals(first.bundles, offline.take(30))
        assertEquals(40, offline.size)
        assertEquals(9, requests.size)
    }

    @Test fun offlinePagesRequireTheSavedScopeAndGeneration() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source, release = "all")
        replies += sourcePage(listOf(row(1), row(2)), "saved")
        val first = api.getBundles(limit = 1, filters = filters).getOrThrow()
        val reopened = newApi()
        val all = checkNotNull(reopened.savedBundles(filters, "saved"))
        assertEquals(first.bundles, all.take(1))
        assertEquals(setOf(1, 2), all.map { it.bundleId }.toSet())
        assertNull(reopened.savedBundles(filters, "other"))
        assertNull(reopened.savedBundles(filters.copy(release = "latest"), "saved"))
        assertNull(reopened.savedBundles(filters.copy(packageName = "com.example"), "saved"))
        assertEquals(1, requests.size)
    }

    @Test fun useLatestInvalidatesBrowser() = runBlocking { useLatestThenBrowse(false) }
    @Test fun useLatestInvalidatesReopenedBrowser() = runBlocking { useLatestThenBrowse(true) }

    private fun sources(ids: IntRange, generation: String) = Reply(buildJsonObject {
        put("data", buildJsonObject {
            put("catalog_generation", generation)
            put("source", buildJsonArray { ids.forEach { add(buildJsonObject { put("url", "$source/$it") }) } })
        })
    }.toString())

    private suspend fun advanceUnrelatedSource() {
        replies += sourcePage(listOf(catalogRow(2)), "b")
        assertEquals(2, api.getLatestBundleForSource("$source-2", false, forceRefresh = true).getOrThrow()?.bundleId)
    }

    @Test fun unrelatedLookupExpiresPickerButKeepsOfflineChoices() = runBlocking {
        replies += sources(1..2, "a")
        val original = api.getSources().getOrThrow().map { it.url }
        advanceUnrelatedSource()
        val reopened = newApi()
        replies += Reply("offline", 400)
        assertTrue(reopened.getSources().getOrNull() == null, "stale picker treated as fresh")
        assertEquals(original, reopened.savedSourceOptions()?.map { it.url }, "offline picker lost")
        replies += sources(3..3, "b")
        assertEquals(listOf("$source/3"), reopened.getSources(forceRefresh = true).getOrThrow().map { it.url })
        assertEquals(listOf("$source/3"), newApi().savedSourceOptions()?.map { it.url })
        assertEquals(4, requests.size)
    }

    @Test fun unrelatedLookupExpiresHistoryButKeepsOfflineFirstPage() = runBlocking {
        replies += sheet("a")
        api.getReleaseHistory(source).getOrThrow()
        advanceUnrelatedSource()
        val reopened = newApi()
        replies += Reply("offline", 400)
        val offline = reopened.getReleaseHistory(source).getOrNull()
        assertEquals(3, requests.size, "stale history treated as fresh")
        assertEquals("a", offline?.generation, "offline history lost")
        assertNull(reopened.getReleaseHistory(source, forceRefresh = true).getOrNull())
        assertNull(reopened.getReleaseHistory(source, "next").getOrNull())
        assertNull(reopened.getReleaseHistory("$source-other").getOrNull())
        replies += sheet("b")
        assertEquals("b", reopened.getReleaseHistory(source, forceRefresh = true).getOrThrow().generation)
        assertEquals("b", newApi().getReleaseHistory(source).getOrThrow().generation)
        assertEquals(7, requests.size)
    }

    @Test fun sourcePickerRejectsGenerationChangeAndRecovers() = runBlocking {
        replies += sources(1..100, "a")
        replies += sources(101..101, "b")
        assertIs<APIResponse.Failure<*>>(api.getSources())
        replies += sources(2..101, "b")
        replies += sources(102..102, "b")
        assertEquals((2..102).map { "$source/$it" }, api.getSources().getOrThrow().map { it.url })
        assertEquals(listOf(0, 100, 0, 100), requests.map { it.getValue("offset").jsonPrimitive.int })
    }

    @Test fun partialSourceRefreshCannotReplaceOnePageOfSavedList() = runBlocking {
        replies += sources(1..100, "a")
        replies += sources(101..101, "a")
        val old = api.getSources().getOrThrow()
        assertEquals(101, old.size)
        replies += sources(2..101, "b")
        replies += Reply("unavailable", 400)
        assertIs<APIResponse.Failure<*>>(api.getSources(forceRefresh = true))
        assertEquals(old.map { it.url }, newApi().getSources().getOrThrow().map { it.url })
        assertEquals(4, requests.size)
    }

    @Test fun sourcePickerRejectsDuplicateKeysAndMissingLists() = runBlocking {
        replies += sources(1..100, "a")
        replies += sources(100..100, "a")
        assertIs<APIResponse.Failure<*>>(api.getSources())
        replies += Reply("""{"data":{"catalog_generation":"a"}}""")
        assertIs<APIResponse.Failure<*>>(api.getSources(forceRefresh = true))
        Unit
    }

    @Test fun allRefreshInvalidatesLatest() = runBlocking { switchAfterRefresh("latest", "all", false) }
    @Test fun latestRefreshInvalidatesAll() = runBlocking { switchAfterRefresh("all", "latest", false) }
    @Test fun reopenedLatestFollowsAllRefresh() = runBlocking { switchAfterRefresh("latest", "all", true) }
    @Test fun reopenedAllFollowsLatestRefresh() = runBlocking { switchAfterRefresh("all", "latest", true) }

    private suspend fun offlineScope(release: String, withdrawn: Boolean) {
        replies += page(listOf(row(1)), "older")
        api.getBundles().getOrThrow()
        val filters = CatalogFilters(sourceUrl = source, release = release)
        replies += sourcePage(if (withdrawn) emptyList() else listOf(row(2)), "current")
        api.getBundles(filters = filters, forceRefresh = true).getOrThrow()
        val expected = if (withdrawn) emptyList() else listOf(2)
        assertEquals(expected, newApi().savedBundles(filters.copy(sort = "name_asc"))?.map { it.bundleId })
        val scoped = assertNotNull(newApi().savedScopedPage(filters.copy(sort = "name_desc")))
        assertEquals("current", scoped.catalogGeneration)
        assertEquals(expected, scoped.bundles.map { it.bundleId })
        val filtered = newApi().savedScopedPage(filters.copy(packageName = "example"))
        if (withdrawn) assertEquals(emptyList(), filtered?.bundles) else assertNull(filtered)
        assertEquals(2, requests.size)
    }

    @Test fun offlineLatestPrefersSavedSource() = runBlocking { offlineScope("latest", false) }
    @Test fun offlineEmptySourceStaysEmpty() = runBlocking { offlineScope("latest", true) }
    @Test fun offlineAllSurvivesFilterChange() = runBlocking { offlineScope("all", false) }

    @Test fun invalidatingEmptySourceCannotResurrectGlobalRelease() = runBlocking {
        offlineScope("latest", true)
        replies += sources(1..1, "next")
        api.getSources(forceRefresh = true).getOrThrow()
        val filters = CatalogFilters(sourceUrl = source, sort = "name_desc")
        assertTrue(newApi().savedBundles(filters).isNullOrEmpty(), "withdrawn release returned from old catalog")
        assertEquals(3, requests.size)
    }

    @Test fun matchingGlobalGenerationCanStillServeUncachedSource() = runBlocking {
        replies += page(listOf(row(1)), "current")
        api.getBundles().getOrThrow()
        val filters = CatalogFilters(sourceUrl = source, sort = "name_desc")
        assertEquals(listOf(1), newApi().savedBundles(filters)?.map { it.bundleId })
        assertNull(newApi().savedScopedPage(filters))
        assertEquals(1, requests.size)
    }

    @Test fun missingGenerationCannotPublishAnEmptyIndex() = runBlocking {
        replies += page(listOf(row(1)), "valid")
        api.getBundles().getOrThrow()
        replies += Reply("""{"data":{"bundle":[]}}""")
        assertIs<APIResponse.Failure<*>>(api.getBundles(forceRefresh = true))
        assertEquals(1, newApi().savedBundles(CatalogFilters())?.single()?.bundleId)
    }

    @Test fun numericAppsQueryGenerationIsRejectedAndNotCached() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":123,"packages":[]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","packages":[]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(CatalogFilters(release = "all"), 0, forceRefresh = true))
        assertEquals("g", clientApi.getAppsPage(CatalogFilters(release = "all"), 0).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
    }

    @Test fun booleanAppsQueryGenerationIsRejectedAndNotCached() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":true,"packages":[]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","packages":[]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(CatalogFilters(release = "all"), 0, forceRefresh = true))
        assertEquals("g", clientApi.getAppsPage(CatalogFilters(release = "all"), 0).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
    }

    @Test fun numericSourcesGenerationIsRejectedAndOldCacheSurvives() = runBlocking {
        replies += sources(1..1, "a")
        api.getSources(forceRefresh = true).getOrThrow()
        replies += Reply("""{"data":{"catalog_generation":123,"source":[]}}""")
        assertIs<APIResponse.Failure<*>>(api.getSources(forceRefresh = true))
        assertEquals(listOf("$source/1"), newApi().getSources().getOrThrow().map { it.url })
        assertEquals(2, requests.size)
    }

    @Test fun numericHistoryGenerationIsRejectedAndNotCached() = runBlocking {
        replies += Reply("""{"data":{"historical_releases":{"generation":123,"data":[]}}}""")
        replies += sheet("g")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getReleaseHistory(source))
        assertEquals("g", clientApi.getReleaseHistory(source).getOrThrow().generation)
        assertEquals(2, requests.size)
    }

    @Test fun lenientAppsQueryGenerationIsRejectedAndNotCached() = runBlocking {
        replies += Reply("""{"data":{catalog_generation:123,"packages":[]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","packages":[]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(CatalogFilters(release = "all"), 0, forceRefresh = true))
        assertEquals("g", clientApi.getAppsPage(CatalogFilters(release = "all"), 0).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
    }

    private fun sheet(generation: String) = Reply(
        """{"data":{"historical_releases":{"generation":"$generation","data":[{"id":"$generation"}]}}}"""
    )

    @Test fun blankReleaseIdKeepsSavedHistory() = runBlocking { invalidHistory("""[{"id":" "}]""") }
    @Test fun duplicateReleaseIdKeepsSavedHistory() = runBlocking {
        invalidHistory("""[{"id":"same"},{"id":"same"}]""")
    }
    @Test fun numericReleaseIdKeepsSavedHistory() = runBlocking { invalidHistory("""[{"id":1}]""") }

    @Test fun numericHistoryBundleIdKeepsSavedHistory() = runBlocking {
        invalidHistory("""[{"id":"r","bundle_ids":[1]}]""")
    }

    @Test fun numericDetailIdIsNotCached() = runBlocking { invalidDetail("""{"id":1}""") }
    @Test fun numericDetailBundleIdIsNotCached() = runBlocking { invalidDetail("""{"id":"1","bundle_ids":[1]}""") }

    private suspend fun invalidDetail(row: String) {
        replies += Reply("""{"data":{"catalog_generation":"g","historical_release":$row}}""")
        replies += Reply(historicalBody("g", "1", "corrected"))
        assertIs<APIResponse.Failure<*>>(api.getHistoricalRelease("1", "g"))
        assertEquals("corrected", api.getHistoricalRelease("1", "g").getOrThrow().name)
        assertEquals(2, requests.size)
    }

    private suspend fun invalidHistory(rows: String) {
        replies += sheet("good")
        api.getReleaseHistory(source).getOrThrow()
        replies += Reply("""{"data":{"historical_releases":{"generation":"bad","data":$rows}}}""")
        val result = api.getReleaseHistory(source, forceRefresh = true)
        assertEquals("good", newApi().getReleaseHistory(source).getOrThrow().generation)
        assertIs<APIResponse.Failure<*>>(result)
        replies += sheet("corrected")
        assertEquals("corrected", api.getReleaseHistory(source, forceRefresh = true).getOrThrow().generation)
        assertEquals(3, requests.size)
    }

    @Test fun emptyAliasDoesNotHideExactVersion() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"a","source":[{"bundles":[]},{"bundles":[${row(1)}]}]}}""")
        assertEquals(1, api.getBundleForSource(source, false, "v1").getOrThrow()?.bundleId)
        assertEquals(1, requests.size)
    }

    @Test fun emptyAliasDoesNotHideLatestChannel() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"a","source":[{"bundles":[${row(1)}]},{"bundles":[]}]}}""")
        assertEquals(1, api.getLatestBundleForSource(source, false, forceRefresh = true).getOrThrow()?.bundleId)
        assertEquals(1, requests.size)
    }

    @Test fun competingAliasesStillFailClosed() = runBlocking {
        val alias = JsonObject(row(2) + ("source" to buildJsonObject { put("url", "$source.git") }))
        replies += Reply("""{"data":{"catalog_generation":"a","source":[{"bundles":[${row(1)}]},{"bundles":[$alias]}]}}""")
        assertIs<APIResponse.Failure<*>>(api.getLatestBundleForSource(source, false))
        assertEquals(1, requests.size)
    }

    @Test fun historySheetSurvivesOfflineRestartOnlyForMatchingSource() = runBlocking {
        replies += sheet("old")
        api.getReleaseHistory(source).getOrThrow()
        val reopened = newApi()
        assertEquals("old", reopened.getReleaseHistory(source).getOrNull()?.generation)
        assertEquals(1, requests.size)
        assertIs<APIResponse.Failure<*>>(reopened.getReleaseHistory("$source-other"))
        assertEquals(2, requests.size)
    }

    private suspend fun competingRefresh(byId: Boolean) = withContext(Dispatchers.IO) {
        val ready = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val filters = CatalogFilters(sourceUrl = source)
        replies += if (byId) page(listOf(row(1)), "old") else sourcePage(listOf(row(1)), "old")
        replies += sourcePage(listOf(row(2)), "new")
        // Suspend the worker inside its send guard. Start Discovery on this same IO
        // dispatcher so it runs to its first lock wait before the worker proceeds.
        val policy = CatalogRequestPolicy { ready.complete(Unit); resume.await(); null }
        val worker = async(policy, start = CoroutineStart.UNDISPATCHED) {
            if (byId) api.getBundleById(1, forceRefresh = true)
            else api.getLatestBundleForSource(source, null, forceRefresh = true)
        }
        kotlinx.coroutines.withTimeout(10_000) { ready.await() }
        val browser = async(start = CoroutineStart.UNDISPATCHED) {
            api.getBundles(filters = filters, forceRefresh = true)
        }
        resume.complete(Unit)
        assertEquals(1, worker.await().getOrThrow()?.bundleId)
        assertEquals("new", browser.await().getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
        assertEquals(listOf(2), newApi().savedBundles(filters)?.map { it.bundleId }, "late lookup erased refresh")
    }

    @Test fun idLookupCannotInvalidateNewerRefresh() = runBlocking { competingRefresh(true) }
    @Test fun sourceLookupCannotInvalidateNewerRefresh() = runBlocking { competingRefresh(false) }

    private suspend fun rejectedLookup(kind: String) {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "good")
        api.getBundles(filters = filters).getOrThrow()
        replies += sheet("good")
        api.getReleaseHistory(source).getOrThrow()
        val byId = kind == "id"
        val version = if (kind == "version") "v1" else "latest"
        suspend fun lookup(client: ExternalBundlesApi, force: Boolean) =
            if (byId) client.getBundleById(1, forceRefresh = force)
            else client.getBundleForSource(source, false, version, force)
        replies += if (byId) page(listOf(row(1)), "good") else sourcePage(listOf(row(1)), "good")
        assertEquals(1, lookup(api, false).getOrThrow()?.bundleId)
        val invalid = when (kind) {
            "artifact" -> listOf(row(2, null))
            "blank" -> listOf(JsonObject(row(2) + ("version" to JsonPrimitive(" "))))
            "source" -> listOf(catalogRow(2))
            "channel" -> listOf(JsonObject(row(2) + ("is_prerelease" to JsonPrimitive(true))))
            "ambiguous" -> listOf(row(2), row(3))
            else -> listOf(row(2))
        }
        replies += if (byId) page(invalid, "bad") else sourcePage(invalid, "bad")
        assertNull(lookup(api, true).getOrNull())
        val reopened = newApi()
        assertEquals(listOf(1), reopened.savedBundles(filters)?.map { it.bundleId }, "rejected lookup erased index")
        assertEquals("good", reopened.getReleaseHistory(source).getOrThrow().generation)
        assertEquals(1, lookup(reopened, false).getOrThrow()?.bundleId, "rejected lookup poisoned raw cache")
        assertEquals(4, requests.size)
    }

    @Test fun foreignSourceKeepsGoodSnapshot() = runBlocking { rejectedLookup("source") }
    @Test fun missingArtifactKeepsGoodSnapshot() = runBlocking { rejectedLookup("artifact") }
    @Test fun blankVersionKeepsGoodSnapshot() = runBlocking { rejectedLookup("blank") }

    @Test fun missingOuterSourceCannotCompleteNestedPagination() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source, release = "all")
        replies += sourcePage(listOf(row(123)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage((1..100).map { row(it) }, "b")
        replies += Reply("""{"data":{"catalog_generation":"b","source":[]}}""")
        val attempted = api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false, forceRefresh = true)
        assertEquals(listOf(0, 0, 100), requests.map { it.getValue("offset").jsonPrimitive.int })
        assertNull(attempted.getOrNull()?.size, "disappearing source completed a partial history")
        assertEquals(listOf(123), newApi().savedBundles(filters)?.map { it.bundleId })
    }

    @Test fun emptyNestedPageCanFinishAFullWindow() = runBlocking {
        replies += sourcePage((1..100).map { row(it) }, "a")
        replies += sourcePage(emptyList(), "a")
        val rows = api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false, limit = 101).getOrThrow()
        assertEquals(100, rows.size)
        assertEquals(listOf(0, 100), requests.map { it.getValue("offset").jsonPrimitive.int })
        replies += Reply("""{"data":{"catalog_generation":"b","source":[]}}""")
        assertTrue(api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false,
            forceRefresh = true).getOrThrow().isEmpty())
        assertEquals(3, requests.size)
    }

    private suspend fun invalidPickerVersion(rowWithoutVersion: JsonObject) {
        val filters = CatalogFilters(sourceUrl = source, release = "all")
        replies += sourcePage(listOf(row(1)), "good")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(listOf(row(3), rowWithoutVersion), "bad")
        val picker = api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false, forceRefresh = true)
        assertEquals(listOf(1), newApi().savedBundles(filters)?.map { it.bundleId }, "invalid picker replaced index")
        assertIs<APIResponse.Failure<*>>(picker)
        assertEquals(listOf(1), api.getBundles(filters = filters).getOrThrow().bundles.map { it.bundleId })
        assertEquals(2, requests.size)
    }

    @Test fun missingPickerVersionKeepsIndex() = runBlocking { invalidPickerVersion(JsonObject(row(2) - "version")) }
    @Test fun blankPickerVersionKeepsIndex() = runBlocking {
        invalidPickerVersion(JsonObject(row(2) + ("version" to JsonPrimitive(" "))))
    }

    @Test fun foreignPickerRowsCannotDisplaceGoodIndex() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source, release = "all")
        replies += sourcePage(listOf(row(1)), "good")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(listOf(catalogRow(2)), "wrong")
        val picker = api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false, forceRefresh = true)
        assertEquals(listOf(1), newApi().savedBundles(filters)?.map { it.bundleId }, "foreign picker erased index")
        assertIs<APIResponse.Failure<*>>(picker)
        assertEquals(2, requests.size)
    }

    @Test fun sourceWithdrawalSurvivesPickerBeforeReopeningOldSort() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(emptyList(), "b")
        api.getBundles(filters = filters.copy(sort = "updated_asc"), forceRefresh = true).getOrThrow()
        replies += sources(1..1, "c")
        api.getSources(forceRefresh = true).getOrThrow()
        val saved = newApi().savedScopedPage(filters)
        assertEquals("b", saved?.catalogGeneration, "picker discarded withdrawal")
        assertEquals(emptyList(), saved?.bundles)
        assertEquals(3, requests.size)
    }

    @Test fun missingGlobalSourceCannotWithdrawSavedLatest() = runBlocking {
        incompleteGlobalSource(JsonObject(row(2) - "source"))
    }

    @Test fun blankGlobalSourceCannotWithdrawSavedLatest() = runBlocking {
        incompleteGlobalSource(JsonObject(row(2) + ("source" to buildJsonObject { put("url", " ") })))
    }

    private suspend fun incompleteGlobalSource(invalid: JsonObject) {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "saved")
        api.getBundles(filters = filters).getOrThrow()
        replies += page(listOf(invalid), "bad")
        val result = api.getBundles(forceRefresh = true)
        assertEquals(listOf(1), newApi().savedBundles(filters)?.map { it.bundleId })
        assertIs<APIResponse.Failure<*>>(result)
        assertEquals(2, requests.size)
    }

    private suspend fun ambiguousLatestIndex(scoped: Boolean) {
        val filters = CatalogFilters(sourceUrl = if (scoped) source else "")
        fun response(rows: List<JsonObject>, generation: String) =
            if (scoped) sourcePage(rows, generation) else page(rows, generation)
        replies += response(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += response(listOf(row(2), row(3)), "b")
        val result = api.getBundles(filters = filters, forceRefresh = true)
        assertEquals(listOf(1), newApi().savedBundles(filters)?.map { it.bundleId }, "ambiguous index published")
        assertIs<APIResponse.Failure<*>>(result)
        assertEquals(2, requests.size)
    }

    @Test fun ambiguousLatestSourceKeepsLastIndex() = runBlocking { ambiguousLatestIndex(true) }
    @Test fun ambiguousLatestGlobalKeepsLastIndex() = runBlocking { ambiguousLatestIndex(false) }

    @Test fun confirmedWithdrawalRetiresCachedReleaseButFailureDoesNot() = runBlocking {
        val selected = bundle()
        replies += sourcePage(listOf(row(2)), "previous")
        val previous = selected.fetchAvailableUpdateInfo(refresh = true)
        replies += sourcePage(listOf(row(3, null)), "invalid")
        assertFails { selected.fetchAvailableUpdateInfo(refresh = true) }
        assertEquals(previous, selected.fetchAvailableUpdateInfo())
        assertEquals(2, requests.size)
        replies += sourcePage(emptyList(), "next")
        assertFails { selected.fetchAvailableUpdateInfo(refresh = true) }
        // The registry can cache the successful empty reply, but not the withdrawn asset.
        assertFails("withdrawn release was still cached") { selected.fetchAvailableUpdateInfo() }
        assertEquals(3, requests.size)
        replies += sourcePage(listOf(row(4)), "replacement")
        assertEquals("v4", selected.fetchAvailableUpdateInfo(refresh = true).version)
        assertEquals(4, requests.size)
    }

    @Test fun emptyRegistryChannelSignalsConfirmedAbsence() = runBlocking {
        val selected = bundle()
        replies += sourcePage(emptyList(), "next")
        val missing = assertFails { selected.fetchAvailableUpdateInfo(refresh = true) }
        assertEquals("NoAvailableBundleException", missing.javaClass.simpleName, "empty registry channel")
        replies += sourcePage(listOf(row(2, null)), "invalid")
        val malformed = assertFails { selected.fetchAvailableUpdateInfo(refresh = true) }
        assertTrue(malformed.javaClass != missing.javaClass, "malformed response treated as withdrawal")
        assertEquals(2, requests.size)
    }

    @Test fun emptyForgejoChannelSignalsConfirmedAbsence() = runBlocking {
        val repository = "https://codeberg.org/example/patches"
        val selected = JsonPatchBundle("Test", uid.incrementAndGet(), null, null, null, "v1", null,
            temporary.newFolder(), repository, false, true, null, true)
        selected.patchesJarFile.writeText("installed")
        artifacts["https://codeberg.org/api/v1/repos/example/patches/releases?limit=50"] = "[]".toByteArray()
        val missing = assertFails { selected.fetchAvailableUpdateInfo(refresh = true) }
        assertEquals("NoAvailableBundleException", missing.javaClass.simpleName, "empty Forgejo channel")
        assertIs<NoSuchElementException>(missing)
        Unit
    }

    @Test fun globalWithdrawalSurvivesAnotherSourcesRefresh() = runBlocking {
        val filters = CatalogFilters()
        replies += page(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += page(emptyList(), "b")
        api.getBundles(filters = filters.copy(sort = "updated_asc"), forceRefresh = true).getOrThrow()
        replies += sources(1..1, "c")
        api.getSources(forceRefresh = true).getOrThrow()
        val reopened = newApi()
        assertEquals(emptyList(), reopened.savedBundles(filters))
        assertEquals("b", reopened.savedScopedPage(filters)?.catalogGeneration, "lost global withdrawal")
        assertNull(reopened.savedScopedPage(filters.copy(sourceUrl = source)))
        assertEquals(3, requests.size)
    }

    @Test fun expiredHistorySurvivesOfflineReopen() = runBlocking {
        replies += sheet("a")
        val original = api.getReleaseHistory(source).getOrThrow()
        val file = temporary.root.resolve("registry-history-v1.json")
        val data = json.parseToJsonElement(file.readText()).jsonObject
        val pair = data.getValue(source).jsonObject
        check(pair.getValue("first").jsonPrimitive.long > 0)
        file.writeText(JsonObject(data + (source to JsonObject(pair + ("first" to JsonPrimitive(1))))).toString())
        val reopened = newApi()
        assertEquals(original.generation, reopened.getReleaseHistory(source).getOrNull()?.generation, "expired history lost")
        assertEquals(2, requests.size)
        assertIs<APIResponse.Failure<*>>(reopened.getReleaseHistory(source, forceRefresh = true))
        assertIs<APIResponse.Failure<*>>(reopened.getReleaseHistory(source, "next"))
        assertIs<APIResponse.Failure<*>>(reopened.getReleaseHistory("$source-other"))
        Unit
    }
    @Test fun wrongChannelKeepsGoodSnapshot() = runBlocking { rejectedLookup("channel") }
    @Test fun wrongVersionKeepsGoodSnapshot() = runBlocking { rejectedLookup("version") }
    @Test fun ambiguousLookupKeepsGoodSnapshot() = runBlocking { rejectedLookup("ambiguous") }
    @Test fun wrongIdKeepsGoodSnapshot() = runBlocking { rejectedLookup("id") }

    private suspend fun withdrawAfterEviction(viaPicker: Boolean) {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        if (viaPicker) {
            replies += sources(1..1, "b")
            api.getSources(forceRefresh = true).getOrThrow()
        } else {
            for (id in 1..8) {
                replies += sourcePage(listOf(catalogRow(id)), "a")
                api.getBundles(filters = CatalogFilters(sourceUrl = "$source-$id")).getOrThrow()
            }
        }
        val offline = filters.copy(sort = "name_asc")
        assertEquals(listOf(1), newApi().savedBundles(offline)?.map { it.bundleId })
        replies += sourcePage(emptyList(), "c")
        assertNull(api.getLatestBundleForSource(source, null, forceRefresh = true).getOrThrow())
        for (client in listOf(api, newApi())) {
            assertTrue(client.savedBundles(offline).isNullOrEmpty(), "evicted release returned after withdrawal")
            val saved = assertNotNull(client.savedScopedPage(filters), "old exact page needs a replacement")
            assertEquals("c", saved.catalogGeneration)
            assertTrue(saved.bundles.isEmpty())
        }
        assertEquals(if (viaPicker) 3 else 10, requests.size)
    }

    @Test fun withdrawalReplacesEvictedLatest() = runBlocking { withdrawAfterEviction(false) }
    @Test fun withdrawalReplacesLatestSavedByPicker() = runBlocking { withdrawAfterEviction(true) }

    private suspend fun channelAfterWithdrawal(preview: Boolean) {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(emptyList(), "b")
        api.getBundles(filters = filters.copy(sort = "updated_asc"), forceRefresh = true).getOrThrow()
        replies += sourcePage(if (preview) listOf(dated(2, "2026-01-01T00:00:00Z", true)) else emptyList(), "c")
        val lookup = api.getLatestBundleForSource(source, preview, forceRefresh = true).getOrThrow()
        assertEquals(if (preview) 2 else null, lookup?.bundleId)
        val saved = newApi().savedScopedPage(filters)
        assertEquals("b", saved?.catalogGeneration, "channel lost withdrawal")
        assertEquals(emptyList(), saved?.bundles)
        replies += page(listOf(row(3)), "d")
        api.getBundles(forceRefresh = true).getOrThrow()
        assertEquals(listOf(3), newApi().savedScopedPage(filters)?.bundles?.map { it.bundleId })
        assertEquals(4, requests.size)
    }

    @Test fun stableCheckPreservesOfflineWithdrawal() = runBlocking { channelAfterWithdrawal(false) }
    @Test fun previewCheckDoesNotReplaceCompleteWithdrawal() = runBlocking { channelAfterWithdrawal(true) }

    @Test fun unrelatedLookupPreservesLastCompleteWithdrawal() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(emptyList(), "b")
        api.getBundles(filters = filters.copy(sort = "updated_asc"), forceRefresh = true).getOrThrow()
        replies += sourcePage(listOf(catalogRow(2)), "c")
        assertEquals(2, api.getLatestBundleForSource("$source-2", false, forceRefresh = true).getOrThrow()?.bundleId)
        val saved = newApi().savedScopedPage(filters)
        assertEquals("b", saved?.catalogGeneration, "unrelated lookup discarded withdrawal")
        assertEquals(emptyList(), saved?.bundles)
        assertEquals(3, requests.size)
    }

    @Test fun unrelatedDiscoveryPreservesLastCompleteWithdrawal() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(emptyList(), "b")
        api.getBundles(filters = filters.copy(sort = "name_desc"), forceRefresh = true).getOrThrow()
        replies += sourcePage(listOf(catalogRow(2)), "c")
        api.getBundles(filters = CatalogFilters(sourceUrl = "$source-2"), forceRefresh = true).getOrThrow()
        val page = newApi().savedScopedPage(filters)
        assertEquals("b", page?.catalogGeneration, "unrelated refresh discarded withdrawal")
        assertEquals(emptyList(), page?.bundles)
        assertEquals(3, requests.size)
    }

    @Test fun latestLookupReplacesEvictedAliasWithoutPublishingLiveIndex() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sources(1..1, "b")
        api.getSources(forceRefresh = true).getOrThrow()
        replies += sourcePage(listOf(row(2)), "c")
        assertEquals(2, api.getLatestBundleForSource("$source.git/", null, forceRefresh = true).getOrThrow()?.bundleId)
        val client = newApi()
        assertEquals(listOf(2), client.savedBundles(filters)?.map { it.bundleId }, "alias kept old release")
        assertEquals("c", client.savedScopedPage(filters)?.catalogGeneration)
        replies += sourcePage(listOf(row(3)), "d")
        assertEquals(3, client.getBundles(filters = filters).getOrThrow().bundles.single().bundleId)
        assertEquals(4, requests.size)
    }

    @Test fun singleChannelLookupInvalidatesEvictedLatestWithoutClaimingOtherChannel() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sources(1..1, "b")
        api.getSources(forceRefresh = true).getOrThrow()
        replies += sourcePage(emptyList(), "c")
        assertNull(api.getLatestBundleForSource(source, false, forceRefresh = true).getOrThrow())
        assertNull(newApi().savedScopedPage(filters), "partial lookup left an evicted index")
        assertEquals(3, requests.size)
    }

    private suspend fun completeAfterChannelLookup(withdrawn: Boolean) {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "a")
        val oldPage = api.getBundles(filters = filters).getOrThrow()
        assertEquals(listOf(1), oldPage.bundles.map { it.bundleId })
        replies += sourcePage(emptyList(), "b")
        assertNull(api.getLatestBundleForSource(source, false, forceRefresh = true).getOrThrow())
        val reopened = newApi()
        assertNull(reopened.savedScopedPage(filters), "a single channel cannot replace both channels")
        val replacement = if (withdrawn) emptyList() else listOf(row(2))
        replies += page(replacement + catalogRow(3), "c")
        reopened.getBundles(forceRefresh = true).getOrThrow()
        replies += sources(1..1, "d")
        reopened.getSources(forceRefresh = true).getOrThrow()
        val saved = newApi().savedScopedPage(filters)
        assertEquals("c", saved?.catalogGeneration, "complete refresh forgot the exact cached page")
        assertEquals(if (withdrawn) emptyList() else listOf(2), saved?.bundles?.map { it.bundleId })
        assertEquals(4, requests.size)
    }

    @Test fun globalWithdrawalAfterChannelLookupRetiresExactPage() = runBlocking { completeAfterChannelLookup(true) }
    @Test fun globalReplacementAfterChannelLookupRetiresExactPage() = runBlocking { completeAfterChannelLookup(false) }

    private suspend fun supersedeSavedLatest(global: Boolean, withdrawn: Boolean) {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sources(1..1, "b")
        api.getSources(forceRefresh = true).getOrThrow()
        val rows = if (withdrawn) emptyList() else listOf(row(2))
        replies += if (global) page(rows + catalogRow(3), "c") else sourcePage(rows, "c")
        val refresh = if (global) CatalogFilters() else filters.copy(release = "all")
        api.getBundles(filters = refresh, forceRefresh = true).getOrThrow()
        replies += sources(1..1, "d")
        api.getSources(forceRefresh = true).getOrThrow()
        val saved = newApi().savedScopedPage(filters.copy(sort = "name_asc"))
        assertEquals("c", saved?.catalogGeneration, "new complete index left a stale source")
        assertEquals(if (withdrawn) emptyList() else listOf(2), saved?.bundles?.map { it.bundleId })
        assertEquals(4, requests.size)
    }

    @Test fun globalWithdrawalReplacesSavedLatest() = runBlocking { supersedeSavedLatest(true, true) }
    @Test fun globalReplacementUpdatesSavedLatest() = runBlocking { supersedeSavedLatest(true, false) }
    @Test fun emptyAllReplacesSavedLatest() = runBlocking { supersedeSavedLatest(false, true) }

    @Test fun confirmedMissingChannelStillInvalidatesOlderSnapshot() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "good")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(emptyList(), "next")
        assertNull(api.getLatestBundleForSource(source, false, forceRefresh = true).getOrThrow())
        assertNull(newApi().savedScopedPage(filters))
        assertEquals(2, requests.size)
    }

    @Test fun omittedHistoryRowsCannotInvalidateDiscovery() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source)
        replies += sourcePage(listOf(row(1)), "good")
        api.getBundles(filters = filters).getOrThrow()
        replies += sheet("good")
        api.getReleaseHistory(source).getOrThrow()
        replies += Reply("""{"data":{"historical_releases":{"generation":"bad"}}}""")
        val malformed = api.getReleaseHistory(source, forceRefresh = true)
        val reopened = newApi()
        assertEquals(listOf(1), reopened.savedBundles(filters)?.map { it.bundleId }, "missing rows erased index")
        assertIs<APIResponse.Failure<*>>(malformed)
        assertEquals("good", reopened.getReleaseHistory(source).getOrThrow().generation)
        assertEquals(3, requests.size)
    }

    @Test fun explicitEmptyHistorySupersedesPreviousPage() = runBlocking {
        replies += sheet("good")
        api.getReleaseHistory(source).getOrThrow()
        replies += Reply("""{"data":{"historical_releases":{"generation":"next","data":[]}}}""")
        assertTrue(api.getReleaseHistory(source, forceRefresh = true).getOrThrow().data.isEmpty())
        assertEquals("next", newApi().getReleaseHistory(source).getOrThrow().generation)
        assertEquals(2, requests.size)
    }

    @Test fun failedHistoryRefreshKeepsCompletePageAcrossRestart() = runBlocking {
        replies += sheet("old")
        api.getReleaseHistory(source).getOrThrow()
        replies += sheet("")
        assertIs<APIResponse.Failure<*>>(api.getReleaseHistory(source, forceRefresh = true))
        assertEquals("old", newApi().getReleaseHistory(source).getOrNull()?.generation)
        assertEquals(2, requests.size)
    }

    @Test fun discoveryRefreshExpiresHistorySheetAcrossRestart() = runBlocking {
        replies += sheet("old")
        assertEquals("old", api.getReleaseHistory(source).getOrThrow().generation)
        replies += page(listOf(row(2)), "new")
        api.getBundles(forceRefresh = true).getOrThrow()
        replies += sheet("new")
        assertEquals("new", newApi().getReleaseHistory(source).getOrThrow().generation)
        assertEquals(3, requests.size)
    }

    @Test fun historyRefreshExpiresBrowserAndPicker() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source, release = "all")
        replies += sourcePage(listOf(row(1)), "old")
        api.getBundles(filters = filters).getOrThrow()
        replies += sheet("new")
        assertEquals("new", api.getReleaseHistory(source, forceRefresh = true).getOrThrow().generation)
        replies += sourcePage(listOf(row(2)), "new")
        assertEquals(2, newApi().getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false)
            .getOrThrow().single().bundleId)
        assertEquals(3, requests.size)
    }

    @Test fun installedChangelogBoundsMetadataBeforeLoadingNotes() = runBlocking {
        val newest = dated(100, "2026-01-01T00:00:00Z")
        replies += page(listOf(newest))
        replies += notes(100, "g")
        val history = api.getBundleHistory("example", "patches", limit = 1, sourceUrl = source)
        assertTrue(queries.first().contains("query RegistryBundles("), "date order must use the scoped bundle root")
        val scope = requests.first().getValue("where").jsonObject.getValue("source").jsonObject
        assertTrue(JsonPrimitive(source) in scope.getValue("url").jsonObject.getValue("_in").jsonArray)
        assertEquals(100, history.getOrThrow().single().bundleId)
        assertEquals(100, requests.first().getValue("limit").jsonPrimitive.int)
        assertEquals("[{\"created_at\":\"desc\"},{\"id\":\"asc\"}]", requests.first().getValue("order").toString())
        assertEquals(2, requests.size)
    }

    @Test fun installedHistoryPreservesOwnerAndChannelAtTheBundleRoot() = runBlocking {
        replies += page(listOf(dated(4, "2026-01-01T00:00:00Z", true)))
        val history = api.getBundleHistory("example", "patches", prerelease = true, limit = 1,
            includeReleaseNotes = false)
        assertTrue(queries.single().contains("query RegistryBundles("), "unscoped owner history")
        val where = requests.single().getValue("where").jsonObject
        assertEquals(JsonPrimitive(true), where.getValue("is_prerelease").jsonObject["_eq"])
        val owner = where.getValue("source").jsonObject.getValue("source_metadatum").jsonObject
        assertEquals(JsonPrimitive("example"), owner.getValue("owner_name").jsonObject["_eq"])
        assertEquals(JsonPrimitive("patches"), owner.getValue("repo_name").jsonObject["_eq"])
        assertEquals(4, history.getOrThrow().single().bundleId)
    }

    @Test fun offlinePickerKeepsLiveTieOrderAtLimit() = runBlocking {
        for (offset in 0..1000 step 100) {
            replies += sourcePage((offset + 1..minOf(offset + 100, 1001)).map { dated(it, "2026-01-01T00:00:00Z") })
        }
        val live = api.getBundleHistory("", "", limit = 1000, sourceUrl = source,
            includeReleaseNotes = false).getOrThrow()
        val saved = newApi().savedBundles(CatalogFilters(sourceUrl = source, release = "all"))
        assertEquals(1000, live.size)
        assertTrue(live == saved?.take(1000), "picker tie order changed offline")
        assertEquals(11, requests.size)
    }

    @Test fun versionHistoryAppliesLimitAfterSortingScopedPages() = runBlocking {
        replies += sourcePage((1..100).map { dated(it, "2025-05-01T00:00:00Z") })
        replies += sourcePage(listOf(dated(101, "2026-01-01T00:00:00Z")))
        val history = api.getBundleHistory("", "", limit = 2, sourceUrl = source, includeReleaseNotes = false).getOrThrow()
        assertEquals(listOf(101, 1), history.map { it.bundleId })
        assertEquals(listOf(0, 100), requests.map { it.getValue("offset").jsonPrimitive.int })
    }

    @Test fun historyOnlyLoadsNotesForTheRequestedNewestReleases() = runBlocking {
        val newest = dated(1, "2026-01-01T00:00:00Z")
        replies += sourcePage(listOf(newest, dated(2, "2025-01-01T00:00:00Z")))
        replies += page(listOf(JsonObject(newest + ("description" to JsonPrimitive("notes")))))
        val history = api.getBundleHistory("", "", limit = 1, sourceUrl = source).getOrThrow()
        assertEquals("notes", history.single().description)
        assertEquals(listOf(false, true), requests.map { it.getValue("includeReleaseNotes").jsonPrimitive.boolean })
        assertEquals("[1]", requests.last().getValue("where").jsonObject.getValue("id").jsonObject.getValue("_in").toString())
    }

    private fun notes(id: Int, generation: String) = page(listOf(
        JsonObject(row(id) + ("description" to JsonPrimitive("$generation notes")))
    ), generation)

    private suspend fun rejectUnrelatedNotes(kind: String) {
        val original = row(1)
        val invalid = when (kind) {
            "source" -> catalogRow(1)
            "version" -> JsonObject(original + ("version" to JsonPrimitive("v2")))
            "channel" -> JsonObject(original + ("is_prerelease" to JsonPrimitive(true)))
            "artifact" -> row(1, "$source/replaced.rvp")
            else -> original
        }
        val foreign = JsonObject(invalid + ("description" to JsonPrimitive("wrong")))
        replies += sourcePage(listOf(original))
        replies += page(if (kind == "duplicate") listOf(original, foreign) else listOf(foreign))
        val history = api.getBundleHistory("", "", sourceUrl = source)
        assertNull(history.getOrNull()?.size, "invalid $kind detail attached notes")
        replies += notes(1, "g")
        val retried = newApi().getBundleHistory("", "", sourceUrl = source).getOrThrow().single()
        assertEquals("g notes", retried.description, "invalid detail entered the raw cache")
        assertEquals(3, requests.size)
    }

    @Test fun historyRejectsNotesForAnotherSource() = runBlocking { rejectUnrelatedNotes("source") }
    @Test fun historyRejectsNotesForAnotherVersion() = runBlocking { rejectUnrelatedNotes("version") }
    @Test fun historyRejectsNotesForAnotherChannel() = runBlocking { rejectUnrelatedNotes("channel") }
    @Test fun historyRejectsNotesForAnotherArtifact() = runBlocking { rejectUnrelatedNotes("artifact") }
    @Test fun historyRejectsDuplicateNoteIds() = runBlocking { rejectUnrelatedNotes("duplicate") }

    @Test fun notesRestartWhenNewGenerationReusesAnId() = runBlocking {
        replies += sourcePage(listOf(row(1)), "old")
        replies += page(listOf(catalogRow(1)), "new")
        replies += sourcePage(listOf(row(2)), "new")
        replies += notes(2, "new")
        val release = api.getBundleHistory("", "", sourceUrl = source).getOrThrow().single()
        assertEquals(2, release.bundleId)
        assertEquals("new notes", release.description)
        assertEquals(4, requests.size)
    }

    private suspend fun rejectInstalledRow(node: JsonObject, url: String? = source) {
        replies += page(listOf(node))
        replies += page(listOf(JsonObject(node + ("description" to JsonPrimitive("wrong")))))
        val history = api.getBundleHistory("example", "patches", prerelease = false, sourceUrl = url)
        assertEquals(1, requests.size, "foreign metadata reached notes")
        assertIs<APIResponse.Failure<*>>(history)
    }

    @Test fun installedHistoryRejectsForeignUrl() = runBlocking { rejectInstalledRow(catalogRow(1)) }
    @Test fun installedHistoryRejectsForeignChannel() = runBlocking {
        rejectInstalledRow(dated(1, "2026-01-01T00:00:00Z", true))
    }

    private fun repositoryRow(owner: String, repo: String) = JsonObject(row(1) + ("source" to buildJsonObject {
        put("url", source)
        put("source_metadatum", buildJsonObject { put("owner_name", owner); put("repo_name", repo) })
    }))

    @Test fun installedHistoryRejectsForeignOwner() = runBlocking {
        rejectInstalledRow(repositoryRow("other", "patches"), null)
    }
    @Test fun installedHistoryRejectsForeignRepository() = runBlocking {
        rejectInstalledRow(repositoryRow("example", "other"), null)
    }
    @Test fun installedHistoryRejectsUnrelatedUrlWithoutMetadata() = runBlocking {
        rejectInstalledRow(catalogRow(1), null)
    }
    @Test fun installedHistoryAcceptsRequestedAliasAndRepository() = runBlocking {
        replies += page(listOf(row(1)))
        val alias = api.getBundleHistory("example", "patches", false, sourceUrl = "$source.git/", includeReleaseNotes = false)
        assertEquals(1, alias.getOrThrow().single().bundleId)
        replies += page(listOf(repositoryRow("example", "patches")))
        val owner = api.getBundleHistory("example", "patches", false, includeReleaseNotes = false)
        assertEquals(1, owner.getOrThrow().single().bundleId)
        assertEquals(2, requests.size)
    }

    @Test fun installedHistoryRejectsUnrelatedNotesBeforeCaching() = runBlocking {
        replies += page(listOf(row(1)))
        replies += page(listOf(catalogRow(1)))
        assertNull(api.getBundleHistory("example", "patches", sourceUrl = source).getOrNull()?.size,
            "installed notes crossed sources")
        replies += page(listOf(row(1)))
        replies += notes(1, "g")
        val release = newApi().getBundleHistory("example", "patches", sourceUrl = source).getOrThrow().single()
        assertEquals("g notes", release.description)
        assertEquals(4, requests.size)
    }

    @Test fun refreshedPickerCannotReuseNotesFromAnOlderCatalog() = runBlocking {
        replies += sourcePage(listOf(row(1)), "old")
        replies += notes(1, "old")
        assertEquals("old notes", api.getBundleHistory("", "", sourceUrl = source).getOrThrow().single().description)
        replies += sourcePage(listOf(row(1)), "new")
        api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false, forceRefresh = true).getOrThrow()
        replies += notes(1, "new")
        assertEquals("new notes", api.getBundleHistory("", "", sourceUrl = source).getOrThrow().single().description)
        assertEquals(4, requests.size)
    }

    @Test fun historyRestartsWhenCatalogAdvancesAfterPickerLoad() = runBlocking {
        replies += sourcePage(listOf(row(1)), "old")
        api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false).getOrThrow()
        replies += notes(1, "new")
        replies += sourcePage(listOf(row(2)), "new")
        replies += notes(2, "new")
        val selected = api.getBundleHistory("", "", sourceUrl = source).getOrThrow().single()
        assertEquals(2, selected.bundleId)
        assertEquals("new notes", selected.description)
        assertEquals(4, requests.size)
    }

    @Test fun historyStopsAfterOneRestartAndNeverMixesNotes() = runBlocking {
        replies += sourcePage(listOf(row(1)), "first")
        replies += notes(1, "second")
        replies += sourcePage(listOf(row(2)), "second")
        replies += notes(2, "third")
        assertIs<APIResponse.Failure<*>>(api.getBundleHistory("", "", sourceUrl = source))
        assertEquals(4, requests.size)
    }

    @Test fun sourceHistoryRejectsMixedGenerations() = runBlocking {
        replies += sourcePage((1..100).map { row(it) }, "old")
        replies += sourcePage(listOf(row(101)), "new")
        val result = api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false)
        assertIs<APIResponse.Failure<*>>(result)
        assertEquals(2, requests.size)
    }

    @Test fun rejectedHistoryDoesNotPoisonTheNextPickerRead() = runBlocking {
        replies += sourcePage((1..100).map { row(it) }, "old")
        replies += sourcePage(listOf(row(101)), "new")
        assertIs<APIResponse.Failure<*>>(api.getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false))
        replies += sourcePage(listOf(row(102)), "new")
        val picker = newApi().getBundleHistory("", "", sourceUrl = source, includeReleaseNotes = false)
        assertEquals(listOf(102), picker.getOrThrow().map { it.bundleId })
        assertEquals(listOf(0, 100, 0), requests.map { it.getValue("offset").jsonPrimitive.int })
    }

    @Test fun latestIsScopedByChannelAndExactVersionsStillUseHistory() = runBlocking {
        for (channel in listOf(false, true, null)) {
            replies += sourcePage(emptyList())
            api.getLatestBundleForSource(source, channel).getOrThrow()
            val where = requests.remove().getValue("where").jsonObject
            assertEquals(JsonPrimitive(true), where["is_latest"]?.jsonObject?.get("_eq"))
            assertEquals(channel?.let(::JsonPrimitive), where["is_prerelease"]?.jsonObject?.get("_eq"))
        }
        replies += sourcePage(listOf(row(1)))
        api.getBundleForSource(source, false, "v1").getOrThrow()
        assertFalse("is_latest" in requests.remove().getValue("where").jsonObject)
    }

    @Test fun transientDiscoveryFailureRecoversWithoutDiscardingEarlierPages() = runBlocking {
        replies += page((1..100).map(::catalogRow))
        replies += Reply("""{"errors":[{"message":"D1_ERROR: D1 DB is overloaded. Too many resources consumed within a 10 second window."}]}""")
        replies += page(listOf(catalogRow(101)))
        assertEquals(101, api.getBundles().getOrThrow().bundles.first().bundleId)
        assertEquals(listOf(0, 100, 100), requests.map { it.getValue("offset").jsonPrimitive.int })
    }

    @Test fun latestIsChosenBeforePagingEvenWithOldestFirst() = runBlocking {
        val stable = dated(1, "2026-03-01T11:00:00Z")
        val preview = dated(3, "2026-03-03T11:00:00Z", true)
        val other = JsonObject(dated(2, "2026-03-02T11:00:00Z") +
            ("source" to buildJsonObject { put("url", "$source-other") }))
        replies += page(listOf(stable, other, preview))
        val filters = CatalogFilters(sort = "UPDATED_ASC")
        val ids = (0..2).flatMap { offset ->
            api.getBundles(limit = 1, offset = offset, filters = filters).getOrThrow().bundles.map { it.bundleId }
        }
        assertEquals(listOf(2, 3), ids)
        assertEquals(ids, newApi().savedBundles(filters)?.map { it.bundleId })
        assertEquals(listOf(1, 2), api.getBundles(filters = filters.copy(release = "release"))
            .getOrThrow().bundles.map { it.bundleId })
        assertEquals(listOf(1, 2, 3), api.getBundles(filters = filters.copy(release = "all"))
            .getOrThrow().bundles.map { it.bundleId })
        assertEquals(1, requests.size)
    }

    @Test fun timeoutRetriesOnlyTheInterruptedPage() = runBlocking {
        replies += page((1..100).map(::catalogRow))
        replies += Reply("", timeout = true)
        replies += page(listOf(catalogRow(101)))
        assertEquals(101, api.getBundles().getOrThrow().bundles.first().bundleId)
        assertEquals(listOf(0, 100, 100), requests.map { it.getValue("offset").jsonPrimitive.int })
    }

    @Test fun repeatedTimeoutStopsAfterOneRetry() = runBlocking {
        repeat(3) { replies += Reply("", timeout = true) }
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertEquals(2, requests.size)
        assertNull(api.savedBundles(CatalogFilters()))
    }

    private suspend fun mismatchedExactManifest(unhydrated: Boolean) {
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, null)!!
            .replace("version=latest", "version=v1")
        fun manifest(version: String) = """{"download_url":"$source/$version.rvp","created_at":"2026-03-01T11:00:00Z",
            "description":"test","version":"$version"}""".toByteArray()
        val selected = if (unhydrated) JsonPatchBundle("Test", uid.incrementAndGet(), null, null, null, "v1", null,
            temporary.newFolder(), endpoint, false, true, null, true) else bundle(exact = endpoint)
        artifacts[endpoint] = manifest("v1")
        val previous = selected.fetchLatestReleaseInfo()
        assertEquals("v1", previous.version)
        val saved = ExternalBundleMetadataStore.read(selected.bundleDirectory)
        artifacts[endpoint] = manifest("v2")
        val attempted = runCatching { selected.fetchLatestReleaseInfo(refresh = true) }
        assertTrue(attempted.isFailure, "exact v1 accepted v2")
        assertEquals(previous, selected.fetchLatestReleaseInfo())
        assertEquals(saved, ExternalBundleMetadataStore.read(selected.bundleDirectory))
        assertEquals(listOf(endpoint, endpoint), downloads.toList())
    }

    @Test fun exactManifestRejectsAnotherVersion() = runBlocking { mismatchedExactManifest(false) }
    @Test fun unhydratedExactManifestRejectsAnotherVersion() = runBlocking { mismatchedExactManifest(true) }

    @Test fun exactManifestAcceptsEncodedTag() = runBlocking {
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, null)!!
            .replace("version=latest", "version=release%2F1%2Bbuild")
        artifacts[endpoint] = """{"download_url":"$source/1.rvp","created_at":"2026-03-01T11:00:00Z",
            "description":"test","version":"release/1+build"}""".toByteArray()
        assertEquals("release/1+build", bundle(exact = endpoint).fetchLatestReleaseInfo().version)
        assertEquals(listOf(endpoint), downloads.toList())
    }

    private suspend fun exactMetadata(allowedSends: Int, unhydrated: Boolean = false) {
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, null)!!
            .replace("version=latest", "version=v1")
        artifacts[endpoint] = """{"download_url":"$source/1.rvp","created_at":"2026-03-01T11:00:00Z",
            "description":"test","version":"v1"}""".toByteArray()
        val selected = if (unhydrated) JsonPatchBundle("Test", uid.incrementAndGet(), null, null, null, "v1", null,
            temporary.newFolder(), endpoint, false, true, null, true) else bundle(exact = endpoint)
        assertEquals("v1", selected.fetchLatestReleaseInfo().version)
        assertEquals(listOf(endpoint), downloads.toList())
        downloads.clear()
        if (allowedSends > 0) rateLimited += endpoint
        val policy = CatalogRequestPolicy { if (downloads.size < allowedSends) null else "metered" }
        val result = runCatching { withContext(policy) { selected.fetchLatestReleaseInfo(refresh = true) } }
        assertEquals(allowedSends, downloads.size, "exact metadata ignored network change")
        if (allowedSends == 2) assertEquals("v1", result.getOrThrow().version)
        else {
            assertEquals("metered", result.exceptionOrNull()?.message)
            assertEquals("v1", selected.fetchLatestReleaseInfo(refresh = true).version)
            assertEquals(allowedSends + 1, downloads.size)
        }
    }

    @Test fun exactManifestChecksBeforeFirstSend() = runBlocking { exactMetadata(0) }
    @Test fun exactManifestStopsRateLimitRetry() = runBlocking { exactMetadata(1) }
    @Test fun exactManifestRetriesWhileAllowed() = runBlocking { exactMetadata(2) }
    @Test fun unhydratedManifestChecksBeforeFirstSend() = runBlocking { exactMetadata(0, true) }
    @Test fun unhydratedManifestStopsRateLimitRetry() = runBlocking { exactMetadata(1, true) }
    @Test fun unhydratedManifestRetriesWhileAllowed() = runBlocking { exactMetadata(2, true) }

    private suspend fun retryAfterMeteredSwitch(failure: Reply) {
        replies += failure
        replies += sourcePage(listOf(row(2)))
        val policy = CatalogRequestPolicy { if (requests.isEmpty()) null else "metered" }
        val guarded = withContext(policy) { api.getLatestBundleForSource(source, false, forceRefresh = true) }
        assertEquals(1, requests.size, "sent background metadata after switching to mobile data")
        assertIs<APIResponse.Failure<*>>(guarded)
        // A denied retry must not poison the next permitted read or its cache.
        assertEquals("v2", api.getLatestBundleForSource(source, false).getOrThrow()?.version)
        assertEquals(2, requests.size)
    }

    @Test fun meteredSwitchStopsMetadataRetry() = runBlocking { retryAfterMeteredSwitch(Reply("busy", 503)) }
    @Test fun meteredSwitchStopsGraphqlRedirect() = runBlocking {
        var sent = 0
        var automaticRedirects = false
        fun transport(guarded: Boolean) = HttpClient(OkHttp) {
            followRedirects = !guarded
            if (guarded) install(app.universal.patch.manager.network.service.GitLabBundleRedirects)
            engine { config {
                followRedirects(!guarded); followSslRedirects(!guarded)
                addInterceptor { chain ->
                    val request = chain.request()
                    // Intercepting at this layer skips the engine's own automatic redirect loop.
                    automaticRedirects = !guarded
                    val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("synthetic")
                    if (++sent == 1) response.code(307).header("Location", "/second").body("".toResponseBody(null)).build()
                    else response.code(200).body(sourcePage(listOf(row(1))).body.toResponseBody(null)).build()
                }
            } }
        }
        transport(false).use { public -> transport(true).use { guarded ->
            val registry = ExternalBundlesApi(HttpService(json, public, guardedClient = guarded), environment)
            val result = withContext(CatalogRequestPolicy { if (sent > 0) "metered" else null }) {
                registry.getLatestBundleForSource(source, false, forceRefresh = true)
            }
            assertEquals(1, sent, "unchecked registry redirect")
            assertFalse(automaticRedirects, "registry used automatic redirects")
            assertIs<APIResponse.Failure<*>>(result)
            Unit
        } }
    }
    @Test fun meteredSwitchStopsMetadataTimeoutRetry() = runBlocking { retryAfterMeteredSwitch(Reply("", timeout = true)) }
    @Test fun meteredSwitchStopsMetadataOverloadRetry() = runBlocking {
        retryAfterMeteredSwitch(Reply("""{"errors":[{"message":"D1 DB is overloaded"}]}"""))
    }

    @Test fun transientHttpErrorRetriesOnceButDoesNotCacheFailuresAsResults() = runBlocking {
        replies += Reply("Catalog request failed", 503)
        replies += page(listOf(row(2)))
        assertEquals(2, api.getBundles().getOrThrow().bundles.single().bundleId)
        assertEquals(2, requests.size)
    }

    @Test fun backoffStopsEvenForcedRequestsAndDoesNotBlockOtherHosts() = runBlocking {
        replies += Reply("slow down", 429, "60")
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertIs<APIResponse.Failure<*>>(api.getBundles(forceRefresh = true))
        assertEquals(1, requests.size)
        replies += page(listOf(row(1)))
        assertEquals(1, api.getBundleById(1, ExternalBundlesEndpoints.STABLE_HOST).getOrThrow()?.bundleId)
    }

    @Test fun forcedDiscoveryRestartsOnceWhenGenerationChanges() = runBlocking {
        replies += page((1..100).map { row(it) }, "old")
        replies += page(listOf(row(101)), "new")
        replies += page(listOf(row(102)), "new")
        assertEquals(102, api.getBundles(forceRefresh = true).getOrThrow().bundles.single().bundleId)
        assertEquals(listOf(0, 100, 0), requests.map { it.getValue("offset").jsonPrimitive.int })
    }

    @Test fun refreshRejectsAReleaseFromAnotherChannelOrSource() = runBlocking {
        val selected = bundle()
        for (foreign in listOf(
            JsonObject(row(2) + ("is_prerelease" to JsonPrimitive(true))),
            JsonObject(row(3) + ("source" to buildJsonObject { put("url", "$source-other") }))
        )) {
            replies += sourcePage(listOf(foreign))
            assertFails { selected.fetchLatestReleaseInfo(refresh = true) }
            assertEquals("v1", ExternalBundleMetadataStore.read(selected.bundleDirectory)?.version)
        }
        assertEquals(2, requests.size)
    }

    @Test fun repeatedGenerationChangeStopsAfterOneRestart() = runBlocking {
        repeat(2) {
            replies += page((1..100).map { row(it) }, "first$it")
            replies += page(listOf(row(101)), "next$it")
        }
        assertIs<APIResponse.Failure<*>>(api.getBundles(forceRefresh = true))
        assertEquals(4, requests.size)
    }

    @Test fun interruptedRefreshKeepsOneSearchableSnapshotWithoutServingItAsLiveData() = runBlocking {
        replies += page(listOf(catalogRow(12), catalogRow(21)), "old")
        assertEquals(2, api.getBundles().getOrThrow().bundles.size)
        replies += page((100..199).map { row(it) }, "partial")
        replies += Reply("""{"errors":[{"message":"fetch failed"}]}""")
        assertIs<APIResponse.Failure<*>>(api.getBundles(forceRefresh = true))
        val restarted = newApi()
        assertEquals(listOf(12), restarted.savedBundles(CatalogFilters(query = "v12"))?.map { it.bundleId })
        assertNull(restarted.savedBundles(CatalogFilters(packageName = "com.example")))
        assertNull(restarted.savedBundles(CatalogFilters(sourceUrl = source, release = "all")))
        assertEquals(3, requests.size)
    }

    @Test fun malformedCatalogIsNotAValidEmptyPage() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"g"}}""")
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertNull(api.savedBundles(CatalogFilters()))
    }

    @Test fun persistentOverloadIsBoundedAcrossDifferentBundleLookups() = runBlocking {
        repeat(4) { replies += Reply("unavailable", 503) }
        assertIs<APIResponse.Failure<*>>(api.getBundles())
        assertIs<APIResponse.Failure<*>>(api.getLatestBundleForSource(source, true))
        assertIs<APIResponse.Failure<*>>(api.getLatestBundleForSource(source, false))
        assertEquals(2, requests.size)
    }

    @Test fun stableOnlyEmptyLookupKeepsPreviewLatestSnapshot() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source, release = "latest")
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(listOf(dated(2, "2026-01-02T00:00:00Z", true)), "b")
        api.getBundles(filters = filters.copy(sort = "name_asc"), forceRefresh = true).getOrThrow()
        replies += sourcePage(emptyList(), "c")
        assertNull(api.getLatestBundleForSource(source, false, forceRefresh = true).getOrThrow())
        val page = newApi().savedScopedPage(filters.copy(sort = "name_desc"))
        assertEquals("b", page?.catalogGeneration)
        assertEquals(listOf(2), page?.bundles?.map { it.bundleId })
        assertEquals(3, requests.size)
    }

    @Test fun stableOnlyWithdrawalDropsStableRowsOnlyFromLatestSnapshot() = runBlocking {
        val filters = CatalogFilters(sourceUrl = source, release = "latest")
        replies += sourcePage(listOf(dated(1, "2026-01-01T00:00:00Z"), dated(2, "2026-01-02T00:00:00Z", true)), "a")
        api.getBundles(filters = filters).getOrThrow()
        replies += sourcePage(emptyList(), "b")
        assertNull(api.getLatestBundleForSource(source, false, forceRefresh = true).getOrThrow())
        val page = newApi().savedScopedPage(filters)
        assertEquals("a", page?.catalogGeneration)
        assertEquals(listOf(2), page?.bundles?.map { it.bundleId })
    }

    @Test fun packageFilteredFallbackUsesDefinitiveEmptyScope() = runBlocking {
        replies += sourcePage(emptyList(), "b")
        api.getBundles(filters = CatalogFilters(sourceUrl = source, release = "all"), forceRefresh = true).getOrThrow()
        val empty = CatalogFilters(sourceUrl = source, release = "all", packageName = "com.example")
        assertEquals(emptyList(), newApi().savedScopedPage(empty)?.bundles)
        assertEquals(emptyList(), newApi().savedBundles(empty))
        replies += sourcePage(listOf(catalogRow(2)), "c")
        api.getBundles(filters = CatalogFilters(sourceUrl = "$source-2", release = "all"), forceRefresh = true).getOrThrow()
        val listed = CatalogFilters(sourceUrl = "$source-2", release = "all", packageName = "com.example")
        assertNull(newApi().savedScopedPage(listed))
        assertNull(newApi().savedBundles(listed))
    }

    @Test fun historicalReleaseRejectsAnotherReleaseIdentity() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"g","historical_release":{"id":"other","name":"wrong"}}}""")
        assertIs<APIResponse.Failure<*>>(api.getHistoricalRelease("selected", "g"))
        replies += Reply("""{"data":{"catalog_generation":"h","historical_release":{"id":"selected-ok","name":"right"}}}""")
        assertEquals("right", newApi().getHistoricalRelease("selected-ok", "h").getOrThrow().name)
    }

    @Test fun historicalBundlesRequireAnExplicitList() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"g"}}""")
        assertIs<APIResponse.Failure<*>>(newApi().getHistoricalBundles(HistoricalRelease(id = "sel-missing", bundleIds = listOf("b1")), "g"))
        replies += Reply("""{"data":{"catalog_generation":"h","historical_bundles":[]}}""")
        assertEquals(emptyList(), newApi().getHistoricalBundles(HistoricalRelease(id = "sel-empty", bundleIds = listOf("b2")), "h").getOrThrow())
    }

    private fun installedStable(version: String): ExternalGraphqlPatchBundle {
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, false)!!
        val metadata = ExternalBundleMetadata(1, "$source/1.rvp", version = version,
            sourceUrl = source, apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, isPrerelease = false)
        return ExternalGraphqlPatchBundle("Test", uid.incrementAndGet(), null, null, null, version, null,
            temporary.newFolder(), endpoint, true, true, null, true, metadata).also {
            it.patchesJarFile.writeBytes(archive(version))
        }
    }

    @Test fun automaticStableWithdrawalCannotDowngradeInstalledRelease() = runBlocking {
        val bundle = installedStable("4.4.0")
        replies += sourcePage(listOf(JsonObject(dated(2, "2026-01-01T00:00:00Z") + ("version" to JsonPrimitive("4.3.0")))))
        val older = bundle.fetchLatestReleaseInfo(refresh = true)
        assertEquals("4.3.0", older.version)
        assertFalse(bundle.isUpdateAvailable(older), "stable withdrawal advertised a rollback")
        assertFalse(bundle.isUpdateAvailable(older, forNotification = true), "notification advertised a rollback")
        assertFalse(bundle.artifactDiffers(older, "ab".repeat(32)))
        assertNull(bundle.update())
        assertTrue(downloads.isEmpty())
        replies += sourcePage(listOf(JsonObject(dated(3, "2026-01-02T00:00:00Z") + ("version" to JsonPrimitive("4.5.0")))))
        val newer = bundle.fetchLatestReleaseInfo(refresh = true)
        assertEquals("4.5.0", newer.version)
        assertTrue(bundle.isUpdateAvailable(newer), "same-channel upgrade blocked")
    }

    @Test fun automaticPreviewWithdrawalCannotDowngradeInstalledPreview() = runBlocking {
        val bundle = installedPreview(true)
        replies += sourcePage(listOf(JsonObject(dated(2, "2026-01-01T00:00:00Z", true) + ("version" to JsonPrimitive("4.4.0-dev.1")))))
        val older = bundle.fetchLatestReleaseInfo(refresh = true)
        assertEquals("4.4.0-dev.1", older.version)
        assertFalse(bundle.isUpdateAvailable(older), "preview withdrawal advertised a rollback")
        assertNull(bundle.update())
        assertTrue(downloads.isEmpty())
    }

    @Test fun restoredMissingArchiveResolvesCurrentReleaseAfterPriorInstall() = runBlocking {
        val dir = temporary.newFolder()
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, false)!!
        dir.resolve("external_bundle.json").writeText(buildJsonObject {
            put("bundleId", 1); put("downloadUrl", "$source/1.rvp"); put("version", "v1")
            put("sourceUrl", source); put("apiHost", ExternalBundlesEndpoints.REGISTRY_HOST)
            put("isPrerelease", false)
        }.toString())
        dir.resolve("installed_artifact_url").writeText("$source/1.rvp")
        replies += sourcePage(listOf(row(2)))
        val restored = ExternalGraphqlPatchBundle("Test", uid.incrementAndGet(), null, null, null, "v1", null,
            dir, endpoint, true, true, null, true, checkNotNull(ExternalBundleMetadataStore.read(dir)))
        assertEquals("v2", restored.fetchLatestReleaseInfo().version)
        assertEquals(1, requests.size)
    }

    @Test fun pendingLegacyImportStillReusesTheQueuedSnapshot() = runBlocking {
        val dir = temporary.newFolder()
        val endpoint = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST, source, false)!!
        dir.resolve("external_bundle.json").writeText(buildJsonObject {
            put("bundleId", 1); put("downloadUrl", "$source/1.rvp"); put("version", "v1")
            put("sourceUrl", source); put("apiHost", ExternalBundlesEndpoints.REGISTRY_HOST)
            put("isPrerelease", false); put("pendingDiscoveryEndpoint", endpoint)
        }.toString())
        val pending = ExternalGraphqlPatchBundle("Test", uid.incrementAndGet(), null, null, null, "v1", null,
            dir, endpoint, true, true, null, true, checkNotNull(ExternalBundleMetadataStore.read(dir)))
        assertEquals("v1", pending.fetchLatestReleaseInfo().version)
        assertTrue(requests.isEmpty())
    }

    @Test fun appsPagesExposeCatalogGeneration() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"g","packages":[{"name":"com.example.app","app_name":"App","icon_url":"https://icons/app"}]}}""")
        val page = api.getAppsPage(CatalogFilters(release = "all"), 0).getOrThrow()
        assertEquals("g", page.catalogGeneration)
        assertEquals(listOf("com.example.app"), page.apps.map { it.name })
        val query = queries.single()
        assertTrue("catalog_generation" in query, "apps query omitted its catalog generation")
    }

    private fun historicalBody(generation: String, releaseId: String, name: String): String =
        """{"data":{"catalog_generation":"$generation","historical_release":{"id":"$releaseId","name":"$name"}}}"""

    @Test fun historicalIdentityAndGenerationFailuresAreNotCached() = runBlocking {
        replies += Reply(historicalBody("g", "other", "wrong"))
        replies += Reply(historicalBody("g", "selected", "right"))
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getHistoricalRelease("selected", "g"))
        assertEquals("right", clientApi.getHistoricalRelease("selected", "g").getOrThrow().name)
        assertEquals(2, requests.size)
        replies += Reply(historicalBody("h0", "gen-selected", "wronggen"))
        replies += Reply(historicalBody("h", "gen-selected", "right"))
        assertIs<APIResponse.Failure<*>>(clientApi.getHistoricalRelease("gen-selected", "h"))
        assertEquals("right", clientApi.getHistoricalRelease("gen-selected", "h").getOrThrow().name)
        assertEquals(4, requests.size)
    }

    @Test fun pickerRejectsForeignHistoryPublisher() = runBlocking {
        checkPickerHistory(url = "https://github.com/other/patches")
    }

    @Test fun pickerRejectsUnidentifiedHistoryPublisher() = runBlocking {
        checkPickerHistory(url = "")
    }

    @Test fun pickerRejectsForeignHistoryForge() = runBlocking {
        checkPickerHistory(url = "https://gitlab.com/example/patches")
    }

    @Test fun pickerRejectsConflictingHistoryOwner() = runBlocking {
        checkPickerHistory(owner = "other")
    }

    @Test fun pickerRejectsConflictingHistoryRepo() = runBlocking {
        checkPickerHistory(repo = "other")
    }

    @Test fun pickerRejectsWrongHistoryVersion() = runBlocking {
        checkPickerHistory(version = "v2")
    }

    @Test fun pickerRejectsWrongHistoryChannel() = runBlocking {
        checkPickerHistory(prerelease = true)
    }

    @Test fun pickerRechecksHistoryCachedByBrowse() = runBlocking {
        checkPickerHistory(url = "https://github.com/other/patches", browseFirst = true)
    }

    @Test fun pickerRejectsForeignGitLabPort() = runBlocking {
        checkPickerHistory(url = "https://gitlab.com:8443/Group/Patches", publisher = "https://gitlab.com/Group/Patches")
    }

    @Test fun pickerRechecksCachedGitLabPort() = runBlocking {
        checkPickerHistory(url = "https://gitlab.com/Group/Patches", publisher = "https://gitlab.com:8443/Group/Patches",
            browseFirst = true)
    }

    @Test fun pickerRejectsDifferentExplicitPorts() = runBlocking {
        checkPickerHistory(url = "https://gitlab.com:8444/Group/Patches", publisher = "https://gitlab.com:8443/Group/Patches")
    }

    private suspend fun checkPickerHistory(
        url: String = source, owner: String? = null, repo: String? = null,
        version: String = "v1", prerelease: Boolean = false, browseFirst: Boolean = false,
        publisher: String = source,
    ) {
        val release = HistoricalRelease(id = "selected", version = "v1", bundleIds = listOf("1"))
        fun reply(publisher: String, ownerName: String?, repoName: String?, value: String, beta: Boolean): Reply {
            val bundle = buildJsonObject {
                row(1).forEach { (key, entry) -> put(key, entry) }
                put("catalog_id", "1"); put("bundle_type", "rvp")
                put("version", value); put("is_prerelease", beta)
                put("source", buildJsonObject {
                    put("url", publisher)
                    put("source_metadatum", buildJsonObject {
                        ownerName?.let { put("owner_name", it) }
                        repoName?.let { put("repo_name", it) }
                    })
                })
            }
            return Reply("""{"data":{"catalog_generation":"g","historical_bundles":[$bundle]}}""")
        }
        val bad = reply(url, owner, repo, version, prerelease)
        val alias = if (publisher == source) "https://github.com/Example/Patches.git/"
            else publisher.replace("https://gitlab.com", "http://GitLab.COM") + ".git/"
        val good = reply(alias, if (publisher == source) "Example" else "Group", null, "v1", false)
        if (browseFirst) {
            replies += bad
            assertEquals(url, api.getHistoricalBundles(release, "g").getOrThrow().single().sourceUrl)
        }
        replies += bad
        assertIs<APIResponse.Failure<*>>(api.getHistoricalBundles(release, "g", publisher))
        val attempts = if (browseFirst) 2 else 1
        assertEquals(attempts, requests.size)
        // Save the rejected state before the warm retry can replace a stale disk entry.
        val cold = kotlin.io.path.createTempDirectory().toFile()
        try {
            assertTrue(temporary.root.copyRecursively(cold, overwrite = true))
            replies += good
            assertEquals(alias, api.getHistoricalBundles(release, "g", publisher).getOrThrow().single().sourceUrl)
            assertEquals(attempts + 1, requests.size)
            val reopened = ExternalBundlesApi(HttpService(json, client, guardedClient = client),
                object : CatalogEnvironment by environment { override val cacheDir = cold })
            replies += good
            assertEquals(alias, reopened.getHistoricalBundles(release, "g", publisher).getOrThrow().single().sourceUrl)
            assertEquals(attempts + 2, requests.size)
            assertEquals(alias, newApi().getHistoricalBundles(release, "g", publisher).getOrThrow().single().sourceUrl)
            assertEquals(attempts + 2, requests.size)
        } finally {
            cold.deleteRecursively()
        }
    }

    private fun publisherRow(url: String) = JsonObject(row(1) +
        ("source" to buildJsonObject { put("url", url) }))

    private fun requestedAliases(request: JsonObject = requests.single()) = request.getValue("source").jsonObject
        .getValue("url").jsonObject.getValue("_in").jsonArray.map { it.jsonPrimitive.content }

    @Test fun latestRequestsCanonicalGitLabHost() = runBlocking {
        val requested = "https://GITLAB.COM/group/patches"
        val canonical = "https://gitlab.com/group/patches"
        replies += sourcePage(listOf(publisherRow(canonical)))
        val result = api.getLatestBundleForSource(requested, null, forceRefresh = true)
        assertContains(requestedAliases(), canonical)
        assertContains(requestedAliases(), requested)
        assertEquals(canonical, result.getOrThrow()?.sourceUrl)
        for (url in listOf(requested, canonical)) {
            val filters = CatalogFilters(sourceUrl = url, release = "latest")
            assertEquals(canonical, newApi().savedBundles(filters)?.single()?.sourceUrl)
        }
    }

    @Test fun installedHistoryRequestsCanonicalGitLabHost() = runBlocking {
        val canonical = "https://gitlab.com/Group/Patches"
        val node = publisherRow(canonical)
        replies += page(listOf(node))
        replies += page(listOf(JsonObject(node + ("description" to JsonPrimitive("notes")))))
        val result = api.getBundleHistory("Group", "Patches", false, sourceUrl = "HtTp://GitLab.Com/Group/Patches.git/")
        val aliases = requestedAliases(requests.first().getValue("where").jsonObject)
        assertContains(aliases, canonical)
        assertContains(aliases, "http://gitlab.com/Group/Patches.git/")
        assertTrue(aliases.all { it.substringAfter("://").substringAfter('/').trimEnd('/').removeSuffix(".git") == "Group/Patches" })
        assertEquals("notes", result.getOrThrow().single().description)
        assertEquals(2, requests.size)
    }

    @Test fun canonicalRefreshReplacesSavedGitLabHostAlias() = runBlocking {
        val alias = "https://GITLAB.COM/group/patches"
        val canonical = "https://gitlab.com/group/patches"
        val filters = CatalogFilters(sourceUrl = alias, release = "latest")
        replies += sourcePage(listOf(publisherRow(alias)), "before")
        assertEquals(alias, api.getLatestBundleForSource(alias, null, forceRefresh = true).getOrThrow()?.sourceUrl)
        assertEquals(alias, newApi().savedBundles(filters)?.single()?.sourceUrl)
        replies += sourcePage(listOf(publisherRow(canonical)), "after")
        assertEquals(canonical, api.getLatestBundleForSource(canonical, null, forceRefresh = true).getOrThrow()?.sourceUrl)
        assertEquals(canonical, newApi().savedBundles(filters)?.single()?.sourceUrl)
        assertEquals(2, requests.size)
    }

    @Test fun latestAcceptsMixedCaseGitLabReply() = runBlocking {
        val reply = "HTTPS://GitLab.COM/Group/Patches.git/"
        replies += sourcePage(listOf(publisherRow(reply)))
        val result = api.getLatestBundleForSource("https://gitlab.com/Group/Patches", null, forceRefresh = true)
        assertEquals(reply, result.getOrNull()?.sourceUrl)
        val filters = CatalogFilters(sourceUrl = reply, release = "latest")
        assertEquals(reply, newApi().savedBundles(filters)?.single()?.sourceUrl)
        assertEquals(1, requests.size)
    }

    @Test fun installedHistoryAcceptsCanonicalDetailAfterMixedGitLabIndex() = runBlocking {
        val index = "HTTPS://GitLab.COM/Group/Patches.git/"
        val canonical = "https://gitlab.com/Group/Patches"
        replies += page(listOf(publisherRow(index)))
        replies += page(listOf(JsonObject(publisherRow(canonical) + ("description" to JsonPrimitive("notes")))))
        val result = api.getBundleHistory("Group", "Patches", false, sourceUrl = canonical, includeReleaseNotes = true)
        assertEquals(2, requests.size)
        val release = result.getOrThrow().single()
        assertEquals(index, release.sourceUrl)
        assertEquals("notes", release.description)
    }

    @Test fun installedHistoryChecksDetailPublisherAndArtifactAfterMixedGitLabIndex() = runBlocking {
        val canonical = "https://gitlab.com/Group/Patches"
        val valid = publisherRow(canonical)
        for (detail in listOf(
            publisherRow(canonical.lowercase()), publisherRow("https://github.com/Group/Patches"),
            publisherRow("https://user@gitlab.com/Group/Patches"),
            JsonObject(valid + ("file_hash" to JsonPrimitive("sha256:" + "ab".repeat(32)))),
            JsonObject(valid + ("download_url" to JsonPrimitive("https://example.org/other.rvp"))),
            JsonObject(valid + ("version" to JsonPrimitive("v2"))),
            JsonObject(valid + ("is_prerelease" to JsonPrimitive(true)))
        )) {
            replies += page(listOf(publisherRow("HTTPS://GitLab.COM/Group/Patches.git/")))
            replies += page(listOf(detail))
            val result = api.getBundleHistory("Group", "Patches", false, sourceUrl = canonical,
                includeReleaseNotes = true, forceRefresh = true)
            assertEquals(2, requests.size)
            assertIs<APIResponse.Failure<*>>(result)
            requests.clear()
        }
    }

    @Test fun installedHistoryAcceptsMixedCaseGitLabReply() = runBlocking {
        val reply = "https://GITLAB.COM/group/patches"
        replies += page(listOf(publisherRow(reply)))
        val result = api.getBundleHistory("group", "patches", false,
            sourceUrl = "https://gitlab.com/group/patches", includeReleaseNotes = false)
        assertEquals(reply, result.getOrNull()?.single()?.sourceUrl)
        assertEquals(1, requests.size)
    }

    @Test fun gitLabSourceAliasesIgnoreOnlySchemeAndHostCase() {
        val left = "HTTPS://GitLab.COM/Group/Patches.git/"
        val right = "http://GITLAB.com/Group/Patches"
        assertTrue(sourceUrlMatches(left, right))
        assertTrue(sourceUrlMatches(right, left))
        assertFalse(sourceUrlMatches(left, right.lowercase()))
        assertFalse(sourceUrlMatches(left, "https://gitlab.com.example/Group/Patches"))
    }

    @Test fun gitLabLookupRejectsForeignHostsAndWrongPathCase() = runBlocking {
        val url = "https://GITLAB.COM/Group/Patches"
        for (other in listOf("gitlab.com/Group/patches", "gitlab.com/group/Patches", "github.com/Group/Patches",
            "gitlab.com.example/Group/Patches", "gitlab.com@other.example/Group/Patches")) {
            val node = publisherRow("https://$other")
            replies += sourcePage(listOf(node))
            assertIs<APIResponse.Failure<*>>(api.getLatestBundleForSource(url, false, forceRefresh = true))
            replies += page(listOf(node))
            assertIs<APIResponse.Failure<*>>(api.getBundleHistory("Group", "Patches", false,
                sourceUrl = url, includeReleaseNotes = false, forceRefresh = true))
            assertEquals(2, requests.size)
            requests.clear()
        }
    }

    @Test fun pickerKeepsGitLabPathCaseAndAcceptsCanonicalHost() = runBlocking {
        val release = HistoricalRelease(id = "selected", version = "v1", bundleIds = listOf("1"))
        val requested = "https://GITLAB.COM/Group/Patches"
        val canonical = "https://gitlab.com/Group/Patches"
        fun reply(url: String): Reply {
            val node = JsonObject(publisherRow(url) + ("catalog_id" to JsonPrimitive("1")))
            return Reply("""{"data":{"catalog_generation":"g","historical_bundles":[$node]}}""")
        }
        replies += reply(canonical.lowercase())
        assertIs<APIResponse.Failure<*>>(api.getHistoricalBundles(release, "g", requested))
        replies += reply(canonical)
        assertEquals(canonical, api.getHistoricalBundles(release, "g", requested).getOrThrow().single().sourceUrl)
        assertEquals(2, requests.size)
    }

    @Test fun githubLookupStillIncludesLowercasePathAliases() = runBlocking {
        replies += sourcePage(listOf(row(1)))
        val result = api.getLatestBundleForSource("HTTP://GitHub.Com/Example/Patches.git/", false)
        assertContains(requestedAliases(), source)
        assertEquals(source, result.getOrThrow()?.sourceUrl)
    }

    @Test fun foreignHistoricalBundleIsNotCached() = runBlocking {
        rejectedHistoryRows(listOf(JsonObject(row(2) + ("catalog_id" to JsonPrimitive("b2")))))
    }

    @Test fun missingHistoricalIdIsNotCached() = runBlocking { rejectedHistoryRows(listOf(row(2))) }

    @Test fun numericHistoricalIdIsNotCached() = runBlocking {
        rejectedHistoryRows(listOf(JsonObject(row(2) + ("catalog_id" to JsonPrimitive(1)))))
    }

    @Test fun duplicateHistoricalIdIsNotCached() = runBlocking {
        rejectedHistoryRows((1..2).map { JsonObject(row(it) + ("catalog_id" to JsonPrimitive("1"))) })
    }

    private suspend fun rejectedHistoryRows(invalid: List<JsonObject>) {
        val release = HistoricalRelease(id = "selected", bundleIds = listOf("1"))
        val good = JsonObject(row(1) + ("catalog_id" to JsonPrimitive("1")))
        replies += Reply("""{"data":{"catalog_generation":"g","historical_bundles":${JsonArray(invalid)}}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_bundles":[$good]}}""")
        assertIs<APIResponse.Failure<*>>(api.getHistoricalBundles(release, "g"))
        assertEquals(1, api.getHistoricalBundles(release, "g").getOrThrow().single().bundleId)
        assertEquals(1, newApi().getHistoricalBundles(release, "g").getOrThrow().single().bundleId)
        assertTrue(queries.all { "catalog_id" in it })
        assertEquals(2, requests.size)
    }

    @Test fun historicalBundlesMismatchedGenerationIsNotCached() = runBlocking {
        val release = HistoricalRelease(id = "selected", bundleIds = listOf("b1"))
        val rows = JsonArray(listOf(JsonObject(row(1) + ("catalog_id" to JsonPrimitive("b1"))))).toString()
        replies += Reply("""{"data":{"catalog_generation":"g0","historical_bundles":$rows}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_bundles":$rows}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getHistoricalBundles(release, "g"))
        assertEquals(1, clientApi.getHistoricalBundles(release, "g").getOrThrow().single().bundleId)
        assertEquals(2, requests.size)
    }

    private val selectedApp = CatalogFilters(packageName = "com.example@1.2", exactPackage = true, release = "all")

    private fun appIndex(ids: IntRange, generation: String = "g"): Reply {
        val links = ids.joinToString(",") { """{"bundle_id":"c$it","unrestricted":true}""" }
        return Reply("""{"data":{"catalog_generation":"$generation","historical_apps":[
            {"package_name":"com.example.other","bundles":[{"bundle_id":"other","unrestricted":true}]},
            {"package_name":"com.example","bundles":[{"bundle_id":"wrong","versions":["2"]},
            {"bundle_id":"c1","versions":["1.2"]},$links]}]}}""")
    }

    private fun appRelease(id: Int, preview: Boolean = false) = JsonObject(row(id) + mapOf(
        "catalog_id" to JsonPrimitive("c$id"), "is_prerelease" to JsonPrimitive(preview),
        "metadata_status" to JsonPrimitive("verified")))

    private fun simpleApps(generation: String) = Reply(
        """{"data":{"catalog_generation":"$generation","packages":[{"name":"com.example","app_name":"App"}]}}"""
    )

    private suspend fun refreshedAppHistory(filtered: Boolean, populated: Boolean, reopen: Boolean) {
        if (populated) {
            replies += appIndex(2..2, "a")
            replies += page(listOf(appRelease(2)), "a")
        } else replies += Reply("""{"data":{"catalog_generation":"a","historical_apps":[]}}""")
        val old = api.getBundles(filters = selectedApp).getOrThrow()
        assertEquals(if (populated) listOf(2) else emptyList(), old.bundles.map { it.bundleId })
        assertEquals("a", old.catalogGeneration)

        val filters = if (filtered) selectedApp.copy(release = "latest") else CatalogFilters(release = "all")
        if (filtered) {
            replies += appIndex(3..3, "b")
            replies += Reply("""{"data":{"catalog_generation":"b","m0":[{"catalog_id":"c3"}]}}""")
        } else replies += simpleApps("b")
        val apps = api.getAppsPage(filters, forceRefresh = true).getOrThrow()
        assertEquals("b", apps.catalogGeneration)
        assertEquals(listOf("com.example"), apps.apps.map { it.name })

        val reader = if (reopen) newApi() else api
        val before = requests.size
        if (!filtered) replies += appIndex(3..3, "b")
        replies += page(listOf(appRelease(3)), "b")
        repeat(2) {
            val current = reader.getBundles(filters = selectedApp).getOrThrow()
            assertEquals("b", current.catalogGeneration)
            assertEquals(listOf(3), current.bundles.map { it.bundleId })
        }
        assertEquals(if (filtered) 1 else 2, requests.size - before)
        assertEquals(listOf(3), newApi().savedBundles(selectedApp, "b")?.map { it.bundleId })
    }

    @Test fun simpleAppsRefreshSupersedesEmptyHistory() = runBlocking {
        refreshedAppHistory(filtered = false, populated = false, reopen = false)
    }

    @Test fun simpleAppsRefreshSupersedesPopulatedHistoryAfterReopen() = runBlocking {
        refreshedAppHistory(filtered = false, populated = true, reopen = true)
    }

    @Test fun filteredAppsRefreshSupersedesPopulatedHistory() = runBlocking {
        refreshedAppHistory(filtered = true, populated = true, reopen = false)
    }

    @Test fun filteredAppsRefreshSupersedesEmptyHistoryAfterReopen() = runBlocking {
        refreshedAppHistory(filtered = true, populated = false, reopen = true)
    }

    @Test fun appsRefreshCannotOvertakeNewerBundleRefresh() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        replies += simpleApps("a")
        replies += page(listOf(catalogRow(5)), "b")
        val policy = CatalogRequestPolicy { ready.complete(Unit); resume.await(); null }
        val apps = async(policy, start = CoroutineStart.UNDISPATCHED) {
            api.getAppsPage(CatalogFilters(release = "all"), forceRefresh = true)
        }
        kotlinx.coroutines.withTimeout(10_000) { ready.await() }
        val refresh = async(start = CoroutineStart.UNDISPATCHED) { api.getBundles(forceRefresh = true) }
        resume.complete(Unit)
        assertEquals("a", apps.await().getOrThrow().catalogGeneration)
        assertEquals("b", refresh.await().getOrThrow().catalogGeneration)
        replies += appIndex(3..3, "b")
        replies += page(listOf(appRelease(3)), "b")
        repeat(2) {
            assertEquals("b", api.getBundles(filters = selectedApp).getOrThrow().catalogGeneration)
        }
        assertEquals(4, requests.size)
    }

    @Test fun simpleAppsRefreshRejectsRawMissWithoutHistory() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"a","historical_apps":[]}}""")
        assertTrue(api.getApps(selectedApp).getOrThrow().isEmpty())
        replies += simpleApps("b")
        api.getAppsPage(CatalogFilters(release = "all"), forceRefresh = true).getOrThrow()
        // The server can move again between the Apps refresh and opening the package.
        replies += appIndex(3..3, "c")
        replies += page(listOf(appRelease(3)), "c")
        repeat(2) {
            val current = api.getBundles(filters = selectedApp).getOrThrow()
            assertEquals("c", current.catalogGeneration)
            assertEquals(listOf(3), current.bundles.map { it.bundleId })
        }
        assertEquals(4, requests.size)
    }

    @Test fun appsRefreshRetiresSavedAppHistoryForOfflineReads() = runBlocking {
        replies += appIndex(2..2, "a")
        replies += page(listOf(appRelease(2)), "a")
        assertEquals(listOf(2), api.getBundles(filters = selectedApp).getOrThrow().bundles.map { it.bundleId })

        replies += simpleApps("b")
        api.getAppsPage(CatalogFilters(release = "all"), forceRefresh = true).getOrThrow()

        assertNull(api.savedBundles(selectedApp))
        assertNull(api.savedScopedPage(selectedApp))
        val reopened = newApi()
        assertNull(reopened.savedBundles(selectedApp))
        assertNull(reopened.savedScopedPage(selectedApp))
    }

    @Test fun appsRefreshRetiresEmptySavedAppHistoryForOfflineReads() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"a","historical_apps":[]}}""")
        assertTrue(api.getBundles(filters = selectedApp).getOrThrow().bundles.isEmpty())

        replies += simpleApps("b")
        api.getAppsPage(CatalogFilters(release = "all"), forceRefresh = true).getOrThrow()

        assertNull(api.savedBundles(selectedApp))
        assertNull(api.savedScopedPage(selectedApp))
        assertNull(newApi().savedBundles(selectedApp))
    }

    @Test fun exactAppLookupRestoresFullIndexPagesAfterAShrink() = runBlocking {
        fun rows(prefix: String, count: Int) = (1..count).joinToString(",") {
            """{"package_name":"$prefix.$it"}"""
        }
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[${rows("other", 100)}]}}""")
        replies += Reply("""{"code":"response_too_large"}""", 422)
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[${rows("middle", 50)}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[
            {"package_name":"com.example","bundles":[{"bundle_id":"c1","unrestricted":true}]}]}}""")
        replies += page(listOf(appRelease(1)))
        val result = api.getBundles(filters = selectedApp).getOrThrow()
        assertEquals(listOf(1), result.bundles.map { it.bundleId })
        assertEquals(listOf("100", "100", "50", "100"),
            requests.take(4).map { it.getValue("limit").jsonPrimitive.content })
    }

    @Test fun appHistoryRestartGetsAFreshRequestBudget() = runBlocking {
        fun appsPage(generation: String, first: Int) = Reply(
            """{"data":{"catalog_generation":"$generation","historical_apps":[${(first until first + 100).joinToString(",") { """{"package_name":"other.$it"}""" }}]}}"""
        )
        repeat(40) { replies += appsPage("g", it * 100) }
        replies += Reply("""{"errors":[{"message":"Catalog changed; restart history pagination"}]}""")
        repeat(40) { replies += appsPage("new", it * 100) }
        replies += Reply("""{"data":{"catalog_generation":"new","historical_apps":[
            {"package_name":"com.example","bundles":[{"bundle_id":"c1","unrestricted":true}]}]}}""")
        replies += page(listOf(appRelease(1)), "new")
        val result = api.getBundles(filters = selectedApp).getOrThrow()
        assertEquals(listOf(1), result.bundles.map { it.bundleId })
        assertEquals("new", result.catalogGeneration)
        assertEquals(83, requests.size)
    }

    @Test fun appHistoryCannotPublishAnOlderCachedMissAfterRefresh() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"old","historical_apps":[]}}""")
        assertTrue(api.getApps(selectedApp).getOrThrow().isEmpty())
        replies += page(listOf(catalogRow(5)))
        api.getBundles(forceRefresh = true).getOrThrow()
        replies += appIndex(2..2)
        replies += page(listOf(appRelease(1)))
        assertEquals(listOf(1), api.getBundles(filters = selectedApp).getOrThrow().bundles.map { it.bundleId })
        assertEquals(4, requests.size)
    }

    @Test fun appHistoryRejectsNumericCatalogIdInsteadOfCoercingIt() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[
            {"package_name":"com.example","bundles":[{"bundle_id":"123","unrestricted":true}]}]}}""")
        replies += page(listOf(JsonObject(row(1) + ("catalog_id" to JsonPrimitive(123)))))
        assertIs<APIResponse.Failure<*>>(api.getBundles(filters = selectedApp))
        assertEquals(2, requests.size)
        assertNull(newApi().savedBundles(selectedApp))
    }

    @Test fun appHistorySharesOneBudgetAcrossIndexAndBundleBatches() = runBlocking {
        replies += appIndex(2..4480)
        repeat(64) { replies += page(emptyList()) }
        assertIs<APIResponse.Failure<*>>(api.getBundles(filters = selectedApp))
        assertEquals(64, requests.size)
        assertNull(newApi().savedBundles(selectedApp))
    }

    @Test fun appHistoryStopsAtAnIncompatibleExactRecordOnTheSecondPage() = runBlocking {
        val rows = (1..100).joinToString(",") { """{"package_name":"app.$it"}""" }
        val more = (101..199).joinToString(",") { """{"package_name":"org.$it"}""" }
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[$rows]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[
            {"package_name":"com.example","bundles":[{"bundle_id":"123","versions":["2"]}]},$more
        ]}}""")
        assertTrue(api.getBundles(filters = selectedApp).getOrThrow().bundles.isEmpty())
        assertEquals(2, requests.size)
        assertEquals(JsonPrimitive(100), requests.last()["offset"])
        assertEquals(JsonPrimitive("g"), requests.last()["generation"])
    }

    @Test fun exactAppHistoryBatchesIdsBeforeSortingAndPaging() = runBlocking {
        replies += page(emptyList())
        api.getBundles().getOrThrow()
        replies += appIndex(2..71)
        val sorted = (1..71).sortedBy { "c$it" }
        sorted.chunked(70).forEach { replies += page(it.map { id -> appRelease(id) }) }
        val first = api.getBundles(filters = selectedApp, limit = 2).getOrThrow()
        assertEquals(listOf(71, 70), first.bundles.map { it.bundleId })
        assertEquals(listOf(69, 68), api.getBundles(filters = selectedApp, limit = 2, offset = 2)
            .getOrThrow().bundles.map { it.bundleId })
        assertEquals(4, requests.size)
        assertEquals(sorted.map { "c$it" }, requests.drop(2).flatMap {
            val where = it.getValue("where").jsonObject
            assertFalse("is_latest" in where || "patches" in where)
            where.getValue("catalog_id").jsonObject.getValue("_in").jsonArray.map { id -> id.jsonPrimitive.content }
        })
        val reopened = newApi()
        assertEquals(emptyList(), reopened.savedBundles(CatalogFilters()))
        assertEquals(first.bundles, reopened.savedScopedPage(selectedApp)?.bundles?.take(2))
        assertNull(reopened.savedBundles(selectedApp, "other"))
    }

    @Test fun exactAppHistoryRespectsBothReleaseChannels() = runBlocking {
        for (preview in listOf(false, true)) {
            val filters = selectedApp.copy(release = if (preview) "prerelease" else "release")
            replies += appIndex(2..2)
            replies += page(listOf(appRelease(1), appRelease(2, true)))
            val result = api.getBundles(filters = filters, forceRefresh = true).getOrThrow()
            assertEquals(listOf(if (preview) 2 else 1), result.bundles.map { it.bundleId })
            val where = requests.last().getValue("where").jsonObject
            assertEquals(JsonPrimitive(preview), where.getValue("is_prerelease").jsonObject["_eq"])
        }
    }

    @Test fun exactAppHistoryRestartsOnGenerationChangeAndRejectsStaleOrForeignRows() = runBlocking {
        replies += appIndex(2..2)
        replies += page(listOf(appRelease(1)), "new")
        replies += appIndex(2..2, "new")
        replies += page(listOf(appRelease(2)), "new")
        val current = api.getBundles(filters = selectedApp).getOrThrow()
        assertEquals(listOf(2), current.bundles.map { it.bundleId })
        assertEquals("new", current.catalogGeneration)
        for (bad in listOf(page(listOf(appRelease(1))).copy(stale = true), page(listOf(appRelease(3))))) {
            replies += appIndex(2..2)
            replies += bad
            assertIs<APIResponse.Failure<*>>(api.getBundles(filters = selectedApp, forceRefresh = true))
            assertEquals(current.bundles, newApi().savedBundles(selectedApp))
        }
        assertEquals(8, requests.size)
        assertTrue(queries.all { "catalog_generation" in it })
    }

    @Test fun exactAppLatestAndSourceHistoryKeepTheirExistingScope() = runBlocking {
        replies += page(listOf(appRelease(1)))
        replies += appIndex(2..2)
        val latest = api.getBundles(filters = selectedApp.copy(release = "latest")).getOrThrow()
        assertEquals(listOf(1), latest.bundles.map { it.bundleId })
        assertTrue("is_latest" in requests.first().getValue("where").jsonObject)
        replies += sourcePage(listOf(appRelease(2)))
        val scoped = api.getBundles(filters = selectedApp.copy(sourceUrl = source)).getOrThrow()
        assertEquals(listOf(2), scoped.bundles.map { it.bundleId })
        assertTrue("source" in requests.last())
    }

    @Test fun releaseAppsUseIndexedMatchesAndStopAfterConfirmedHits() = runBlocking {
        val links = (1..400).joinToString(",") { """{"bundle_id":"b$it"}""" }
        val rows = (1..30).joinToString(",") { """{"package_name":"org.app$it","bundles":[$links]}""" }
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[$rows]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","m0":[{"catalog_id":"b1"}],"m1":[],"m2":[],"m3":[]}}""")
        val page = newApi().getAppsPage(CatalogFilters(release = "release"), 0, forceRefresh = true)
        assertTrue("distinct_on" !in queries.elementAt(1))
        assertEquals(30, page.getOrThrow().apps.size)
        assertEquals(2, requests.size)
    }

    @Test fun releaseAppsCheckLateMatchesBeforeExcludingAnApp() = runBlocking {
        val links = (100..380).joinToString(",") { """{"bundle_id":"b$it"}""" }
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[
            {"package_name":"org.late","bundles":[$links]},
            {"package_name":"org.miss","bundles":[{"bundle_id":"b100"}]}
        ]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","m0":[],"m1":[],"m2":[],"m3":[]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","m0":[{"catalog_id":"b380"}]}}""")
        val page = newApi().getAppsPage(CatalogFilters(release = "release"), 0, forceRefresh = true)
        assertEquals(listOf("org.late"), page.getOrThrow().apps.map { it.name })
        assertEquals(3, requests.size)
    }

    @Test fun latestAppsMatchCandidatesWithoutScanningTheCatalog() = runBlocking {
        val rows = (1..60).joinToString(",") {
            """{"package_name":"org.app$it","bundles":[{"bundle_id":"current"}]}"""
        }
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[
            {"package_name":"org.old","bundles":[{"bundle_id":"old"}]},$rows
        ]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","m0":[{"catalog_id":"current"}]}}""")
        val filters = CatalogFilters(release = "latest")
        val reader = newApi()
        val first = reader.getAppsPage(filters, 0, forceRefresh = true)
        assertTrue("AppBundleMatches" in queries.elementAt(1))
        val match = requests.elementAt(1)
        assertEquals(JsonPrimitive(true), match.getValue("scope").jsonObject.getValue("is_latest").jsonObject["_eq"])
        assertEquals(setOf("old", "current"), match.getValue("ids0").jsonArray.map { it.jsonPrimitive.content }.toSet())
        assertEquals((1..30).map { "org.app$it" }, first.getOrThrow().apps.map { it.name })
        assertEquals((31..60).map { "org.app$it" }, reader.getAppsPage(filters, 30).getOrThrow().apps.map { it.name })
        assertEquals(2, requests.size)
    }

    @Test fun deepLatestAppsUseScopedLookup() = runBlocking {
        fun pageOf(start: Int) = Reply("""{"data":{"catalog_generation":"g","historical_apps":[${(start until start + 100).joinToString(",") { """{"package_name":"org.app$it","bundles":[{"bundle_id":"b1","unrestricted":true}]}""" }}]}}""")
        replies += pageOf(0)
        replies += Reply("""{"data":{"catalog_generation":"g","bundle":[{"catalog_id":"b1"}]}}""")
        for (start in 100..500 step 100) replies += pageOf(start)
        val page = newApi().getAppsPage(CatalogFilters(release = "latest"), 512)
        assertEquals(30, page.getOrThrow().apps.size)
        assertEquals("org.app512", page.getOrThrow().apps.first().name)
        assertTrue(queries.any { "AppScopeBundles" in it })
    }

    @Test fun scopedAppsUseIndexedBundleLookup() = runBlocking {
        replies += appIndex(2..3)
        replies += Reply("""{"data":{"catalog_generation":"g","bundle":[{"catalog_id":"c1"}]}}""")
        val page = newApi().getAppsPage(CatalogFilters(release = "latest", sourceUrl = source), 0, forceRefresh = true)
        assertTrue("AppScopeBundles" in queries.last())
        assertEquals(listOf("com.example"), page.getOrThrow().apps.map { it.name })
        assertTrue("distinct_on" !in queries.last())
    }

    @Test fun filteredAppsPageKeepsCatalogGeneration() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[{"package_name":"com.example.app","app_name":"App","bundles":[{"bundle_id":"b1","versions":[],"unrestricted":true}]}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g1","bundle":[{"catalog_id":"b1"}]}}""")
        val page = newApi().getAppsPage(filters, 0, forceRefresh = true).getOrThrow()
        assertEquals("g1", page.catalogGeneration)
        assertEquals(listOf("com.example.app"), page.apps.map { it.name })
    }

    @Test fun filteredAppsReuseFirstIndexForNextPage() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        val rows = (1..60).joinToString(",") {
            """{"package_name":"org.app$it","bundles":[{"bundle_id":"b1","unrestricted":true}]}"""
        }
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[$rows]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g1","bundle":[{"catalog_id":"b1"}]}}""")
        val api = newApi()
        assertEquals(30, api.getAppsPage(filters, 0, forceRefresh = true).getOrThrow().apps.size)
        assertEquals((31..60).map { "org.app$it" },
            api.getAppsPage(filters, 30, forceRefresh = false).getOrThrow().apps.map { it.name })
        assertEquals(2, requests.size)
    }

    @Test fun missingAppsGenerationAllowsCorrectedReply() = runBlocking {
        correctedAppsReply("""{"data":{"packages":[]}}""")
    }

    @Test fun missingPackagesAllowsCorrectedReply() = runBlocking {
        correctedAppsReply("""{"data":{"catalog_generation":"g"}}""")
    }

    private suspend fun correctedAppsReply(body: String) {
        val api = newApi()
        val filters = CatalogFilters(release = "all")
        replies += Reply(body)
        replies += Reply("""{"data":{"catalog_generation":"g","packages":[]}}""")
        assertIs<APIResponse.Failure<*>>(api.getAppsPage(filters, 0, forceRefresh = true))
        assertEquals("g", api.getAppsPage(filters, 0, forceRefresh = false).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
    }

    @Test fun appsQueryRequiresGenerationAndPackages() = runBlocking {
        val bodies = listOf(
            """{"data":{"packages":[]}}""",
            """{"data":{"catalog_generation":"","packages":[]}}""",
            """{"data":{"catalog_generation":"g"}}""",
        )
        for (body in bodies) {
            replies += Reply(body)
            assertIs<APIResponse.Failure<*>>(newApi().getAppsPage(CatalogFilters(release = "all"), 0, forceRefresh = true))
        }
    }

    private fun installedDated(id: Int, created: String?, pushed: String?): JsonObject =
        JsonObject(row(id) + buildMap {
            if (created != null) put("created_at", JsonPrimitive(created))
            put("source", buildJsonObject {
                put("url", source)
                put("source_metadatum", buildJsonObject {
                    put("owner_name", "example"); put("repo_name", "patches")
                    if (pushed != null) put("repo_pushed_at", JsonPrimitive(pushed))
                })
            })
        })

    @Test fun installedHistoryOrdersByReleaseTimeBeforeLimit() = runBlocking {
        val earlier = installedDated(1, "2026-04-01T00:00:00Z", null)
        val fallbackNewer = installedDated(2, null, "2026-05-01T00:00:00Z")
        replies += page(listOf(earlier, fallbackNewer))
        val history = api.getBundleHistory("example", "patches", limit = 1, sourceUrl = source,
            includeReleaseNotes = false).getOrThrow()
        assertEquals(listOf(2), history.map { it.bundleId })
    }

    @Test fun filteredAppsPageRejectsBlankGeneration() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        replies += Reply("""{"data":{"catalog_generation":"","historical_apps":[{"package_name":"com.example.app","app_name":"App","bundles":[{"bundle_id":"b1","versions":[],"unrestricted":true}]}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[{"package_name":"com.example.app","app_name":"App","bundles":[{"bundle_id":"b1","versions":[],"unrestricted":true}]}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g1","bundle":[{"catalog_id":"b1"}]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(filters, 0, forceRefresh = true))
        val page = clientApi.getAppsPage(filters, 0, forceRefresh = false).getOrThrow()
        assertEquals("g1", page.catalogGeneration)
        assertEquals(listOf("com.example.app"), page.apps.map { it.name })
        assertEquals(3, requests.size)
        Unit
    }

    @Test fun filteredAppsGenerationChangeRetries() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[{"package_name":"com.example.app","app_name":"App","bundles":[{"bundle_id":"b1","versions":[],"unrestricted":true}]}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g2","bundle":[{"catalog_id":"b1"}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g2","historical_apps":[{"package_name":"com.example.app","app_name":"App","bundles":[{"bundle_id":"b1","versions":[],"unrestricted":true}]}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g2","bundle":[{"catalog_id":"b1"}]}}""")
        val page = newApi().getAppsPage(filters, 0, forceRefresh = true).getOrThrow()
        assertEquals("g2", page.catalogGeneration)
        assertEquals(listOf("com.example.app"), page.apps.map { it.name })
        assertEquals(4, requests.size)
    }

    @Test fun packageFilteredAppsIndexGenerationChangeRereadsDiscovery() = runBlocking {
        val catalogRow = JsonObject(row(1) + mapOf(
            "catalog_id" to JsonPrimitive("c1"),
            "source" to buildJsonObject { put("url", source) }))
        val filters = CatalogFilters(sourceUrl = source, release = "all")
        replies += sourcePage(listOf(catalogRow), "g2")
        api.getBundles(filters = filters, forceRefresh = true).getOrThrow()
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[]}}""")
        replies += sourcePage(listOf(catalogRow), "g1")
        replies += Reply("""{"data":{"catalog_generation":"g1","historical_apps":[{"package_name":"com.example","app_name":"App","bundles":[{"bundle_id":"c1","versions":[],"unrestricted":true}]}]}}""")
        val result = api.getBundles(filters = filters.copy(packageName = "com.example")).getOrThrow()
        assertEquals(listOf(1), result.bundles.map { it.bundleId })
        assertEquals(5, requests.size)
    }

    @Test fun numericAppsGenerationIsRejectedAndNotCached() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        replies += Reply("""{"data":{"catalog_generation":123,"historical_apps":[]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(filters, 0, forceRefresh = true))
        assertEquals("g", clientApi.getAppsPage(filters, 0).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
    }

    @Test fun booleanAppsGenerationIsRejectedAndNotCached() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        replies += Reply("""{"data":{"catalog_generation":true,"historical_apps":[]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(filters, 0, forceRefresh = true))
        assertEquals("g", clientApi.getAppsPage(filters, 0).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
    }

    @Test fun emptyExactAliasKeepsCanonicalLatest() = runBlocking { emptyExactAlias("latest") }
    @Test fun emptyExactAliasHistoryKeepsCanonicalLatest() = runBlocking { emptyExactAlias("all") }

    private suspend fun emptyExactAlias(release: String) {
        val canonical = CatalogFilters(sourceUrl = source)
        val alias = CatalogFilters(sourceUrl = "$source/", release = release)
        replies += sourcePage(listOf(row(1)), "a")
        api.getBundles(filters = canonical).getOrThrow()
        replies += sourcePage(emptyList(), "b")
        assertTrue(api.getBundles(filters = alias, forceRefresh = true).getOrThrow().bundles.isEmpty())
        replies += sources(1..1, "c")
        api.getSources(forceRefresh = true).getOrThrow()
        assertEquals(listOf(1), newApi().savedBundles(canonical)?.map { it.bundleId })
        assertTrue(newApi().savedBundles(alias).isNullOrEmpty())
        assertEquals(3, requests.size)
    }

    @Test fun savedLatestPrefersExactSourceOverAlias() = runBlocking { mixedSources(true) }
    @Test fun globalFallbackPrefersExactSourceOverAlias() = runBlocking { mixedSources(false) }

    private suspend fun mixedSources(scoped: Boolean) {
        val filters = CatalogFilters(sourceUrl = source)
        if (scoped) {
            replies += sourcePage(listOf(row(3)), "old")
            api.getBundles(filters = filters).getOrThrow()
        }
        val alias = JsonObject(row(2) + ("source" to buildJsonObject { put("url", "$source.git") }))
        replies += page(listOf(alias, row(1)), "new")
        assertEquals(2, api.getBundles(forceRefresh = true).getOrThrow().bundles.size)
        val reopened = newApi()
        assertEquals(listOf(1), reopened.savedBundles(filters)?.map { it.bundleId })
        assertTrue(reopened.savedBundles(filters.copy(version = "v2"))!!.isEmpty())
        if (scoped) assertEquals(listOf(1), reopened.savedScopedPage(filters)?.bundles?.map { it.bundleId })
    }

    @Test fun latestAliasSnapshotKeepsCanonicalRows() = runBlocking {
        val alias = "$source/"
        val filters = CatalogFilters(sourceUrl = alias, release = "latest")
        replies += sourcePage(listOf(row(1)), "a")
        assertEquals(1, api.getLatestBundleForSource(alias, null, forceRefresh = true).getOrThrow()?.bundleId)
        assertEquals(listOf(1), newApi().savedBundles(filters)?.map { it.bundleId })
        assertEquals("a", newApi().savedScopedPage(filters)?.catalogGeneration)
        assertEquals(listOf(1), newApi().savedScopedPage(filters)?.bundles?.map { it.bundleId })
        replies += sourcePage(listOf(row(1)), "b")
        assertEquals(1, api.getLatestBundleForSource(source, null, forceRefresh = true).getOrThrow()?.bundleId)
        assertEquals(listOf(1), newApi().savedBundles(filters)?.map { it.bundleId })
        assertEquals("b", newApi().savedScopedPage(filters)?.catalogGeneration)
        assertEquals(listOf(1), newApi().savedScopedPage(filters)?.bundles?.map { it.bundleId })
        replies += sourcePage(listOf(row(2)), "c")
        api.getBundles(filters = CatalogFilters(sourceUrl = source, release = "latest"),
            forceRefresh = true).getOrThrow()
        assertEquals(listOf(2), newApi().savedBundles(filters)?.map { it.bundleId })
        assertEquals("c", newApi().savedScopedPage(filters)?.catalogGeneration)
        assertEquals(listOf(2), newApi().savedScopedPage(filters)?.bundles?.map { it.bundleId })
        replies += page(listOf(row(1)), "d")
        api.getBundles(filters = CatalogFilters(), forceRefresh = true).getOrThrow()
        assertEquals(listOf(1), newApi().savedBundles(filters)?.map { it.bundleId })
        assertEquals("d", newApi().savedScopedPage(filters)?.catalogGeneration)
        Unit
    }

    @Test fun lenientAppsIndexElementIsNotCached() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[{"package_name":"com.x","bundles":[{"bundle_id":123,"unrestricted":true}]}]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(filters, 0, forceRefresh = true))
        assertEquals("g", clientApi.getAppsPage(filters, 0).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
        Unit
    }

    @Test fun appsIndexUsesExpectedGenerationAsCacheIdentity() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        val identities = mutableListOf<String>()
        val index = CatalogAppsIndex { _, variables, _, identity, _ ->
            identities += identity
            val cached = variables["generation"]?.jsonPrimitive?.contentOrNull ?: "g1"
            APIResponse.Success(buildJsonObject {
                put("catalog_generation", cached)
                put("historical_apps", JsonArray(emptyList()))
            })
        }
        assertEquals("g1", index.getAppsPage(filters, 0, false).getOrThrow().catalogGeneration)
        assertEquals(listOf(""), identities)
        identities.clear()
        assertEquals("g1", index.getAppsPage(filters, 10, false).getOrThrow().catalogGeneration)
        assertEquals(listOf("g1"), identities)
        Unit
    }

    @Test fun nullAppsGenerationIsRejectedAndNotCached() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        replies += Reply("""{"data":{"catalog_generation":null,"historical_apps":[]}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(filters, 0, forceRefresh = true))
        assertEquals("g", clientApi.getAppsPage(filters, 0).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
        Unit
    }

    @Test fun missingAppsIndexShapeIsNotCached() = runBlocking {
        val filters = CatalogFilters(release = "release", sourceUrl = source)
        replies += Reply("""{"data":{"catalog_generation":"g"}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_apps":[]}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getAppsPage(filters, 0, forceRefresh = true))
        assertEquals("g", clientApi.getAppsPage(filters, 0).getOrThrow().catalogGeneration)
        assertEquals(2, requests.size)
        Unit
    }

    @Test fun invalidDecodedHistoryDoesNotBlockCorrectedNotes() = runBlocking {
        replies += Reply("""{"data":{"catalog_generation":"g","historical_release":{"id":"doc","name":"Doc","metadata_document_url":"https://example.test/document.json"}}}""")
        fun document(text: String): Reply {
            val data = java.util.Base64.getEncoder().encodeToString(text.toByteArray())
            return Reply("""{"data":{"catalog_generation":"g","historical_release":{"document":{"encoding":"base64","data":"$data","total_bytes":${text.length}}}}}""")
        }
        replies += document("[]")
        replies += document("""{"body":"corrected"}""")
        assertIs<APIResponse.Failure<*>>(api.getHistoricalRelease("doc", "g"))
        assertEquals("corrected", api.getHistoricalRelease("doc", "g").getOrThrow().changelog)
        assertEquals("corrected", newApi().getHistoricalRelease("doc", "g").getOrThrow().changelog)
        assertEquals(3, requests.size)
    }

    @Test fun rejectedHistoricalDocumentIsNotCached() = runBlocking {
        val releaseBody = """{"data":{"catalog_generation":"g","historical_release":{"id":"doc-selected","name":"Doc","metadata_document_url":"https://example.test/document.json"}}}"""
        replies += Reply(releaseBody)
        replies += Reply("""{"data":{"catalog_generation":"g","historical_release":{"document":{"encoding":"utf8","data":"e30=","total_bytes":2}}}}""")
        replies += Reply("""{"data":{"catalog_generation":"g","historical_release":{"document":{"encoding":"base64","data":"e30=","total_bytes":2}}}}""")
        val clientApi = newApi()
        assertIs<APIResponse.Failure<*>>(clientApi.getHistoricalRelease("doc-selected", "g"))
        assertEquals("Doc", clientApi.getHistoricalRelease("doc-selected", "g").getOrThrow().name)
        assertEquals(3, requests.size)
    }

    @Test fun rejectedHistoricalBundleIdentityIsNotCached() = runBlocking {
        val correct = JsonObject(row(1) + mapOf("catalog_id" to JsonPrimitive("b1"),
            "bundle_type" to JsonPrimitive("json"), "patch_count" to JsonPrimitive(0)))
        val foreign = JsonObject(correct + ("version" to JsonPrimitive("v9")))
        fun reply(bundle: JsonObject) = Reply("""{"data":{"catalog_generation":"g","historical_bundles":[$bundle]}}""")
        replies += reply(foreign)
        replies += reply(foreign)
        replies += reply(correct)
        replies += Reply("""{"data":{"patch":[]}}""")
        val snapshot = ExternalBundleSnapshot(sourceUrl = source, bundleId = 1, bundleType = "json",
            version = "v1", downloadUrl = "$source/1.rvp", fileHash = "sha256:" + "bc".repeat(32),
            historicalGeneration = "g")
        val clientApi = newApi()
        val before = requests.size
        assertIs<APIResponse.Failure<*>>(clientApi.getBundlePatches(snapshot))
        assertIs<APIResponse.Failure<*>>(clientApi.getBundlePatches(snapshot))
        assertEquals(before + 2, requests.size)
        assertTrue(clientApi.getBundlePatches(snapshot).getOrThrow().isEmpty())
        assertEquals(before + 4, requests.size)
        assertTrue(queries.last().contains("HistoricalPatches"))
    }

    companion object { private val uid = AtomicInteger(80000) }
}
