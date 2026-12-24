package app.universal.patch.manager.domain.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppNameRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val pkg = "org.example.app"
    private val icon = "https://downloadr2.apkmirror.com/app.png"
    private val other = "https://f-droid.org/repo/other.png"
    private val requests = ConcurrentLinkedQueue<String>()
    private var now = System.currentTimeMillis()
    private var available = false
    private var storesAvailable = true
    private var registryAvailable = true
    private var atRequest: () -> Unit = {}
    private val client = HttpClient(OkHttp) {
        install(HttpTimeout)
        engine { addInterceptor { chain ->
            val request = chain.request()
            atRequest()
            requests.add(request.url.host)
            val body = when {
                !available -> null
                registryAvailable && request.url.encodedPath == "/apps/$pkg" ->
                    """{"package_name":"$pkg","app_name":"Detail","icon_url":"$icon"}"""
                storesAvailable && request.url.host == "f-droid.org" ->
                    """<meta property="og:title" content="Example | F-Droid - Free and Open Source Android App Repository"><img class="package-icon" src="/repo/other.png">"""
                else -> null
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (body == null) 404 else 200).message("fixture")
                .body(body.orEmpty().toResponseBody()).build()
        } }
    }
    private fun repo() = AppNameRepository(temp.root, client, Json { encodeDefaults = true }, { now }, { it })
    @After fun close() = client.close()

    @Test fun staleDiskIconIsVisibleBeforeNetworkReturns() = runBlocking {
        available = true
        assertEquals(icon, repo().resolveIconUrl(pkg))
        now += 86_401_000
        val next = repo()
        var displayed: String? = null
        atRequest = { displayed = next.icons.value[pkg] }
        assertEquals(icon, next.resolveIconUrl(pkg))
        assertEquals(2, requests.size)
        assertEquals(icon, displayed)
    }

    @Test fun missingIconRetiresSavedPreview() = runBlocking { retirePreview("New", null) }
    @Test fun missingLabelRetiresSavedPreview() = runBlocking { retirePreview(pkg, other) }
    @Test fun rejectedUrlRetiresSavedPreview() = runBlocking { retirePreview("New", "https://invalid.example/icon") }

    private suspend fun retirePreview(label: String?, url: String?) {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Saved", icon)
        assertEquals(icon, repo.icons.value[pkg])
        repo.rememberCatalogApp(pkg, label, url)
        assertNull(repo.icons.value[pkg])
        assertNull(repo.names.value[pkg])
        assertTrue(requests.isEmpty())
        assertNull(repo.resolveIconUrl(pkg))
        assertTrue(requests.isNotEmpty())
    }

    @Test fun refreshedPreviewReplacesSavedPreview() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Saved", icon)
        repo.rememberCatalogApp(pkg, "Fresh", other)
        assertEquals(other, repo.resolveIconUrl(pkg))
        assertEquals("Fresh", repo.resolve(pkg))
        assertTrue(requests.isEmpty())
    }

    @Test fun prefetchDoesNotPinDiscoveryNameInSelector() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Saved", icon)
        val retained = repo.prefetchLabel(pkg)
        assertEquals("Saved", repo.names.value[pkg])
        assertTrue(requests.isEmpty())
        now += 601_000
        available = true
        assertEquals("Detail", repo.resolve(pkg))
        assertEquals(pkg, retained)
        assertEquals("Detail", repo.prefetchLabel(pkg))
    }

    @Test fun failingPreviewIsRetiredBeforeFallbackRequests() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Saved", icon)
        val icons = repo.icons
        val names = repo.names
        var stale = false
        atRequest = {
            now += 601_000
            stale = stale || icons.value[pkg] != null || names.value[pkg] != null
        }
        assertNull(repo.recoverIcon(pkg, icon))
        assertTrue(requests.isNotEmpty())
        assertFalse(stale)
    }

    @Test fun expiredPreviewIsAbsentOnReentry() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Saved", icon)
        assertEquals(icon, repo.icons.value[pkg])
        now += 601_000
        assertNull(repo.icons.value[pkg])
        assertNull(repo.names.value[pkg])
        assertTrue(requests.isEmpty())
    }

    @Test fun expiredPreviewIsUnpublishedBeforeRefresh() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Saved", icon)
        val icons = repo.icons
        val names = repo.names
        now += 601_000
        var stale = false
        atRequest = { stale = stale || icons.value[pkg] != null || names.value[pkg] != null }
        assertNull(repo.resolveIconUrl(pkg))
        assertTrue(requests.isNotEmpty())
        assertFalse(stale)
    }

    @Test fun expiredPreviewCannotBecomeDurableFallback() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Saved", icon)
        now += 601_000
        assertNull(repo.resolveIconUrl(pkg))
        assertTrue(requests.isNotEmpty())
        assertFalse(temp.root.resolve("$pkg.json").readText().contains("Saved"))
        assertNull(repo().resolveIconUrl(pkg))
    }

    @Test fun unconfirmedAlternativeDoesNotReplaceOriginal() = runBlocking {
        available = true
        val repo = repo()
        assertEquals(icon, repo.resolveIconUrl(pkg))
        assertEquals(other, repo.recoverIcon(pkg, icon))
        assertEquals(icon, repo().resolveIconUrl(pkg))
        assertEquals(icon, repo.resolveIconUrl(pkg))
        assertEquals(icon, repo.icons.value[pkg])
        assertEquals(2, requests.size)
    }

    @Test fun loadedPreviewFillsNegativeCache() = runBlocking {
        val repo = repo()
        assertNull(repo.resolveIconUrl(pkg))
        val count = requests.size
        assertTrue(count > 0)
        repo.rememberCatalogApp(pkg, "Discovery", icon)
        assertEquals(icon, repo.resolveIconUrl(pkg))
        assertEquals("Discovery", repo.resolve(pkg))
        assertNull(repo().resolveIconUrl(pkg))
        assertEquals(count, requests.size)
    }

    @Test fun visibleLabelDoesNotRetainPreviewOverDetail() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Saved", icon)
        val retained = repo.resolveRetainedLabel(pkg, null)
        assertEquals("Saved", repo.names.value[pkg])
        assertEquals("Installed", repo.resolveRetainedLabel(pkg, "Installed"))
        assertTrue(requests.isEmpty())
        now += 601_000
        available = true
        assertEquals("Detail", repo.resolve(pkg))
        assertEquals(pkg, retained)
        assertEquals("Detail", repo.resolveRetainedLabel(pkg, null))
    }

    @Test fun prefetchRetainsDurableNameWhenPreviewExpires() = runBlocking {
        temp.root.resolve("$pkg.json").writeText(
            """{"name":"Detail","checkedAt":$now,"ttlMs":86400000,"metadataVersion":3}"""
        )
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Discovery", icon)
        val retained = repo.prefetchLabel(pkg)
        now += 601_000
        assertNull(repo.icons.value[pkg])
        assertEquals("Detail", retained)
        assertEquals("Detail", repo.names.value[pkg])
        assertTrue(requests.isEmpty())
    }

    @Test fun loadedPreviewFillsMissingDiskIconWithoutReplacingLabel() = runBlocking {
        temp.root.resolve("$pkg.json").writeText(
            """{"name":"Detail","checkedAt":$now,"ttlMs":86400000,"metadataVersion":3}"""
        )
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Discovery", icon)
        assertEquals(icon, repo.resolveIconUrl(pkg))
        assertEquals("Detail", repo.resolve(pkg))
        assertNull(repo().resolveIconUrl(pkg))
        assertTrue(requests.isEmpty())
    }

    @Test fun failedRecoveryKeepsIconForReentry() = runBlocking {
        available = true
        val repo = repo()
        assertEquals(icon, repo.resolveIconUrl(pkg))
        available = false
        assertNull(repo.recoverIcon(pkg, icon))
        assertTrue(requests.contains("f-droid.org"))
        val count = requests.size
        available = true
        assertEquals(icon, repo().resolveIconUrl(pkg))
        assertEquals(icon, repo.resolveIconUrl(pkg))
        assertEquals(count, requests.size)
    }

    @Test fun failedImageFallsBackOnceAndKeepsDetailLabel() = runBlocking {
        available = true
        val repo = repo()
        assertEquals(icon, repo.resolveIconUrl(pkg))
        assertEquals(1, requests.size)
        coroutineScope {
            List(4) { async { repo.recoverIcon(pkg, icon) } }.awaitAll().forEach { assertEquals(other, it) }
        }
        assertEquals(1, requests.count { it == "f-droid.org" })
        repo.confirmIcon(pkg, icon, other)
        assertEquals(other, repo.icons.value[pkg])
        assertEquals("Detail", repo.resolve(pkg))
        assertEquals(other, repo().resolveIconUrl(pkg))
    }

    @Test fun visibleIconDoesNotRetainWithdrawnPreview() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Saved", icon)
        val retained = repo.resolveRetainedIcon(pkg)
        assertEquals(icon, repo.icons.value[pkg])
        repo.rememberCatalogApp(pkg, null, null)
        assertNull(repo.icons.value[pkg] ?: retained)
        available = true
        assertEquals(icon, repo.resolveRetainedIcon(pkg))
        assertEquals(1, requests.size)
    }

    @Test fun failedStoreSearchIsSharedWithoutSuppressingImageRetry() = runBlocking {
        val repo = repo()
        available = true
        assertEquals(icon, repo.resolveIconUrl(pkg))
        available = false
        coroutineScope { List(4) { async { repo.recoverIcon(pkg, icon) } }.awaitAll().forEach { assertNull(it) } }
        assertEquals(icon, repo.resolveIconUrl(pkg))
        assertNull(repo.recoverIcon(pkg, icon))
        assertEquals(1, requests.count { it == "f-droid.org" })
        now += 601_000
        available = true
        assertEquals(other, repo.recoverIcon(pkg, icon))
    }

    @Test fun unconfirmedStoreImageCanBeFoundOnReentry() = runBlocking { reopen(false) }
    @Test fun unconfirmedStoreImageCanBeFoundAfterRestart() = runBlocking { reopen(true) }

    private suspend fun reopen(restart: Boolean) {
        val first = repo()
        first.rememberCatalogApp(pkg, "Preview", icon)
        available = true
        registryAvailable = false
        assertEquals(other, first.recoverIcon(pkg, icon))
        assertNull(first.icons.value[pkg])
        val next = if (restart) repo() else first
        assertEquals(other, next.resolveRetainedIcon(pkg))
        assertEquals(other, next.icons.value[pkg])
    }

    @Test fun offscreenLabelSurvivesWithdrawal() = runBlocking { offscreen(false) }
    @Test fun offscreenLabelSurvivesExpiry() = runBlocking { offscreen(true) }

    private suspend fun offscreen(expire: Boolean) = coroutineScope {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Preview", icon)
        val label = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { repo.selectorLabel(pkg) }
        assertTrue(requests.isEmpty())
        available = true
        if (expire) {
            now += 601_000
            repo.names.value
        } else {
            repo.rememberCatalogApp(pkg, null, null)
        }
        assertEquals("Detail", kotlinx.coroutines.withTimeout(5000) { label.await() })
        assertEquals(1, requests.size)
    }

    @Test fun pendingStoreImageIsSharedAfterRegistryMiss() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Preview", icon)
        available = true
        registryAvailable = false
        assertEquals(other, repo.recoverIcon(pkg, icon))
        assertNull(repo.icons.value[pkg])
        assertEquals(other, repo.recoverIcon(pkg, icon))
        assertEquals(2, requests.size)
        repo.confirmIcon(pkg, icon, other)
        assertEquals(other, repo().resolveIconUrl(pkg))
    }

    @Test fun failedPreviewRespectsFreshNegative() = runBlocking {
        val repo = repo()
        assertNull(repo.resolveIconUrl(pkg))
        val count = requests.size
        repo.rememberCatalogApp(pkg, "Preview", icon)
        assertNull(repo.recoverIcon(pkg, icon))
        assertNull(repo.icons.value[pkg])
        assertNull(repo.names.value[pkg])
        assertEquals(count, requests.size)
    }

    @Test fun failedPreviewKeepsRegistryLabelWithoutAlternative() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Preview", icon)
        available = true
        storesAvailable = false
        var nameAtStore: String? = null
        atRequest = { if (requests.size == 1) nameAtStore = repo.names.value[pkg] }
        assertNull(repo.recoverIcon(pkg, icon))
        assertEquals("Detail", repo.names.value[pkg])
        assertEquals("Detail", nameAtStore)
        val count = requests.size
        assertEquals("Detail", repo().resolve(pkg))
        assertEquals(count, requests.size)
    }

    @Test fun failedPreviewRefreshesExpiredDetail() = runBlocking { expiredRecovery(true) }
    @Test fun leavingDuringRecoveryDoesNotRenewExpiredIcon() = runBlocking { expiredRecovery(false) }

    private suspend fun expiredRecovery(confirm: Boolean) {
        temp.root.resolve("$pkg.json").writeText(
            """{"name":"Old","checkedAt":$now,"ttlMs":600000,"iconUrl":"$other","metadataVersion":3}"""
        )
        now += 600_000
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Preview", other)
        assertEquals(other, repo.icons.value[pkg])
        assertTrue(requests.isEmpty())
        available = true
        storesAvailable = false
        val result = repo.recoverIcon(pkg, other)
        if (confirm) {
            assertEquals(icon, result)
            assertEquals(1, requests.size)
            repo.confirmIcon(pkg, other, icon)
        }
        val next = repo()
        assertEquals(icon, next.resolveRetainedIcon(pkg))
        assertEquals("Detail", next.resolve(pkg))
        assertEquals(icon, repo.resolveRetainedIcon(pkg))
        if (confirm) assertEquals(1, requests.size)
    }

    @Test fun unconfirmedRecoveryKeepsDifferentDiskIcon() = runBlocking { offlineFallback(false) }
    @Test fun cancelledRecoveryKeepsDifferentDiskIcon() = runBlocking { offlineFallback(true) }

    private suspend fun offlineFallback(cancel: Boolean) = coroutineScope {
        val saved = "https://f-droid.org/repo/saved.png"
        temp.root.resolve("$pkg.json").writeText(
            """{"name":"Old","checkedAt":$now,"ttlMs":600000,"iconUrl":"$saved","metadataVersion":3}"""
        )
        now += 600_000
        val repo = repo()
        val preview = if (cancel) icon else other
        repo.rememberCatalogApp(pkg, "Preview", preview)
        assertEquals(preview, repo.icons.value[pkg])
        available = true
        if (cancel) {
            val job = async(start = kotlinx.coroutines.CoroutineStart.LAZY) { repo.recoverIcon(pkg, preview) }
            atRequest = { if (requests.size == 1) job.cancel() }
            job.join()
            assertTrue(job.isCancelled)
        } else {
            assertEquals(icon, repo.recoverIcon(pkg, preview))
        }
        assertEquals("Detail", repo.names.value[pkg])
        available = false
        val prior = requests.size
        var warm: String? = null
        atRequest = { if (requests.size == prior) warm = repo.icons.value[pkg] }
        assertEquals(saved, repo.resolveRetainedIcon(pkg))
        assertEquals(saved, warm)
        assertEquals(saved, repo().resolveRetainedIcon(pkg))
    }

    @Test fun selectorWakeupPreservesPendingIcon() = runBlocking {
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Preview", other)
        val label = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { repo.selectorLabel(pkg) }
        available = true
        assertEquals(icon, repo.recoverIcon(pkg, other))
        assertEquals("Detail", kotlinx.coroutines.withTimeout(5000) { label.await() })
        assertEquals("Detail", repo.resolveRetainedLabel(pkg, null))
        assertEquals("Detail", repo.resolve(pkg))
        assertEquals(1, requests.size)
        assertNull(repo.icons.value[pkg])
        repo.confirmIcon(pkg, other, icon)
        assertEquals(icon, repo.icons.value[pkg])
        assertEquals(icon, repo().resolveIconUrl(pkg))
        assertEquals(1, requests.size)
    }

    @Test fun repeatedFailedUrlKeepsPreviousImageUntilConfirmed() = runBlocking { repeatedUrl(true) }
    @Test fun repeatedFailedUrlKeepsPreviousImageWithoutCandidate() = runBlocking { repeatedUrl(false) }

    private suspend fun repeatedUrl(candidate: Boolean) {
        val saved = "https://f-droid.org/repo/saved.png"
        temp.root.resolve("$pkg.json").writeText(
            """{"name":"Old","checkedAt":$now,"ttlMs":600000,"iconUrl":"$saved","metadataVersion":3}"""
        )
        now += 600_000
        val repo = repo()
        repo.rememberCatalogApp(pkg, "Preview", icon)
        available = true
        storesAvailable = candidate
        assertEquals(if (candidate) other else null, repo.recoverIcon(pkg, icon))
        assertTrue(requests.contains("f-droid.org"))
        available = false
        assertEquals(saved, repo().resolveRetainedIcon(pkg))
        assertEquals(saved, repo.resolveRetainedIcon(pkg))
    }

    @Test fun freshDiskDetailBeatsPreview() = runBlocking {
        available = true
        assertEquals(icon, repo().resolveIconUrl(pkg))
        val next = repo()
        next.rememberCatalogApp(pkg, "Saved", other)
        assertEquals("Detail", next.resolve(pkg))
        assertEquals(icon, next.resolveIconUrl(pkg))
        assertEquals(1, requests.size)
    }
}
