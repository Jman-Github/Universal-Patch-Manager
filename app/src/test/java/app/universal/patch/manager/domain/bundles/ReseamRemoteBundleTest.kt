package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.data.room.bundles.Source
import app.universal.patch.manager.domain.manager.GitLabBundleToken
import app.universal.patch.manager.domain.manager.GitLabCredentialReadException
import app.universal.patch.manager.domain.repository.customGitRepositoryUrl
import app.universal.patch.manager.network.service.BundleHttp
import app.universal.patch.manager.network.service.GitLabBundleRedirects
import app.universal.patch.manager.network.service.HttpService
import app.universal.patch.manager.ui.viewmodel.EverythingExportFile
import app.universal.patch.manager.ui.viewmodel.PatchBundleExportFile
import app.universal.patch.manager.ui.viewmodel.PatchBundleSnapshot
import app.universal.patch.manager.ui.viewmodel.restoredReleaseSettings
import app.universal.patch.manager.ui.viewmodel.withPortableHistory
import app.universal.patch.manager.ui.viewmodel.withoutSignedGitLabLinks
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class ReseamRemoteBundleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val endpoint = "https://raw.githubusercontent.com/example/patches/main/patches.json"
    private val key = "ab".repeat(32)
    private val requests = ConcurrentLinkedQueue<String>()
    @Volatile private var token: GitLabBundleToken? = null
    private var readToken: () -> GitLabBundleToken? = { token }
    @Volatile private var beforeResponse: ((okhttp3.Request) -> Unit)? = null
    @Volatile private var afterBody: (() -> Unit)? = null
    private var manifest = ""
    private var download = byteArrayOf()
    private val responses = mutableMapOf<String, String>()
    private val deniedWithToken = mutableMapOf<String, Int>()
    private lateinit var client: HttpClient

    @Before fun setUp() {
        client = HttpClient(OkHttp) {
            followRedirects = false
            install(GitLabBundleRedirects)
            engine {
                config { followRedirects(false); followSslRedirects(false) }
                addInterceptor { chain ->
                    val request = chain.request()
                    requests += request.url.toString()
                    beforeResponse?.invoke(request)
                    val body = responses[request.url.toString()]?.toByteArray()
                        ?: if (request.url.toString().endsWith("patches.json")) manifest.toByteArray() else download
                    afterBody?.invoke()
                    val denied = deniedWithToken[request.url.toString()]?.takeIf { request.header("Authorization") != null }
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(denied ?: 200).message(if (denied == null) "OK" else "Denied")
                        .header("Content-Type", "application/json")
                        .body(body.toResponseBody(null)).build()
                }
            }
        }
        // Deliberately omit UpmAPI: a Reseam index must not use repository-release lookup.
        startKoin { modules(module {
            single { HttpService(Json { ignoreUnknownKeys = true }, client) }
            single { BundleHttp(get(), get()) { readToken() } }
        }) }
    }

    @After fun tearDown() {
        stopKoin()
        client.close()
    }

    @Test fun networkChangeAfterMetadataCannotStartRegularOrForcedDownload() = runBlocking {
        manifest = index()
        for (forced in listOf(false, true)) {
            requests.clear()
            val bundle = source(temporary.newFolder())
            val restricted = IllegalStateException("metered without consent")
            val beforeDownload: suspend () -> Unit = {
                assertEquals(listOf(endpoint), requests.toList())
                throw restricted
            }
            val stopped = failure {
                if (forced) bundle.downloadLatest(beforeDownload = beforeDownload)
                else bundle.update(beforeDownload = beforeDownload)
            }
            assertEquals(restricted.message, stopped.message)
            assertEquals(listOf(endpoint), requests.toList())
        }
    }

    @Test fun versionPinKeepsDownloadSelectionButDiscoversNewReleases() = runBlocking {
        manifest = index()
        val base = source(temporary.newFolder(), useLatest = true)
        val selected = base.fetchAvailableVersions().first { it.version == "1" }
        requests.clear()
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, selected))
            .copy(autoUpdate = true)

        assertFalse(pinned.updatesAutomatically)
        assertEquals(selected, pinned.fetchLatestReleaseInfo())
        assertTrue(requests.isEmpty())
        assertEquals("2-dev", pinned.fetchAvailableUpdateInfo().version)
        assertEquals(selected, pinned.fetchLatestReleaseInfo())
        assertEquals(selected, pinned.selectedVersion)
        assertTrue(pinned.useSpecificVersion)
        assertTrue(pinned.autoUpdate)
        assertEquals(listOf(endpoint), requests.toList())
        assertEquals(listOf("2-dev", "1"), pinned.fetchAvailableVersions().map { it.version })
        assertTrue(pinned.withRepositorySettings(pinned.repositorySettings.withVersionSelection(false))
            .updatesAutomatically)
    }

    @Test fun appUpdateNotesMatchTheAdvertisedChannelWithoutChangingTheInstallPin() = runBlocking {
        manifest = index()
        val base = source(temporary.newFolder(), sourceEndpoint = "https://example.com/patches.json", useLatest = true)
        val selected = base.fetchAvailableVersions().single { it.version == "1" }
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, selected))
        assertEquals("2-dev", pinned.fetchLatestChangelog(forAvailableUpdate = true).asset.version)
        assertEquals(selected, pinned.fetchLatestChangelog().asset)
        assertEquals(selected, pinned.fetchLatestReleaseInfo())

        val emptyPin = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true))
        assertEquals("2-dev", emptyPin.fetchLatestChangelog().asset.version)
        assertNull(emptyPin.selectedVersion)
        assertTrue(emptyPin.useSpecificVersion)
    }

    @Test fun pinnedNotificationsKeepThePreferredReleaseChannel() = runBlocking {
        manifest = index()
        val base = source(temporary.newFolder())
        val selected = base.fetchAvailableVersions().first { it.version == "2-dev" }
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, selected))
        assertEquals("1", pinned.fetchAvailableUpdateInfo().version)
        assertEquals(selected, pinned.fetchLatestReleaseInfo())
        assertFalse(pinned.usePrereleases)
        assertFalse(pinned.useLatest)
    }

    @Test fun pinnedNotificationsCompareTheInstalledTagAndRejectOlderReleases() = runBlocking {
        manifest = index()
        val directory = temporary.newFolder()
        val base = source(directory, installedVersionSignature = "v4.4.0-dev.2")
        val selected = base.fetchAvailableVersions().first().copy(version = "v4.4.0-dev.2")
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, selected))
        // A persisted release tag is authoritative even if the archive cannot be read.
        directory.resolve("patches.jar").writeText("unreadable archive")
        assertTrue(pinned.isUpdateAvailable(selected.copy(version = "v4.4.0"), forNotification = true))
        assertFalse(pinned.isUpdateAvailable(selected.copy(version = "v4.3.0"), forNotification = true))
        assertFalse(pinned.isUpdateAvailable(selected, forNotification = true))
        assertFalse(pinned.isUpdateAvailable(selected))
    }

    @Test fun githubIndexOwnsReleaseSelectionAndPinsPublisher() = runBlocking {
        manifest = index()
        val directory = temporary.newFolder()
        val source = source(directory, usePrereleases = true)
        val release = source.fetchLatestReleaseInfo()
        assertEquals("2-dev", release.version)
        assertEquals("https://raw.githubusercontent.com/example/patches/main/dev.reseam", release.downloadUrl)
        assertEquals(key, directory.resolve("reseam-signer").readText())
        assertEquals(listOf(endpoint), requests.toList())
    }

    @Test fun githubIndexKeyChangeCannotFallBackToRepositoryReleases() = runBlocking {
        manifest = index()
        val directory = temporary.newFolder()
        val previousKey = "cd".repeat(32)
        directory.resolve("reseam-signer").writeText(previousKey)
        val error = failure { source(directory).fetchLatestReleaseInfo() }
        assertTrue(error is IllegalArgumentException)
        assertTrue(error.message.orEmpty().contains("publisher key changed"))
        assertEquals(previousKey, directory.resolve("reseam-signer").readText())
        assertEquals(listOf(endpoint), requests.toList())
    }

    @Test fun malformedGithubIndexCannotFallBackToRepositoryReleases() = runBlocking {
        manifest = index().replace(key, "bad")
        val error = failure { source(temporary.newFolder()).fetchLatestReleaseInfo() }
        assertTrue(error is IllegalArgumentException)
        assertTrue(error.message.orEmpty().contains("Invalid Reseam publisher key"))
        assertEquals(listOf(endpoint), requests.toList())
    }

    @Test fun pinnedSourceRejectsJarWithoutReplacingInstalledBundle() = runBlocking {
        manifest = index()
        download = patchJar()
        val directory = temporary.newFolder()
        directory.resolve("reseam-signer").writeText(key)
        val original = "installed bundle".toByteArray()
        directory.resolve("patches.jar").writeBytes(original)
        val error = failure { source(directory).downloadLatest() }
        assertTrue(error is IllegalArgumentException)
        assertTrue(error.message.orEmpty().contains("signed Reseam bundle"))
        assertArrayEquals(original, directory.resolve("patches.jar").readBytes())
        assertFalse(directory.resolve("patches.jar.download").exists())
    }

    @Test fun legacyJsonManifestStillLoads() = runBlocking {
        manifest = """{"download_url":"https://example.com/patches.rvp",
            "created_at":"2026-10-04T00:00:00","description":"Legacy","version":"3"}"""
        val release = source(temporary.newFolder(), sourceEndpoint = "https://example.com/patches.json")
            .fetchLatestReleaseInfo()
        assertEquals("3", release.version)
        assertEquals("Legacy", release.description)
    }

    private val genericIndex = "https://git.example.org/api/v4/projects/123/packages/generic/patches/v1/patches.json"

    @Test fun genericPackageIndexDiscardsCachedReleasesOnCredentialChanges() = runBlocking {
        val source = source(temporary.newFolder(), sourceEndpoint = genericIndex)
        assertFalse(source.supportsPrereleases)
        val origin = "https://git.example.org"
        val authenticated = mutableListOf<Boolean>()
        beforeResponse = { authenticated += it.header("Authorization") != null }
        for (version in listOf("first", "second", "public")) {
            token = if (version == "public") null else GitLabBundleToken(origin, version)
            responses[genericIndex] = index().replace("\"1\"", "\"$version\"")
            assertEquals(version, source.fetchLatestReleaseInfo().version)
            assertEquals(version, source.fetchLatestChangelog().asset.version)
        }
        assertEquals(listOf(true, true, false), authenticated)
        assertEquals(List(3) { genericIndex }, requests.toList())
        val dir = temporary.newFolder()
        token = GitLabBundleToken(origin, "old")
        beforeResponse = { token = null }
        assertTrue(failure { source(dir, sourceEndpoint = genericIndex).fetchLatestReleaseInfo() } is java.io.IOException)
        assertFalse(dir.resolve("reseam-signer").exists())
    }

    @Test fun genericPackageIndexProtectsStoredPinsAndRefreshesRedactedBackups() = runBlocking {
        val storage = "https://storage.example/file.reseam?signature=generic-fixture"
        token = GitLabBundleToken("https://git.example.org", "fixture")
        responses[genericIndex] = index().replace("stable.reseam", storage)
        val base = source(temporary.newFolder(), sourceEndpoint = genericIndex)
        val asset = base.fetchLatestReleaseInfo()
        val snapshot = PatchBundleSnapshot(genericIndex, "Saved", useSpecificVersion = true, selectedVersion = asset)
        val encoded = Json.encodeToString(snapshot.withoutSignedGitLabLinks())
        assertFalse(encoded.contains("generic-fixture"))
        val restored = Json.decodeFromString<PatchBundleSnapshot>(encoded)
        assertEquals(key, restored.selectedVersion?.reseamPublicKey)
        responses[genericIndex] = index().replace("stable.reseam", storage.replace("generic-fixture", "fresh"))
        requests.clear()
        val fresh = source(temporary.newFolder(), sourceEndpoint = genericIndex)
        val restoredPin = fresh.withRepositorySettings(restored.restoredReleaseSettings(fresh.repositorySettings))
        assertTrue(restoredPin.fetchLatestReleaseInfo().downloadUrl.endsWith("=fresh"))
        assertEquals(listOf(genericIndex), requests.toList())
        token = null
        requests.clear()
        beforeResponse = {
            assertNull(it.header("Authorization"))
            throw java.io.IOException("Failed to read $storage")
        }
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, asset))
        val error = failure { pinned.downloadLatest() }
        assertTrue(storage in requests && requests.all { it == storage })
        assertTrue(error is java.io.IOException)
        assertFalse(error.stackTraceToString().contains("generic-fixture"))
    }

    @Test fun gitLabReleaseCacheDoesNotCrossCredentialChangesOrUseLateResponses() = runBlocking {
        val origin = "https://git.example.org"
        val url = "$origin/api/v4/projects/123/repository/files/patches.json/raw?ref=main"
        val bundle = source(temporary.newFolder(), sourceEndpoint = url)
        fun respond(version: String) {
            responses[url] = index().replace("\"1\"", "\"$version\"")
        }
        token = GitLabBundleToken(origin, "first")
        respond("first")
        val firstIdentity = bundle.changelogHistoryIdentity()
        assertEquals("first", bundle.fetchLatestReleaseInfo().version)
        assertEquals("first", bundle.fetchLatestChangelog().asset.version)
        assertEquals(1, requests.size)
        token = GitLabBundleToken(origin, "replacement")
        respond("second")
        assertNotEquals(firstIdentity, bundle.changelogHistoryIdentity())
        assertEquals("second", bundle.fetchLatestReleaseInfo().version)
        token = null
        respond("public")
        assertEquals("public", bundle.fetchLatestReleaseInfo().version)
        assertEquals(3, requests.size)

        token = GitLabBundleToken(origin, "late")
        respond("late")
        beforeResponse = { token = GitLabBundleToken(origin, "new") }
        assertTrue(failure { bundle.fetchLatestReleaseInfo() } is java.io.IOException)
        beforeResponse = null
        respond("current")
        assertEquals("current", bundle.fetchLatestReleaseInfo().version)
        assertEquals(5, requests.size)
    }

    @Test fun standaloneBackupExportsOnlyAnonymousGitLabHistory() = checkHistoryBackup(false)

    @Test fun everythingBackupExportsOnlyAnonymousGitLabHistory() = checkHistoryBackup(true)

    private fun checkHistoryBackup(everything: Boolean) = runBlocking {
        val directory = temporary.newFolder()
        val base = source(directory, sourceEndpoint = genericIndex)
        val account = GitLabBundleToken("https://git.example.org", "fixture")
        token = account
        responses[genericIndex] = index().replace("Test", "private-history")
        val privateAsset = base.fetchLatestReleaseInfo(refresh = true)
        assertEquals("private-history", privateAsset.description)
        val privateEntry = PatchBundleChangelogEntry.fromAsset(privateAsset, hasReleaseBody = true)
        token = null
        responses[genericIndex] = index().replace("Test", "public-history")
        val publicEntry = PatchBundleChangelogEntry.fromAsset(base.fetchLatestReleaseInfo(refresh = true))
        val merged = mergePatchBundleChangelogs(listOf(privateEntry), listOf(publicEntry), 20).single()
        assertEquals(privateEntry.description, merged.description)
        val public = publicEntry.copy(version = "public")
        val historical = listOf(merged, public, PatchBundleChangelogEntry("legacy", "unknown-history"))
        val stored = Json.decodeFromString<List<PatchBundleChangelogEntry>>(Json.encodeToString(historical))
        val snapshot = PatchBundleSnapshot(genericIndex, "Test", changelogHistory = stored)
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val encoded = encodeHistoryBackup(json, snapshot, everything)
        assertFalse(encoded.contains("private-history"))
        assertFalse(encoded.contains("unknown-history"))
        assertFalse(encoded.contains(account.generation))
        val restored = if (everything) json.decodeFromString<EverythingExportFile>(encoded).patchBundles
            else json.decodeFromString<PatchBundleExportFile>(encoded)
        assertEquals(listOf(public), restored.bundles.single().withPortableHistory().changelogHistory)
        for (credential in listOf(account, GitLabBundleToken(account.origin, "replacement"), null)) {
            token = credential
            // Older backups reached the importer without going through the new exporter.
            assertEquals(listOf(public), snapshot.withPortableHistory().changelogHistory)
        }
        val unrelated = snapshot.copy(endpoint = endpoint)
        assertEquals(listOf(public, historical.last()), unrelated.withPortableHistory().changelogHistory)
    }

    private fun encodeHistoryBackup(json: Json, snapshot: PatchBundleSnapshot, everything: Boolean): String {
        val bundles = PatchBundleExportFile(listOf(snapshot.withoutSignedGitLabLinks()))
        if (!everything) return json.encodeToString(bundles)
        val fixtures = File(System.getProperty("upm.legacyImportFixtures") ?: "src/test/fixtures/urv-import")
        val backup = json.decodeFromString<EverythingExportFile>(fixtures.resolve("urv_everything.json").readText())
        return json.encodeToString(backup.copy(patchBundles = bundles))
    }

    @Test fun identicalAccountRefreshKeepsPublicStandaloneHistory() = checkIdenticalRefresh(false)

    @Test fun identicalAccountRefreshKeepsPublicEverythingHistory() = checkIdenticalRefresh(true)

    private fun checkIdenticalRefresh(everything: Boolean) = runBlocking {
        val directory = temporary.newFolder()
        val base = source(directory, sourceEndpoint = genericIndex)
        val store = app.universal.patch.manager.domain.repository.BundleChangelogStore(directory)
        val authenticated = mutableListOf<Boolean>()
        beforeResponse = { authenticated += it.header("Authorization") != null }
        responses[genericIndex] = index()
        suspend fun latest() = base.fetchLatestChangelog().let {
            PatchBundleChangelogEntry.fromAsset(it.asset, it.hasReleaseBody)
        }
        val public = latest()
        assertEquals(true, public.gitLabNotesPublic)
        assertEquals("Test", public.description)
        store.write(base.changelogHistoryIdentity(), listOf(public))
        val account = GitLabBundleToken("https://git.example.org", "fixture")
        token = account
        val identity = base.changelogHistoryIdentity()
        val refreshed = latest()
        assertEquals(listOf(false, true), authenticated)
        assertEquals(public.copy(gitLabNotesPublic = false), refreshed)
        val current = store.read(identity)
        assertEquals(listOf(public), current)
        store.write(identity, mergePatchBundleChangelogs(current, listOf(refreshed), 20))

        val snapshot = PatchBundleSnapshot(genericIndex, "Test", changelogHistory = store.read(identity))
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val encoded = encodeHistoryBackup(json, snapshot, everything)
        assertFalse(encoded.contains(account.generation))
        val restored = if (everything) json.decodeFromString<EverythingExportFile>(encoded).patchBundles
            else json.decodeFromString<PatchBundleExportFile>(encoded)
        assertEquals(listOf(public), restored.bundles.single().withPortableHistory().changelogHistory)
        for (credential in listOf(GitLabBundleToken(account.origin, "replacement"), null)) {
            token = credential
            assertEquals(listOf(public), store.read(base.changelogHistoryIdentity()))
        }
        assertEquals(listOf(genericIndex, genericIndex), requests.toList())
    }

    @Test fun standaloneRestoreKeepsPublicHistoryAfterAuthenticatedDownload() = checkHistoryRestore(false)

    @Test fun everythingRestoreKeepsPublicHistoryAfterAuthenticatedDownload() = checkHistoryRestore(true)

    private fun checkHistoryRestore(everything: Boolean) = runBlocking {
        responses[numericIndex] = releaseManifest("https://git.example.org/team/repo/-/releases/v3")
        val authenticated = ConcurrentLinkedQueue<Boolean>()
        beforeResponse = { request ->
            if (request.url.toString() == numericIndex) authenticated += request.header("Authorization") != null
        }
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun roundTrip(rows: List<PatchBundleChangelogEntry>): List<PatchBundleChangelogEntry> {
            val snapshot = PatchBundleSnapshot(numericIndex, "Test", changelogHistory = rows)
            val encoded = encodeHistoryBackup(json, snapshot, everything)
            val restored = if (everything) json.decodeFromString<EverythingExportFile>(encoded).patchBundles
                else json.decodeFromString<PatchBundleExportFile>(encoded)
            return restored.bundles.single().withPortableHistory().changelogHistory
        }
        val original = source(temporary.newFolder(), sourceEndpoint = numericIndex)
        val public = PatchBundleChangelogEntry.fromAsset(original.fetchLatestReleaseInfo())
        assertEquals(true, public.gitLabNotesPublic)
        val backup = roundTrip(listOf(public))
        assertEquals(listOf(public), backup)

        // Creating a remote source downloads and records the release before importing history.
        val account = GitLabBundleToken("https://git.example.org", "fixture")
        token = account
        val directory = temporary.newFolder()
        val created = source(directory, sourceEndpoint = numericIndex)
        val identity = created.changelogHistoryIdentity()
        download = patchJar()
        val asset = try {
            requireNotNull(created.downloadLatest().changelogAsset)
        } finally { created.patchesJarFile.setWritable(true) }
        val local = PatchBundleChangelogEntry.fromAsset(asset)
        assertEquals(listOf(false, true), authenticated.toList())
        assertEquals(public.copy(gitLabNotesPublic = false), local)
        val store = app.universal.patch.manager.domain.repository.BundleChangelogStore(directory)
        store.write(identity, listOf(local))
        assertTrue(roundTrip(store.read(identity)).isEmpty())
        store.restore(identity, backup, 20)
        assertEquals(backup, roundTrip(store.read(identity)))
        for (credential in listOf(GitLabBundleToken(account.origin, "replacement"), null)) {
            token = credential
            assertEquals(backup, store.read(created.changelogHistoryIdentity()))
        }
    }

    @Test fun pinnedGitLabReleaseNotesStayWithTheOriginalAccount() = checkPinnedNotes(false)

    @Test fun pinnedGitLabIndexNotesStayWithTheOriginalAccount() = checkPinnedNotes(true)

    private fun checkPinnedNotes(fromIndex: Boolean) = runBlocking {
        val origin = "https://git.example.org"
        val project = "$origin/api/v4/projects/123"
        val url = if (fromIndex) genericIndex else "$project/repository/files/patches.json/raw?ref=main"
        val release = "$project/releases?per_page=100&page="
        responses[url] = if (fromIndex) index().replace("Test", "account-notes") else "{}"
        responses[release + 1] = """[{"tag_name":"1","released_at":"2026-10-05T00:00:00Z",
            "description":"account-notes","assets":{"links":[{"name":"bundle.rvp","url":"/files/bundle.rvp"}]}}]"""
        responses[release + 2] = "[]"
        val directory = temporary.newFolder()
        val base = source(directory, sourceEndpoint = url)
        val original = GitLabBundleToken(origin, "fixture")
        token = original
        val asset = base.fetchAvailableVersions().single { it.version == "1" }
        val settings = base.repositorySettings.withVersionSelection(true, asset)
        RepositoryBundleSettingsStore.write(directory, settings)
        val pinned = base.withRepositorySettings(RepositoryBundleSettingsStore.read(directory))
        requests.clear()
        assertEquals("account-notes", pinned.fetchLatestChangelog().asset.description)
        for (replacement in listOf(GitLabBundleToken(origin, "fixture"), null)) {
            token = replacement
            val notes = pinned.fetchLatestChangelog().asset
            assertTrue(notes.description.isBlank())
            assertTrue(PatchBundleChangelogEntry.fromAsset(notes, false).description.isBlank())
            assertEquals(asset.downloadUrl, notes.downloadUrl)
            assertEquals(asset.version, notes.version)
            assertEquals(asset.reseamPublicKey, notes.reseamPublicKey)
            assertEquals(asset.gitLabAssetKey, notes.gitLabAssetKey)
            assertTrue(pinned.fetchLatestReleaseInfo(refresh = true).description.isBlank())
        }
        val backup = PatchBundleSnapshot(url, "Test", useSpecificVersion = true, selectedVersion = asset)
            .withoutSignedGitLabLinks()
        val encoded = Json.encodeToString(backup)
        assertFalse(encoded.contains("account-notes"))
        assertFalse(encoded.contains(original.generation))
        assertSame(settings, Json.decodeFromString<PatchBundleSnapshot>(encoded).restoredReleaseSettings(settings))
        assertTrue(requests.isEmpty())
    }

    private fun gitLabPage(version: String, notes: String, query: String = "") =
        """[{"tag_name":"$version","released_at":"2026-10-05T00:00:00Z","description":"$notes",
            "assets":{"links":[{"name":"bundle.rvp","url":"/files/bundle.rvp$query"}]}}]"""

    @Test fun legacySignedReleaseRecognizesThePickerAsset() = runBlocking {
        val project = "https://git.example.org/api/v4/projects/123"
        val url = "$project/repository/files/patches.json/raw?ref=main"
        val api = "$project/releases?per_page=100&page="
        responses[url] = "{}"
        responses[api + 1] = gitLabPage("v1", "Public", "?asset=one&signature=new")
        responses[api + 2] = "[]"
        val base = source(temporary.newFolder(), sourceEndpoint = url)
        val asset = base.fetchAvailableVersions().single()
        assertTrue(asset.gitLabAssetKey?.startsWith("name:") == true)
        val installed = base.repositorySettings.withVersionSelection(true, asset)
        requests.clear()
        val legacy = asset.copy(downloadUrl = asset.downloadUrl.replace("=new", "=old"),
            gitLabAssetKey = null, gitLabNotesGeneration = null)
        val snapshot = PatchBundleSnapshot(url, "Test", useSpecificVersion = true, selectedVersion = legacy)
        val wire = Json.encodeToString(snapshot.withoutSignedGitLabLinks())
        assertFalse(wire.contains("signature="))
        val restored = Json.decodeFromString<PatchBundleSnapshot>(wire)
        val pin = requireNotNull(restored.selectedVersion)
        assertTrue(pin.downloadUrl.isEmpty() && pin.gitLabAssetKey?.startsWith("url:") == true)
        for (changed in listOf(restored.copy(usePrereleases = true), restored.copy(useSpecificVersion = false),
            restored.copy(selectedVersion = pin.copy(version = "v2")),
            restored.copy(selectedVersion = pin.copy(fileHash = "other")),
            restored.copy(selectedVersion = pin.copy(reseamPublicKey = key)),
            restored.copy(selectedVersion = pin.copy(pageUrl = url)),
            restored.copy(selectedVersion = pin.copy(gitLabAssetKey = "name:other")),
            restored.copy(selectedVersion = pin.copy(gitLabAssetKey = null)),
            restored.copy(selectedVersion = pin.copy(gitLabAssetKey = gitLabUrlKey(asset.downloadUrl.replace("=one", "=two")))))) {
            assertTrue(changed.restoredReleaseSettings(installed) != installed)
        }
        assertSame(installed, restored.restoredReleaseSettings(installed))
        assertTrue(requests.isEmpty())
    }

    @Test fun publicRedactedPinShowsNotesWithoutRenewingAnUnavailableDownload() = runBlocking {
        val base = source(installedReseamDirectory(), sourceEndpoint = genericIndex, installedVersionSignature = "1")
        responses[genericIndex] = index().replace("Test", "Saved notes").replace("stable.reseam", "stable.reseam?signature=old")
        val original = base.fetchAvailableVersions().single { it.version == "1" }
        val snapshot = PatchBundleSnapshot(genericIndex, "Test", useSpecificVersion = true, selectedVersion = original)
        val decoded = Json.decodeFromString<PatchBundleSnapshot>(Json.encodeToString(snapshot.withoutSignedGitLabLinks()))
        val pin = requireNotNull(decoded.selectedVersion)
        assertTrue(pin.downloadUrl.isBlank() && pin.gitLabNotesGeneration == "")
        val pinned = base.withRepositorySettings(decoded.restoredReleaseSettings(RepositoryBundleSettings()))
        assertEquals("1", pinned.fetchLatestReleaseInfo(refresh = true).version)
        responses[genericIndex] = index().replace("\"1\"", "\"3\"").replace("Test", "Update notes")
        for (account in listOf("first", "replacement")) {
            token = GitLabBundleToken("https://git.example.org", account)
            requests.clear()
            assertEquals("Saved notes", pinned.fetchLatestChangelog().asset.description)
            assertTrue(requests.isEmpty())
            assertEquals("Update notes", pinned.fetchLatestChangelog(forAvailableUpdate = true).asset.description)
            assertTrue(failure { pinned.downloadLatest() } is IllegalStateException)
            assertEquals(listOf(genericIndex, genericIndex), requests.toList())
        }
    }

    @Test fun updateLookupMarksOnlyTheSuccessfulAnonymousRetryPublic() = runBlocking {
        val base = source(temporary.newFolder(), sourceEndpoint = genericIndex)
        val account = GitLabBundleToken("https://git.example.org", "fixture")
        token = account
        responses[genericIndex] = index()
        val sent = mutableListOf<Boolean>()
        beforeResponse = { sent += it.header("Authorization") != null }
        assertEquals(account.generation, base.fetchAvailableUpdateInfo(refresh = true).gitLabNotesGeneration)
        for (status in listOf(401, 403)) {
            deniedWithToken[genericIndex] = status
            val update = base.fetchAvailableUpdateInfo(refresh = true)
            assertEquals("", update.gitLabNotesGeneration)
            assertEquals(account.generation, base.releaseCredentialGeneration())
        }
        assertEquals(listOf(true, true, false, true, false), sent)
    }

    @Test fun anonymousRetryKeepsIndexNotesPortable() = runBlocking {
        val base = source(temporary.newFolder(), sourceEndpoint = genericIndex)
        token = GitLabBundleToken("https://git.example.org", "fixture")
        val sent = mutableListOf<Boolean>()
        beforeResponse = { sent += it.header("Authorization") != null }
        deniedWithToken[genericIndex] = 403
        responses[genericIndex] = index().replace("Test", "Public notes")
        val selected = base.fetchAvailableVersions().single { it.version == "1" }
        val latest = base.fetchLatestReleaseInfo(refresh = true)
        assertEquals(listOf(true, false, true, false), sent)
        for (asset in listOf(selected, latest)) {
            assertEquals("", asset.gitLabNotesGeneration)
            assertEquals(true, PatchBundleChangelogEntry.fromAsset(asset).gitLabNotesPublic)
        }
        val backup = PatchBundleSnapshot(genericIndex, "Test", useSpecificVersion = true, selectedVersion = selected)
            .withoutSignedGitLabLinks()
        assertEquals("Public notes", backup.selectedVersion?.description)
        token = null
        requests.clear()
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, selected))
        assertEquals("Public notes", pinned.fetchLatestChangelog().asset.description)
        assertTrue(requests.isEmpty())
    }

    @Test fun anonymousRetryKeepsOnlyThePublicReleasePagePortable() = runBlocking {
        val origin = "https://git.example.org"
        val url = "$origin/api/v4/projects/123/repository/files/patches.json/raw?ref=main"
        val api = "$origin/api/v4/projects/123/releases?per_page=100&page="
        val account = GitLabBundleToken(origin, "fixture")
        token = account
        responses[url] = "{}"
        deniedWithToken[api + 1] = 401
        responses[api + 1] = gitLabPage("v1", "Public notes")
        responses[api + 2] = gitLabPage("v2", "Private notes")
        responses[api + 3] = "[]"
        val base = source(temporary.newFolder(), sourceEndpoint = url)
        val releases = base.fetchAvailableVersions().associateBy { it.version }
        assertEquals(listOf(url, api + 1, api + 1, api + 2, api + 3), requests.toList())
        assertTrue(releases.getValue("v2").gitLabNotesGeneration == account.generation)
        assertEquals("", releases.getValue("v1").gitLabNotesGeneration)
        token = GitLabBundleToken(origin, "replacement")
        requests.clear()
        for ((tag, asset) in releases) {
            val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, asset))
            val expected = if (tag == "v1") "Public notes" else ""
            assertEquals(expected, pinned.fetchLatestChangelog().asset.description)
            val snapshot = PatchBundleSnapshot(url, "Test", useSpecificVersion = true, selectedVersion = asset)
            assertEquals(expected, snapshot.withoutSignedGitLabLinks().selectedVersion?.description)
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun anonymousRetryMarksLatestAndRenewedReleaseNotesPublic() = runBlocking {
        val origin = "https://git.example.org"
        token = GitLabBundleToken(origin, "fixture")
        val api = "$origin/api/v4/projects/team%2Fpatches/releases?per_page=50"
        val url = "$origin/team/patches"
        responses[api] = gitLabPage("v1", "Public notes", "?signature=old")
        deniedWithToken[api] = 403
        val base = source(temporary.newFolder(), sourceEndpoint = url)
        val latest = base.fetchLatestReleaseInfo(refresh = true)
        assertEquals(listOf(api, api), requests.toList())
        assertEquals("", latest.gitLabNotesGeneration)
        val snapshot = PatchBundleSnapshot(url, "Test", useSpecificVersion = true, selectedVersion = latest)
        val pinned = base.withRepositorySettings(snapshot.withoutSignedGitLabLinks().restoredReleaseSettings(RepositoryBundleSettings()))
        responses[api] = gitLabPage("v1", "Renewed notes", "?signature=new")
        val renewed = pinned.fetchLatestReleaseInfo(refresh = true)
        assertEquals("Renewed notes", renewed.description)
        assertEquals("", renewed.gitLabNotesGeneration)
        assertTrue(renewed.downloadUrl.endsWith("=new"))
    }

    @Test fun authenticatedManifestCannotDeclareItsNotesPublic() = runBlocking {
        val account = GitLabBundleToken("https://git.example.org", "fixture")
        token = account
        responses[genericIndex] = """{"download_url":"https://git.example.org/files/test.rvp",
            "created_at":"2026-10-04T00:00:00","description":"Private","version":"3","gitlab_notes_generation":""}"""
        val base = source(temporary.newFolder(), sourceEndpoint = genericIndex)
        val release = base.fetchLatestReleaseInfo(refresh = true)
        assertTrue(release.gitLabNotesGeneration == account.generation)
        deniedWithToken[genericIndex] = 401
        responses[genericIndex] = responses.getValue(genericIndex).replace("Private", "Public").replace("generation\":\"\"", "generation\":\"forged\"")
        assertEquals("", base.fetchLatestReleaseInfo(refresh = true).gitLabNotesGeneration)
    }

    @Test fun publicHistoryFromTheRepositorySurvivesTokenChanges() = runBlocking {
        val directory = temporary.newFolder()
        val base = source(directory, sourceEndpoint = genericIndex)
        val store = app.universal.patch.manager.domain.repository.BundleChangelogStore(directory)
        responses[genericIndex] = index().replace("Test", "Public")
        val entry = PatchBundleChangelogEntry.fromAsset(base.fetchLatestReleaseInfo())
        store.write(base.changelogHistoryIdentity(), listOf(entry))
        val account = GitLabBundleToken("https://git.example.org", "fixture")
        token = account
        val current = base.changelogHistoryIdentity()
        val public = store.read(current)
        assertEquals(listOf(entry), public)
        responses[genericIndex] = index().replace("Test", "Private").replace("\"1\"", "\"3\"")
        val private = PatchBundleChangelogEntry.fromAsset(base.fetchLatestReleaseInfo())
        store.write(current, mergePatchBundleChangelogs(public, listOf(private), 20))
        token = GitLabBundleToken(account.origin, "replacement")
        val saved = store.read(base.changelogHistoryIdentity())
        assertEquals(listOf(entry), saved)
        assertEquals(saved, PatchBundleSnapshot(genericIndex, "Test", changelogHistory = saved).withoutSignedGitLabLinks().changelogHistory)
        assertTrue(store.read(base.withReleaseChannel(RepositoryBundleReleaseChannel.LATEST).changelogHistoryIdentity()).isEmpty())
    }

    @Test fun publicGitLabReleaseNotesSurviveConfiguringAndReplacingCredentials() = checkPublicPin(false)

    @Test fun publicGitLabIndexNotesSurviveConfiguringAndReplacingCredentials() = checkPublicPin(true)

    private fun checkPublicPin(fromIndex: Boolean) = runBlocking {
        val origin = "https://git.example.org"
        val project = "$origin/api/v4/projects/123"
        val url = if (fromIndex) genericIndex else "$project/repository/files/patches.json/raw?ref=main"
        val api = "$project/releases?per_page=100&page="
        responses[url] = if (fromIndex) index().replace("Test", "Public notes") else "{}"
        responses[api + 1] = """[{"tag_name":"1","released_at":"2026-10-05T00:00:00Z",
            "description":"Public notes","assets":{"links":[{"name":"bundle.rvp","url":"/files/bundle.rvp"}]}}]"""
        responses[api + 2] = "[]"
        val directory = temporary.newFolder()
        val base = source(directory, sourceEndpoint = url)
        val asset = base.fetchAvailableVersions().single { it.version == "1" }
        assertEquals("", asset.gitLabNotesGeneration)
        assertEquals("Public notes", asset.description)
        assertTrue(asset.downloadUrl.isNotBlank())
        RepositoryBundleSettingsStore.write(directory, base.repositorySettings.withVersionSelection(true, asset))
        val stored = base.withRepositorySettings(RepositoryBundleSettingsStore.read(directory))
        val backup = PatchBundleSnapshot(url, "Test", useSpecificVersion = true, selectedVersion = stored.selectedVersion)
            .withoutSignedGitLabLinks()
        val decoded = Json.decodeFromString<PatchBundleSnapshot>(Json.encodeToString(backup))
        val imported = source(temporary.newFolder(), sourceEndpoint = url)
            .withRepositorySettings(decoded.restoredReleaseSettings(RepositoryBundleSettings()))
        requests.clear()
        for (account in listOf(null, GitLabBundleToken(origin, "first"), GitLabBundleToken(origin, "second"), null)) {
            token = account
            for (bundle in listOf(stored, imported)) {
                val current = bundle.fetchLatestChangelog().asset
                assertEquals("Public notes", current.description)
                assertEquals(true, PatchBundleChangelogEntry.fromAsset(current).gitLabNotesPublic)
                assertTrue(asset == bundle.fetchLatestReleaseInfo(refresh = true))
                assertTrue(requests.isEmpty())
            }
        }
    }

    @Test fun unscopedLegacyGitLabNotesAreNotAnonymousButPublicSelectionsRemainReadable() = runBlocking {
        val url = "https://git.example.org/api/v4/projects/123/repository/files/patches.json/raw?ref=main"
        responses[url] = index()
        val base = source(temporary.newFolder(), sourceEndpoint = url)
        val publicAsset = base.fetchAvailableVersions().first()
        val legacy = Json.decodeFromString<app.universal.patch.manager.network.dto.ReVancedAsset>(
            """{"download_url":"https://git.example.org/files/one.rvp","created_at":"2026-10-05T00:00:00",
                "description":"unknown-account","version":"v1"}"""
        )
        requests.clear()
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, legacy))
        assertTrue(pinned.fetchLatestChangelog().asset.description.isBlank())
        val publicPin = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, publicAsset))
        assertEquals("Test", publicPin.fetchLatestChangelog().asset.description)
        assertTrue(requests.isEmpty())
    }

    @Test fun storedGitLabPinStillProtectsStorageAfterRemovingCredentials() = runBlocking {
        val origin = "https://git.example.org"
        val project = "$origin/api/v4/projects/123"
        val url = "$project/repository/files/patches.json/raw?ref=main"
        val storage = "https://storage.example/bundle.rvp?signature=removed-fixture"
        token = GitLabBundleToken(origin, "fixture")
        responses[url] = "{}"
        val api = "$project/releases?per_page=100&page="
        responses[api + 1] = """[{"tag_name":"v1","released_at":"2026-10-05T00:00:00Z",
            "assets":{"links":[{"name":"bundle.rvp","url":"$storage"}]}}]"""
        responses[api + 2] = "[]"
        val base = source(temporary.newFolder(), sourceEndpoint = url)
        val asset = base.fetchAvailableVersions().single()
        assertNotNull(asset.gitLabAssetKey)
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, asset))
        pinned.patchesJarFile.writeText("installed")
        token = null
        requests.clear()
        beforeResponse = { request ->
            assertNull(request.header("Authorization"))
            throw java.io.IOException("Cannot read $storage")
        }
        val error = failure { pinned.downloadLatest() }
        assertTrue(storage in requests && requests.all { it == storage })
        assertTrue(error is java.io.IOException)
        assertFalse(error.stackTraceToString().contains("removed-fixture"))
        assertEquals("installed", pinned.patchesJarFile.readText())
    }

    @Test fun privateManifestRedactsFailuresOnDirectStorageDownloads() = runBlocking {
        checkPrivateStorage("https://git.example.org/api/v4/projects/123/repository/files/patches.json/raw?ref=main")
    }

    @Test fun genericPackageIndexRedactsDirectStorageFailures() = runBlocking {
        checkPrivateStorage(genericIndex)
    }

    private suspend fun checkPrivateStorage(url: String) {
        val origin = "https://git.example.org"
        val storage = "https://storage.example/bundle.rvp?signature=fixture"
        token = GitLabBundleToken(origin, "fixture")
        responses[url] = """{"download_url":"$storage","created_at":"2026-10-04T00:00:00",
            "description":"Private","version":"v3"}"""
        val bundle = source(temporary.newFolder(), sourceEndpoint = url)
        bundle.patchesJarFile.writeText("installed")
        beforeResponse = { request ->
            if (request.url.host == "storage.example") {
                assertNull(request.header("Authorization"))
                throw java.io.IOException("Failed to read $storage")
            }
        }
        val error = failure { bundle.downloadLatest() }
        assertTrue(storage in requests)
        assertTrue(error is java.io.IOException)
        assertFalse(error.stackTraceToString().contains("signature=fixture"))
        assertEquals("installed", bundle.patchesJarFile.readText())
    }

    @Test fun rotatedGitLabResponseCannotPinAPublisherOrReplaceAnInstalledBundle() = runBlocking {
        val origin = "https://git.example.org"
        val project = "$origin/api/v4/projects/123"
        val url = "$project/repository/files/patches.json/raw?ref=main"
        val artifact = "$project/releases/v3/downloads/patches.rvp"
        val directory = temporary.newFolder()
        val bundle = source(directory, sourceEndpoint = url)
        token = GitLabBundleToken(origin, "first")
        responses[url] = index()
        beforeResponse = { token = GitLabBundleToken(origin, "replacement") }
        assertTrue(failure { bundle.fetchLatestReleaseInfo() } is java.io.IOException)
        assertFalse(directory.resolve("reseam-signer").exists())
        assertTrue(failure { bundle.fetchAvailableVersions() } is java.io.IOException)
        assertFalse(directory.resolve("reseam-signer").exists())

        responses[url] = """{"download_url":"$artifact","created_at":"2026-10-04T00:00:00",
            "description":"Private","version":"v3"}"""
        val installed = "previously installed".toByteArray()
        bundle.patchesJarFile.writeBytes(installed)
        download = patchJar()
        beforeResponse = { request ->
            if (request.url.toString() == artifact && request.method == "GET" && request.header("Range") == null) {
                token = null
            }
        }
        assertTrue(failure { bundle.downloadLatest() } is java.io.IOException)
        assertNull(token)
        assertArrayEquals(installed, bundle.patchesJarFile.readBytes())
        assertFalse(bundle.installedGitLabReleaseFile.exists())
    }

    @Test fun reexportedManifestRenewsTheSameSignedAsset() = checkReexportedManifest(true)

    @Test fun reexportedManifestRestoresDurablePublisherWithoutNetwork() = checkReexportedManifest(false)

    private fun checkReexportedManifest(temporaryDownload: Boolean) = runBlocking {
        val api = "https://git.example/api/v4/projects/123/repository/files"
        val clean = "$api/patches.json/raw?ref=main"
        val signed = "$clean&signature=manifest"
        val file = if (temporaryDownload) "https://storage.example/one.reseam" else "$api/one.reseam/raw?ref=v1"
        fun url(mark: String) = if (temporaryDownload) "$file?signature=$mark" else file
        fun index(mark: String) = """{"bundle":{"public_key":"$key"},"releases":[
            {"version":"2","download_url":"https://storage.example/two.reseam"},
            {"version":"1","download_url":"${url(mark)}"}]}"""
        responses[signed] = index("old")
        responses["https://git.example/api/v4/projects/123/releases?per_page=50"] = "[]"
        val base = source(temporary.newFolder(), sourceEndpoint = signed)
        val versions = base.fetchAvailableVersions()
        val previous = base.repositorySettings.withVersionSelection(true, versions.first())
        val snapshot = PatchBundleSnapshot(signed, "Saved", useSpecificVersion = true, selectedVersion = versions.last())
        val installed = snapshot.withoutSignedGitLabLinks().restoredReleaseSettings(previous)
        assertEquals(clean, installed.selectedVersion?.pageUrl)
        // Only the unsigned response supplies portable history, even on a signed installation.
        responses[clean] = index("old")
        val public = source(temporary.newFolder(), sourceEndpoint = clean).fetchAvailableVersions().last()
        val second = snapshot.copy(selectedVersion = installed.selectedVersion,
            changelogHistory = listOf(PatchBundleChangelogEntry.fromAsset(requireNotNull(installed.selectedVersion)),
                PatchBundleChangelogEntry.fromAsset(public)))
        val json = Json.encodeToString(second.withoutSignedGitLabLinks())
        assertFalse(json.contains("signature="))
        val backup = Json.decodeFromString<PatchBundleSnapshot>(json)
        val directory = temporary.newFolder()
        val restored = source(directory, sourceEndpoint = backup.endpoint)
            .withRepositorySettings(backup.restoredReleaseSettings(RepositoryBundleSettings()))
        responses[clean] = index("fresh")
        requests.clear()
        val release = restored.fetchLatestReleaseInfo(refresh = true)
        assertTrue(release.downloadUrl == url("fresh"))
        assertEquals(if (temporaryDownload) listOf(clean) else emptyList<String>(), requests.toList())
        assertEquals(key, directory.resolve("reseam-signer").readText())
        assertEquals(clean, backup.selectedVersion?.pageUrl)
        assertEquals(clean, backup.changelogHistory.single().pageUrl)
    }

    @Test fun changedPinOnSignedManifestRefreshesFromTheInstalledReseamIndex() = runBlocking {
        val url = "https://git.example/api/v4/projects/123/repository/files/patches.json/raw?ref=main"
        val signed = "$url&signature=manifest"
        val storage = "https://storage.example/one.reseam"
        fun releases(signature: String) = """{"bundle":{"public_key":"$key"},"releases":[
            {"version":"2","download_url":"https://storage.example/two.reseam"},
            {"version":"1","download_url":"$storage?signature=$signature"}]}"""
        responses[signed] = releases("old")
        responses["https://git.example/api/v4/projects/123/releases?per_page=50"] = "[]"
        val base = source(temporary.newFolder(), sourceEndpoint = signed)
        val versions = base.fetchAvailableVersions()
        val snapshot = PatchBundleSnapshot(signed, "Saved", useSpecificVersion = true, selectedVersion = versions.last())
        val backup = Json.encodeToString(snapshot.withoutSignedGitLabLinks())
        assertFalse(backup.contains("signature="))
        val restored = Json.decodeFromString<PatchBundleSnapshot>(backup)
        val previous = base.repositorySettings.withVersionSelection(true, versions.first())
        val pinned = base.withRepositorySettings(restored.restoredReleaseSettings(previous))
        responses[signed] = releases("fresh")
        requests.clear()
        val result = runCatching { pinned.fetchLatestReleaseInfo(refresh = true) }
        assertTrue(requests.toList() == listOf(signed))
        val release = result.getOrThrow()
        assertEquals("1", release.version)
        assertTrue(release.downloadUrl == "$storage?signature=fresh")
    }

    @Test fun restoredPublicPinOnSignedManifestChecksPublisherWithoutNetwork() = runBlocking {
        val signed = "https://git.example/group/repo/-/raw/main/patches.json?signature=fixture"
        responses[signed] = index()
        val pin = source(temporary.newFolder(), sourceEndpoint = signed).fetchAvailableVersions().last()
        val saved = PatchBundleSnapshot(signed, "Saved", useSpecificVersion = true, selectedVersion = pin)
            .withoutSignedGitLabLinks()
        val directory = temporary.newFolder()
        val base = source(directory, sourceEndpoint = signed)
        val restored = base.withRepositorySettings(saved.restoredReleaseSettings(base.repositorySettings))
        requests.clear()
        assertEquals(pin.version, restored.fetchLatestReleaseInfo(refresh = true).version)
        val signer = directory.resolve("reseam-signer")
        assertEquals(key, signer.readText())
        signer.writeText("cd".repeat(32))
        assertTrue(failure { restored.fetchLatestReleaseInfo(refresh = true) } is IllegalArgumentException)
        assertTrue(requests.isEmpty())
    }

    @Test fun legacySignedGitLabManifestIsRedactedFromBundleAndPinPages() = runBlocking {
        val url = "https://git.example/api/v4/projects/123/repository/files/patches.json/raw?ref=main"
        val signed = "$url&signature=temporary"
        responses[signed] = index()
        val pin = source(temporary.newFolder(), sourceEndpoint = signed).fetchAvailableVersions().last()
        val snapshot = PatchBundleSnapshot(signed, "Saved", useSpecificVersion = true, selectedVersion = pin,
            changelogHistory = listOf(PatchBundleChangelogEntry.fromAsset(pin, false)))
        val exported = snapshot.withoutSignedGitLabLinks()
        assertEquals(url, exported.endpoint)
        assertEquals(url, exported.selectedVersion?.pageUrl)
        assertTrue(exported.changelogHistory.isEmpty())
        assertTrue(requireNotNull(exported.selectedVersion).description.isEmpty())
        assertFalse(Json.encodeToString(exported).contains("temporary"))
        responses[url] = index()
        val public = source(temporary.newFolder(), sourceEndpoint = url).fetchAvailableVersions().last()
        val known = PatchBundleChangelogEntry.fromAsset(public).copy(pageUrl = signed)
        val portable = snapshot.copy(changelogHistory = listOf(known)).withoutSignedGitLabLinks()
        assertEquals(known.copy(pageUrl = url), portable.changelogHistory.single())
        val installed = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = pin)
        assertSame(installed, exported.restoredReleaseSettings(installed))
        assertNotEquals(installed, exported.copy(useLatest = true).restoredReleaseSettings(installed))
        val changed = requireNotNull(exported.selectedVersion).copy(version = "3")
        assertNotEquals(installed, exported.copy(selectedVersion = changed).restoredReleaseSettings(installed))
    }

    @Test fun privateTypedManifestFailureDropsInputAndCauseButPublicErrorSurvives() = runBlocking {
        val origin = "https://git.example.org:8443"
        val url = "$origin/api/v4/projects/123/repository/files/patches.json/raw?ref=main"
        val marker = "private-date-sentinel"
        responses[url] = """{"download_url":"https://example.org/patches.rvp?signature=fixture",
            "created_at":"$marker","description":"private","version":"3"}"""
        token = GitLabBundleToken(origin, "test-only")
        val privateError = failure { source(temporary.newFolder(), sourceEndpoint = url).fetchLatestReleaseInfo() }
        assertEquals("Invalid private bundle manifest", privateError.message)
        assertTrue(generateSequence(privateError) { it.cause }.all { it.message == privateError.message })
        assertFalse(privateError.stackTraceToString().contains(marker))
        token = null
        val publicError = failure { source(temporary.newFolder(), sourceEndpoint = url).fetchLatestReleaseInfo() }
        assertNotEquals(privateError.message, publicError.message)
        assertFalse(publicError.message.isNullOrBlank())
        assertEquals(listOf(url, url), requests.toList())
    }

    @Test fun privateReseamParseAndSignerFailuresNeverFallBackToReleaseLookup() = runBlocking {
        val origin = "https://git.example.org:8443"
        val url = "$origin/api/v4/projects/123/repository/files/patches.json/raw?ref=main"
        token = GitLabBundleToken(origin, "test-only")
        val directory = temporary.newFolder()
        val bundle = source(directory, sourceEndpoint = url, useLatest = true)
        responses[url] = """{"bundle":{"public_key":"$key"},"releases":[]}"""
        assertEquals("Invalid private bundle manifest", failure { bundle.fetchLatestReleaseInfo() }.message)
        assertEquals("Invalid private bundle manifest", failure { bundle.fetchAvailableVersions() }.message)
        responses[url] = index()
        val pin = directory.resolve("reseam-signer").apply { writeText("cd".repeat(32)) }
        assertTrue(failure { bundle.fetchLatestReleaseInfo() }.message.orEmpty().contains("publisher key changed"))
        assertEquals("cd".repeat(32), pin.readText())
        assertEquals(listOf(url, url, url), requests.toList())
    }

    @Test fun forgejoRepositoryDiscoversStableReseamAssetWithoutManifest() = runBlocking {
        val repository = "https://git.reseam.app/reseam/patches"
        val api = "https://git.reseam.app/api/v1/repos/reseam/patches/releases?limit=50"
        responses[api] = releases()
        val release = source(temporary.newFolder(), sourceEndpoint = repository).fetchLatestReleaseInfo()
        assertEquals("v1", release.version)
        assertEquals("$repository/releases/download/v1/patches.reseam", release.downloadUrl)
        assertEquals("$repository/releases/tag/v1", release.pageUrl)
        assertEquals(listOf(api), requests.toList())
    }

    @Test fun forgejoPrereleasesAndLatestRespectChannelAndIgnoreDrafts() = runBlocking {
        val repository = "https://git.reseam.app/reseam/patches"
        val api = "https://git.reseam.app/api/v1/repos/reseam/patches/releases?limit=50"
        responses[api] = releases()
        assertEquals("v2-dev", source(temporary.newFolder(), true, repository).fetchLatestReleaseInfo().version)
        assertEquals("v2-dev", source(temporary.newFolder(), sourceEndpoint = repository, useLatest = true)
            .fetchLatestReleaseInfo().version)
        assertEquals(listOf(api, api), requests.toList())
    }

    @Test fun latestDoesNotBypassTheIndexOnRouteReadFailure() = checkIndexReadFailure(false, 2)

    @Test fun pickerDoesNotBypassTheIndexOnRouteReadFailure() = checkIndexReadFailure(true, 2)

    @Test fun latestDoesNotBypassTheIndexOnGuardReadFailure() = checkIndexReadFailure(false, 3)

    @Test fun pickerDoesNotBypassTheIndexOnGuardReadFailure() = checkIndexReadFailure(true, 3)

    private fun checkIndexReadFailure(picker: Boolean, failAt: Int) = runBlocking {
        val origin = "https://git.example.org"
        val url = "$origin/team/patches/-/raw/main/patches.json"
        val project = "$origin/api/v4/projects/team%2Fpatches"
        val raw = "$project/repository/files/patches.json/raw?ref=main&lfs=true"
        val releases = "$project/releases?per_page="
        val other = """[{"tag_name":"v9","released_at":"2026-10-05T00:00:00Z",
            "assets":{"links":[{"name":"other.rvp","url":"/files/other.rvp"}]}}]"""
        responses[releases + "50"] = other
        responses[releases + "100&page=1"] = other
        responses[releases + "100&page=2"] = "[]"
        responses[raw] = index()
        val directory = temporary.newFolder()
        val bundle = source(directory, sourceEndpoint = url)
        val reads = AtomicInteger()
        token = GitLabBundleToken(origin, "fixture")
        // The first read captures the generation. Fail just once, during routing or before send.
        readToken = {
            if (reads.incrementAndGet() == failAt) throw GitLabCredentialReadException()
            token
        }
        suspend fun versions() = if (picker) bundle.fetchAvailableVersions().map { it.version }
            else listOf(bundle.fetchLatestReleaseInfo().version)
        val result = runCatching { versions() }
        assertFalse(result.getOrNull()?.contains("v9") == true)
        assertTrue(result.exceptionOrNull() is GitLabCredentialReadException)
        assertTrue(requests.isEmpty())
        assertFalse(directory.resolve("reseam-signer").exists())
        assertEquals(if (picker) listOf("2-dev", "1") else listOf("1"), versions())
        assertEquals(listOf(raw), requests.toList())
        assertEquals(key, directory.resolve("reseam-signer").readText())
    }

    @Test fun explicitForgejoManifestsDoNotReadGitLabSettings() = runBlocking {
        val origin = "https://forge.example:8443"
        val root = "$origin/team/project"
        val reads = AtomicInteger()
        readToken = { reads.incrementAndGet(); throw java.io.IOException("unavailable") }
        for (path in listOf("raw/branch/main", "raw/tag/v1", "raw/commit/abcdef", "releases/download/v1")) {
            val url = "$root/$path/patches.json"
            responses[url] = index()
            val bundle = source(temporary.newFolder(), sourceEndpoint = url)
            requests.clear()
            assertEquals("1", bundle.fetchLatestReleaseInfo().version)
            assertEquals("1", bundle.fetchLatestChangelog().asset.version)
            assertEquals(listOf(url), requests.toList())
            assertNull(bundle.releaseCredentialGeneration())
            assertFalse(bundle.changelogHistoryIdentity().contains("|credential="))
            assertTrue(bundle.configuredReleaseSource() is RepositoryReleaseSource.Forgejo)
            assertTrue(bundle.fetchAvailableVersions().any { it.version == "1" })
            assertEquals(0, reads.get())
        }
        requests.clear()
        for (url in listOf(root, "$root/-/raw/main/patches.json")) {
            val bundle = source(temporary.newFolder(), sourceEndpoint = url)
            assertTrue(failure { bundle.fetchLatestReleaseInfo() } is java.io.IOException)
            assertTrue(requests.isEmpty())
        }
        readToken = { GitLabBundleToken(origin, "fixture") }
        assertTrue(source(temporary.newFolder(), sourceEndpoint = root).configuredReleaseSource() is RepositoryReleaseSource.GitLab)
        val explicit = source(temporary.newFolder(), sourceEndpoint = "$root/raw/branch/main/patches.json")
        assertTrue(explicit.configuredReleaseSource() is RepositoryReleaseSource.Forgejo)
        assertNull(explicit.releaseCredentialGeneration())
    }

    @Test fun forgejoIndexRetainsPublisherValidation() = runBlocking {
        val indexEndpoint = "https://git.reseam.app/reseam/patches/raw/branch/main/patches.json"
        responses[indexEndpoint] = index()
        val directory = temporary.newFolder()
        val release = source(directory, sourceEndpoint = indexEndpoint).fetchLatestReleaseInfo()
        assertEquals("1", release.version)
        assertEquals(key, directory.resolve("reseam-signer").readText())
        assertEquals(listOf(indexEndpoint), requests.toList())
    }

    @Test fun gitLabApiIndexHasTheSameChannelAndPinControlsAsItsWebRawUrl() = runBlocking {
        for (project in listOf("team%2Fsubgroup%2Fpatches", "123")) {
            val url = "https://git.example.org:8443/api/v4/projects/$project/repository/files/dir%2Fpatches.json/raw?ref=main"
            responses[url] = index()
            val bundle = source(temporary.newFolder(), sourceEndpoint = url, usePrereleases = true)
            assertTrue(bundle.supportsPrereleases)
            assertEquals("2-dev", bundle.fetchLatestReleaseInfo().version)
            assertEquals(listOf("2-dev", "1"), bundle.fetchAvailableVersions().map { it.version })
        }
    }

    @Test fun numericGitLabPinKeepsTheInstalledTagsSelfLinkWithoutAnotherLookup() = runBlocking {
        val origin = "https://git.example.org:8443"
        val project = "$origin/api/v4/projects/123"
        val endpoint = "$project/repository/files/patches.json/raw?ref=main"
        val api = "$project/releases?per_page=100&page="
        val page = "$origin/team/patches/-/releases/v1"
        responses[endpoint] = "{}"
        responses[api + 1] = """[{"tag_name":"v1","released_at":"2026-10-05T00:00:00Z",
            "_links":{"self":"$page"},"assets":{"links":[{"name":"patches.reseam",
            "url":"$project/releases/v1/downloads/patches.reseam"}]}}]"""
        responses[api + 2] = "[]"
        val base = source(temporary.newFolder(), sourceEndpoint = endpoint, installedVersionSignature = "v1")
        val asset = base.fetchAvailableVersions().single()
        assertNull(releasePageFromArtifact(asset.downloadUrl))
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, asset))
        assertEquals(page, pinned.installedGitLabReleasePage(pinned.installedVersionSignature))
        assertNull(pinned.installedGitLabReleasePage("v1+other"))
        assertNull(pinned.installedGitLabReleasePage(null))
        val unpinned = pinned.withRepositorySettings(pinned.repositorySettings.withVersionSelection(false))
        assertNull(unpinned.installedGitLabReleasePage("v1"))
        for (url in listOf(page.replace(":8443", ":9443"), page.replace("https://", "https://user@"), endpoint)) {
            val imported = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, asset.copy(pageUrl = url)))
            assertNull(imported.installedGitLabReleasePage("v1"))
        }
        assertEquals(listOf(endpoint, api + 1, api + 2), requests.toList())
    }

    @Test fun backupRefreshesOnlyTheExactPinnedGitLabAssetWithoutExportingEitherSignature() = runBlocking {
        val project = "https://git.example.org:8443/api/v4/projects/123"
        val endpoint = "$project/repository/files/patches.json/raw?ref=main"
        val picker = "$project/releases?per_page=100&page="
        val api = "$project/releases?per_page=50"
        fun link(name: String, query: String) = """{"name":"$name","url":"$project/releases/v3/downloads/$name?$query"}"""
        fun release(tag: String, vararg links: String) = """{"tag_name":"$tag","released_at":"2026-10-05T00:00:00Z",
            "assets":{"links":[${links.joinToString(",")}]}}"""
        responses[endpoint] = "{}"
        val old = release("v3", link("patches.rvp", "signature=old"), link("patches.rvp.sig", "signature=old-sig"))
        responses[picker + 1] = "[$old]"
        responses[picker + 2] = "[]"
        val base = source(temporary.newFolder(), sourceEndpoint = endpoint)
        val chosen = base.fetchAvailableVersions().single()
        assertTrue(chosen.downloadUrl.endsWith("signature=old"))
        assertTrue(requireNotNull(chosen.signatureDownloadUrl).endsWith("signature=old-sig"))
        val other = link("other.rvp", "signature=other")
        val fresh = link("patches.rvp", "signature=fresh")
        val newer = release("v4", fresh)
        val exact = release("v3", other, fresh, link("patches.rvp.sig", "signature=fresh-sig"))
        responses[api] = "[$newer]"
        responses["$api&page=2"] = "[$exact]"
        for (pin in listOf(chosen, chosen.copy(gitLabAssetKey = null))) {
            val snapshot = PatchBundleSnapshot(endpoint, "Test", useSpecificVersion = true, selectedVersion = pin)
            val exported = snapshot.withoutSignedGitLabLinks()
            val backup = Json.encodeToString(PatchBundleExportFile(listOf(exported)))
            assertFalse(backup.contains("signature="))
            val restored = Json.decodeFromString<PatchBundleExportFile>(backup).bundles.single()
            assertEquals(exported, restored.withoutSignedGitLabLinks())
            val installed = base.repositorySettings.withVersionSelection(true, pin)
            assertSame(installed, restored.restoredReleaseSettings(installed))
            val settings = restored.restoredReleaseSettings(base.repositorySettings)
            val pinned = base.withRepositorySettings(settings)
            val refreshed = pinned.fetchLatestReleaseInfo(refresh = true)
            assertEquals("v3", refreshed.version)
            assertTrue(refreshed.downloadUrl.endsWith("signature=fresh"))
            assertTrue(requireNotNull(refreshed.signatureDownloadUrl).endsWith("signature=fresh-sig"))
            assertEquals(listOf(api, "$api&page=2"), requests.toList().takeLast(2))
            assertTrue(pin.downloadUrl.endsWith("signature=old"))
            for (wrong in listOf(release("v3", other), release("v3", fresh, fresh))) {
                responses["$api&page=2"] = "[$wrong]"
                assertTrue(failure { pinned.fetchLatestReleaseInfo(refresh = true) } is IllegalStateException)
            }
            responses["$api&page=2"] = "[$exact]"
        }
    }

    @Test fun legacyGitLabReleaseReimportPreservesAnIdenticalPublicSelection() = runBlocking {
        val root = "https://gitlab.com/team/patches"
        val manifestUrl = "$root/-/raw/main/patches.json"
        responses[manifestUrl] = "{}"
        val url = "$root/-/releases/v1/downloads/bundle.rvp"
        val page = "$root/-/releases/v1"
        val api = "https://gitlab.com/api/v4/projects/team%2Fpatches/releases?per_page=100&page="
        responses[api + 1] = """[{"tag_name":"v1","released_at":"2026-10-05T00:00:00Z",
            "description":"Public notes","assets":{"links":[{"name":"bundle.rvp","url":"$url"}]}}]"""
        responses[api + 2] = "[]"
        val base = source(temporary.newFolder(), sourceEndpoint = manifestUrl)
        val current = base.fetchAvailableVersions().single()
        assertNotNull(current.gitLabAssetKey)
        assertEquals("", current.gitLabNotesGeneration)
        val previous = base.repositorySettings.withVersionSelection(true, current)
        val old = Json.decodeFromString<PatchBundleSnapshot>("""{"endpoint":"$manifestUrl","name":"Test",
            "useSpecificVersion":true,"useLatest":false,"usePrereleases":false,"selectedVersion":{
            "download_url":"$url","created_at":"2026-10-05T00:00:00","version":"v1",
            "page_url":"$page","description":"Public notes"}}""")
        val legacy = requireNotNull(old.selectedVersion)
        assertTrue(legacy == current.copy(gitLabAssetKey = null, gitLabNotesGeneration = null))
        requests.clear()
        val restored = old.restoredReleaseSettings(previous)
        assertTrue(previous === restored)
        assertEquals("Public notes", base.withRepositorySettings(restored).fetchLatestChangelog().asset.description)
        assertTrue(requests.isEmpty())
        assertNull(old.restoredReleaseSettings(RepositoryBundleSettings()).selectedVersion?.gitLabNotesGeneration)
        for (other in listOf(old.copy(useLatest = true), old.copy(useSpecificVersion = false),
            old.copy(selectedVersion = legacy.copy(fileHash = "changed")),
            old.copy(selectedVersion = legacy.copy(downloadUrl = "$root/other.rvp")),
            old.copy(selectedVersion = legacy.copy(pageUrl = "$root/-/releases/v2")),
            old.copy(selectedVersion = legacy.copy(reseamPublicKey = key)),
            old.copy(selectedVersion = legacy.copy(gitLabAssetKey = "other")))) {
            assertTrue(previous != other.restoredReleaseSettings(previous))
        }
    }

    @Test fun reexportedLegacyGitLabPinKeepsTheInstalledSelfHostedSelection() = checkLegacyReexport(false)

    @Test fun reexportedLegacyGitLabPinKeepsTheReselectedPublicRelease() = checkLegacyReexport(true)

    private fun checkLegacyReexport(reselected: Boolean) = runBlocking {
        val origin = "https://git.example.org:8443"
        val root = "$origin/team/patches"
        val url = if (reselected) "$root/-/raw/main/patches.json" else root
        val page = "$root/-/releases/v1"
        val file = "$page/downloads/bundle.rvp"
        val old = Json.decodeFromString<PatchBundleSnapshot>("""{"endpoint":"$url","name":"Test",
            "useSpecificVersion":true,"useLatest":false,"usePrereleases":false,"selectedVersion":{
            "download_url":"$file","created_at":"2026-10-05T00:00:00","version":"v1",
            "page_url":"$page","description":"Legacy notes"}}""")
        val legacy = requireNotNull(old.selectedVersion)
        val base = source(temporary.newFolder(), sourceEndpoint = url)
        val live = if (reselected) {
            val api = "$origin/api/v4/projects/team%2Fpatches/releases?per_page=100&page="
            responses[url] = "{}"
            responses[api + 1] = """[{"tag_name":"v1","released_at":"2026-10-05T00:00:00Z",
                "description":"Legacy notes","assets":{"links":[{"name":"bundle.rvp","url":"$file"}]}}]"""
            responses[api + 2] = "[]"
            base.fetchAvailableVersions().single().also {
                assertNotNull(it.gitLabAssetKey)
                assertEquals("", it.gitLabNotesGeneration)
                assertTrue(legacy == it.copy(gitLabAssetKey = null, gitLabNotesGeneration = null))
            }
        } else {
            assertTrue(base.configuredReleaseSource() is RepositoryReleaseSource.Forgejo)
            legacy
        }
        val installed = base.repositorySettings.withVersionSelection(true, live)
        requests.clear()
        val export = PatchBundleExportFile(listOf(old.withoutSignedGitLabLinks(base.configuredReleaseSource())))
        val encoded = Json.encodeToString(export)
        assertFalse(encoded.contains("Legacy notes"))
        val decoded = Json.decodeFromString<PatchBundleExportFile>(encoded).bundles.single().withPortableHistory()
        val pin = requireNotNull(decoded.selectedVersion)
        assertTrue(legacy.copy(description = "") == pin)
        val fresh = decoded.restoredReleaseSettings(RepositoryBundleSettings())
        assertTrue(fresh.selectedVersion == pin)
        for (other in listOf(decoded.copy(useLatest = true), decoded.copy(usePrereleases = true),
            decoded.copy(useSpecificVersion = false), decoded.copy(selectedVersion = pin.copy(version = "v2")),
            decoded.copy(selectedVersion = pin.copy(fileHash = "changed")),
            decoded.copy(selectedVersion = pin.copy(downloadUrl = "$page/downloads/other.rvp")),
            decoded.copy(selectedVersion = pin.copy(signatureDownloadUrl = "$file.asc")),
            decoded.copy(selectedVersion = pin.copy(pageUrl = "$root/-/releases/v2")),
            decoded.copy(selectedVersion = pin.copy(reseamPublicKey = key)),
            decoded.copy(selectedVersion = pin.copy(gitLabAssetKey = "different")))) {
            assertTrue(other.restoredReleaseSettings(installed) != installed)
        }
        assertSame(installed, decoded.restoredReleaseSettings(installed))
        assertTrue(requests.isEmpty())
    }

    @Test fun legacyGitLabEvidenceUsesEffectiveHttpsOrigin() = runBlocking {
        val host = "https://git.example.org"
        val root = "$host/team/patches"
        val link = "$root/-/releases/v3"
        val legacy = Json.decodeFromString<app.universal.patch.manager.network.dto.ReVancedAsset>(
            releaseManifest(link).replace("patches.rvp", "patches.rvp?signature=fixture"))
        for ((endpoint, page) in listOf(root to link.replace(host, "$host:443"),
            root.replace(host, "$host:443") to link, root.replace("team", "%74eam") to link,
            root to link.replace("patches", "%70atches"))) {
            val pin = legacy.copy(pageUrl = page)
            val snapshot = PatchBundleSnapshot(endpoint, "Test", useSpecificVersion = true, selectedVersion = pin,
                changelogHistory = listOf(PatchBundleChangelogEntry.fromAsset(pin)))
            val exported = snapshot.withoutSignedGitLabLinks()
            assertTrue(requireNotNull(exported.selectedVersion).downloadUrl.isEmpty())
            assertFalse(Json.encodeToString(exported).contains("Summary"))
            assertTrue(snapshot.copy(selectedVersion = null).withPortableHistory().changelogHistory.isEmpty())
            val base = source(temporary.newFolder(), sourceEndpoint = endpoint)
            val installed = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, pin))
            assertTrue(installed.fetchLatestChangelog().asset.description.isBlank())
        }
        val parsed = bundleManifestSource(root)
        for (other in listOf(link.replace(host, "$host:8443"), link.replace("team", "other"),
            link.replace("/-/releases/", "/releases/tag/"), link.replace("https://", "https://user@"),
            link.replace("https://", "http://"), link.replace("team/patches", "team%2Fpatches"))) {
            assertNull(parsed.gitLabProjectForPin(legacy.copy(pageUrl = other)))
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun legacySelfHostedReleasePageIdentifiesUnverifiedNotesButNotForgejoNotes() = runBlocking {
        val root = "https://git.example.org:8443/team/patches"
        val base = source(temporary.newFolder(), sourceEndpoint = root)
        val pin = Json.decodeFromString<app.universal.patch.manager.network.dto.ReVancedAsset>(
            """{"download_url":"$root/files/bundle.rvp","created_at":"2026-10-05T00:00:00",
                "description":"Legacy notes","page_url":"$root/-/releases/v1","version":"v1"}"""
        )
        val forgejo = pin.copy(pageUrl = "$root/releases/tag/v1")
        val normal = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, forgejo))
        assertEquals("Legacy notes", normal.fetchLatestChangelog().asset.description)
        val gitlab = source(temporary.newFolder(), sourceEndpoint = root)
            .withRepositorySettings(base.repositorySettings.withVersionSelection(true, pin))
        assertTrue(gitlab.fetchLatestChangelog().asset.description.isBlank())
        assertTrue(requests.isEmpty())
    }

    @Test fun unchangedGitLabPinsReimportOfflineButChangedArtifactsStillRequireRefresh() {
        val project = "https://git.example.org/api/v4/projects/123/repository/files"
        val url = "$project/patches.json/raw?ref=main"
        val file = "$project/bundle.reseam/raw?ref=stable&lfs=true"
        for (suffix in listOf("", "&signature=temporary")) {
            val live = requireNotNull(ReseamBundleIndex.parse(
                Json.parseToJsonElement(index().replace("stable.reseam", file + suffix)) as kotlinx.serialization.json.JsonObject,
                url, false
            )).asset
            val previous = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = live)
            val snapshot = PatchBundleSnapshot(url, "Test", useSpecificVersion = true, selectedVersion = live)
            val restored = Json.decodeFromString<PatchBundleSnapshot>(Json.encodeToString(snapshot.withoutSignedGitLabLinks()))
            val pin = requireNotNull(restored.selectedVersion)
            assertEquals(if (suffix.isEmpty()) file else "", pin.downloadUrl)
            assertSame(previous, restored.restoredReleaseSettings(previous))
            for (other in listOf(
                restored.copy(useLatest = true), restored.copy(useSpecificVersion = false),
                restored.copy(selectedVersion = pin.copy(version = "2")),
                restored.copy(selectedVersion = pin.copy(gitLabAssetKey = gitLabUrlKey(file.replace("stable", "dev")))),
                restored.copy(selectedVersion = pin.copy(gitLabAssetKey = gitLabUrlKey(file.replace("bundle", "other")))),
            )) assertNotEquals(previous, other.restoredReleaseSettings(previous))
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun publicGitLabFilePinOutlivesTheSingleReleaseIndexAndRestoresItsPublisher() = runBlocking {
        val files = "https://git.example.org/api/v4/projects/123/repository/files"
        val endpoint = "$files/patches.json/raw?ref=main"
        val file = "$files/release.reseam/raw?ref=v1&lfs=true"
        fun manifest(tag: String) = """{"bundle":{"name":"Test","public_key":"$key"},
            "release":{"version":"$tag","download_url":"release.reseam?ref=$tag"}}"""
        responses[endpoint] = manifest("v1")
        val original = source(temporary.newFolder(), sourceEndpoint = endpoint).fetchAvailableVersions().single()
        val snapshot = PatchBundleSnapshot(endpoint, "Test", useSpecificVersion = true, selectedVersion = original)
        val restored = Json.decodeFromString<PatchBundleSnapshot>(Json.encodeToString(snapshot.withoutSignedGitLabLinks()))
        assertEquals(file, restored.selectedVersion?.downloadUrl)
        responses[endpoint] = manifest("v2")
        requests.clear()
        val directory = temporary.newFolder()
        val base = source(directory, sourceEndpoint = endpoint)
        val pinned = base.withRepositorySettings(restored.restoredReleaseSettings(base.repositorySettings))
        val release = pinned.fetchLatestReleaseInfo(refresh = true)
        assertEquals("v1", release.version)
        assertEquals(file, release.downloadUrl)
        val signer = directory.resolve("reseam-signer")
        assertEquals(key, signer.readText())
        signer.writeText("cd".repeat(32))
        assertTrue(failure { pinned.fetchLatestReleaseInfo(refresh = true) } is IllegalArgumentException)
        assertEquals("cd".repeat(32), signer.readText())
        assertTrue(requests.isEmpty())
        for (unsafe in listOf("$file&access_token=temporary", "$file&signature=temporary", "$file#temporary",
            "$file&ref=other", file.replace("/123/", "/456/"), file.replace("https://", "https://user@"))) {
            val exported = snapshot.copy(selectedVersion = original.copy(downloadUrl = unsafe)).withoutSignedGitLabLinks()
            assertEquals("", exported.selectedVersion?.downloadUrl)
        }
    }

    @Test fun legacyPinWithExplicitHttpsPortSurvivesAnAdvancedIndex() = runBlocking {
        checkEquivalentGitLabOrigin("https://git.example.org", "https://git.example.org:443")
    }

    @Test fun defaultHttpsPortOnTheManifestKeepsTheNormalizedArtifact() = runBlocking {
        checkEquivalentGitLabOrigin("https://git.example.org:443", "https://git.example.org")
    }

    private suspend fun checkEquivalentGitLabOrigin(manifestOrigin: String, fileOrigin: String) {
        val endpoint = "$manifestOrigin/team/patches/-/raw/main/patches.json"
        val artifact = "$fileOrigin/team/patches/-/raw/v1/file.reseam?ref_type=tags"
        val filesApi = "$fileOrigin/api/v4/projects/team%2Fpatches/repository/files/file.reseam/raw?ref=v1&lfs=true"
        fun manifest(tag: String) = """{"bundle":{"name":"Test","public_key":"$key"},
            "release":{"version":"$tag","download_url":"${artifact.replace("/v1/", "/$tag/")}"}}"""
        val requestUrl = endpoint.replace(":443/", "/")
        responses[requestUrl] = manifest("v1")
        val selected = source(temporary.newFolder(), sourceEndpoint = endpoint).fetchAvailableVersions().single()
        // Legacy absolute references kept the explicit port. Current URL resolution normalizes it.
        fun export(file: String): PatchBundleSnapshot {
            val pin = selected.copy(downloadUrl = file)
            val snapshot = PatchBundleSnapshot(endpoint, "Saved", useSpecificVersion = true, selectedVersion = pin)
            return Json.decodeFromString(Json.encodeToString(snapshot.withoutSignedGitLabLinks()))
        }
        for (file in listOf(artifact, filesApi)) {
            for (unsafe in listOf(file.replace(fileOrigin, "https://git.example.org:8443"),
                file.replace(fileOrigin, "http://git.example.org:443"), file.replace("https://", "https://user@"),
                file.replace("https://", "https://@"), file.replace("/team", "/other"),
                "$file#fragment", "$file&signature=temporary", "$file&${file.substringAfter('?')}")) {
                assertEquals("", export(unsafe).selectedVersion?.downloadUrl)
            }
        }
        responses[requestUrl] = manifest("v2")
        requests.clear()
        for (file in listOf(artifact, filesApi)) {
            val saved = export(file)
            assertEquals(file, saved.selectedVersion?.downloadUrl)
            val directory = temporary.newFolder()
            val base = source(directory, sourceEndpoint = endpoint)
            val pinned = base.withRepositorySettings(saved.restoredReleaseSettings(base.repositorySettings))
            val release = pinned.fetchLatestReleaseInfo(refresh = true)
            assertEquals("v1", release.version)
            assertEquals(file, release.downloadUrl)
            assertEquals(key, directory.resolve("reseam-signer").readText())
            assertTrue(requests.isEmpty())
        }
    }

    @Test fun durableWebRawDownloadSurvivesAnAdvancedIndex() = runBlocking {
        checkDurableWebRawDownload("https://git.example.org/team/subgroup/patches/-/raw")
    }

    @Test fun encodedProjectKeepsTheOriginalDurablePinAfterIndexAdvances() = runBlocking {
        checkDurableWebRawDownload("https://git.example.org/team/rev%2Epatches/-/raw")
    }

    private suspend fun checkDurableWebRawDownload(repo: String) {
        val url = "$repo/main/patches.json"
        fun manifest(tag: String) = """{"bundle":{"public_key":"$key"},
            "release":{"version":"$tag","download_url":"$repo/$tag/file.reseam?download=1&ref_type=tags"}}"""
        responses[url] = manifest("v1")
        val original = source(temporary.newFolder(), sourceEndpoint = url).fetchAvailableVersions().single()
        fun export(artifact: String): PatchBundleSnapshot {
            val snapshot = PatchBundleSnapshot(url, "Saved", useSpecificVersion = true,
                selectedVersion = original.copy(downloadUrl = artifact))
            return Json.decodeFromString(Json.encodeToString(snapshot.withoutSignedGitLabLinks()))
        }
        val file = original.downloadUrl
        val restored = export(file)
        assertEquals(file, restored.selectedVersion?.downloadUrl)
        assertEquals("", export(file.replace("/team/", "/other/")).selectedVersion?.downloadUrl)
        assertEquals("", export(file.replace("/team/", "/team%2F")).selectedVersion?.downloadUrl)
        assertEquals("", export(file.replace("git.example.org/", "git.example.org:8443/")).selectedVersion?.downloadUrl)
        for (query in listOf("download=0", "download=true", "download=false&ref_type=heads")) {
            val durable = "${file.substringBefore('?')}?$query"
            assertEquals(durable, export(durable).selectedVersion?.downloadUrl)
        }
        for (suffix in listOf("&signature=fixture", "&download=1", "&download=0", "&ref_type=heads")) {
            assertEquals("", export(file + suffix).selectedVersion?.downloadUrl)
        }
        assertEquals("", export(file.replace("download=1", "download=fixture")).selectedVersion?.downloadUrl)
        responses[url] = manifest("v2")
        requests.clear()
        val base = source(temporary.newFolder(), sourceEndpoint = url)
        val pinned = base.withRepositorySettings(restored.restoredReleaseSettings(base.repositorySettings))
        assertEquals(file, pinned.fetchLatestReleaseInfo(refresh = true).downloadUrl)
        assertTrue(requests.isEmpty())
    }

    @Test fun publicGitLabWebRawPinSurvivesAnAdvancedIndexWithoutLeakingTemporaryLinks() = runBlocking {
        val project = "https://git.example.org/team/subgroup/patches"
        val endpoint = "$project/-/raw/main/patches.json"
        fun file(tag: String) = "$project/-/raw/$tag/release.reseam?ref_type=tags"
        fun manifest(tag: String) = """{"bundle":{"name":"Test","public_key":"$key"},
            "release":{"version":"$tag","download_url":"${file(tag)}"}}"""
        responses[endpoint] = manifest("v1")
        val original = source(temporary.newFolder(), sourceEndpoint = endpoint).fetchAvailableVersions().single()
        fun export(url: String): PatchBundleSnapshot {
            val snapshot = PatchBundleSnapshot(endpoint, "Test", useSpecificVersion = true,
                selectedVersion = original.copy(downloadUrl = url))
            return Json.decodeFromString<PatchBundleSnapshot>(Json.encodeToString(snapshot.withoutSignedGitLabLinks()))
        }
        val tag = file("v1")
        val branch = tag.replace("=tags", "=heads")
        assertEquals(branch, export(branch).selectedVersion?.downloadUrl)
        assertNotEquals(gitLabUrlKey(tag), gitLabUrlKey(branch))
        assertEquals(gitLabUrlKey(tag), gitLabUrlKey("$tag&signature=temporary"))
        for (unsafe in listOf("$tag&access_token=temporary", "$tag&signature=temporary", "$tag#temporary",
            "$tag&ref_type=tags", "$tag&ref_type=heads", "$tag&ref=other", "$tag&lfs=true",
            tag.replace("=tags", "=other"), tag.replace("/patches/", "/other/"), tag.replace("/-/raw/", "/-/blob/"),
            tag.replace("git.example.org", "other.example.org"), tag.replace("https://", "https://user@"))) {
            assertEquals(unsafe, "", export(unsafe).selectedVersion?.downloadUrl)
        }
        responses[endpoint] = manifest("v2")
        requests.clear()
        val directory = temporary.newFolder()
        val base = source(directory, sourceEndpoint = endpoint)
        val pinned = base.withRepositorySettings(export(tag).restoredReleaseSettings(base.repositorySettings))
        val release = pinned.fetchLatestReleaseInfo(refresh = true)
        assertEquals("v1", release.version)
        assertEquals(tag, release.downloadUrl)
        assertEquals(key, directory.resolve("reseam-signer").readText())
        assertTrue(requests.isEmpty())
    }

    @Test fun freshImportKeepsTheEncodedManifestAndRenewsItsPin() = runBlocking {
        val raw = "https://git.example.org:8443/team/rev%2Epatches/-/raw/main/patches.json?ref_type=heads"
        val storage = "https://storage.example/patches.reseam"
        responses[raw] = index().replace("stable.reseam", "$storage?signature=old")
        val original = source(temporary.newFolder(), sourceEndpoint = raw)
        val pin = original.fetchAvailableVersions().single { it.version == "1" }
        val saved = PatchBundleSnapshot(raw, "Test", useSpecificVersion = true, selectedVersion = pin)
        val snapshot = Json.decodeFromString<PatchBundleSnapshot>(Json.encodeToString(saved.withoutSignedGitLabLinks()))
        assertEquals("", snapshot.selectedVersion?.downloadUrl)
        requests.clear()
        val directory = temporary.newFolder()
        val normalized = requireNotNull(customGitRepositoryUrl(snapshot.endpoint))
        val persisted = Source.from(normalized).toString()
        RepositoryBundleSettingsStore.write(directory, snapshot.restoredReleaseSettings(RepositoryBundleSettings()))
        val restored = source(directory, sourceEndpoint = persisted)
            .withRepositorySettings(RepositoryBundleSettingsStore.read(directory))
        assertEquals(snapshot.endpoint, restored.endpoint)
        assertEquals(persisted, customGitRepositoryUrl(persisted))
        responses[raw] = index().replace("stable.reseam", "$storage?signature=new")
        assertEquals("$storage?signature=new", restored.fetchLatestReleaseInfo(refresh = true).downloadUrl)
        assertEquals(listOf(raw), requests.toList())
    }

    @Test fun restoredStoragePinAcceptsNewSignaturesButNotAnotherQuerySelectedFile() = runBlocking {
        val url = "https://git.example.org/team/repo/-/raw/main/patches.json"
        val storage = "https://storage.example/download"
        val base = source(temporary.newFolder(), sourceEndpoint = url)
        fun manifest(query: String) = index().replace("stable.reseam", "$storage?$query")
        responses[url] = manifest("asset=first&signature=old&expires=100")
        val asset = base.fetchAvailableVersions().single { it.version == "1" }
        val saved = PatchBundleSnapshot(url, "Saved", useSpecificVersion = true, selectedVersion = asset)
        val json = Json.encodeToString(saved.withoutSignedGitLabLinks())
        assertFalse(json.contains("asset="))
        assertFalse(json.contains("signature="))
        val snapshot = Json.decodeFromString<PatchBundleSnapshot>(json)
        val pinned = base.withRepositorySettings(snapshot.restoredReleaseSettings(RepositoryBundleSettings()))
        val fresh = "expires=200&signature=new&asset=first"
        responses[url] = manifest(fresh)
        assertEquals("$storage?$fresh", pinned.fetchLatestReleaseInfo(refresh = true).downloadUrl)
        val changed = fresh.replace("first", "second")
        val different = RepositoryBundleSettings(useSpecificVersion = true,
            selectedVersion = asset.copy(downloadUrl = "$storage?$changed"))
        assertNotEquals(different, snapshot.restoredReleaseSettings(different))
        for (query in listOf(changed, "$fresh&asset=second", "signature=new")) {
            responses[url] = manifest(query)
            assertTrue(failure { pinned.fetchLatestReleaseInfo(refresh = true) } is IllegalStateException)
        }
        assertTrue(requests.all { it == url })
    }

    @Test fun gitLabIndexBackupRestoresTheExactFileAndChecksThePublisher() = runBlocking {
        val url = "https://git.example.org/api/v4/projects/123/repository/files/patches.json/raw?ref=main"
        val directory = temporary.newFolder()
        val base = source(directory, sourceEndpoint = url)
        responses[url] = index().replace("stable.reseam", "stable.reseam?signature=old")
        val asset = base.fetchAvailableVersions().single { it.version == "1" }
        val snapshot = PatchBundleSnapshot(url, "Test", useSpecificVersion = true, selectedVersion = asset)
        val backup = Json.encodeToString(snapshot.withoutSignedGitLabLinks())
        assertFalse(backup.contains("signature=old"))
        val restored = Json.decodeFromString<PatchBundleSnapshot>(backup)
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, restored.selectedVersion))
        val fresh = index().replace("stable.reseam", "stable.reseam?lfs=true&signature=fresh&ref=main")
        responses[url] = fresh
        val release = pinned.fetchLatestReleaseInfo(refresh = true)
        assertEquals("1", release.version)
        assertTrue(release.downloadUrl.contains("signature=fresh"))
        assertTrue(release.downloadUrl.contains("ref=main"))
        for (invalid in listOf(
            fresh.replace("stable.reseam", "other.reseam"),
            fresh.replace("ref=main", "ref=dev"),
            fresh.replace("lfs=true", "lfs=false"),
            fresh.replace("2-dev", "1").replace("dev.reseam", "stable.reseam"),
        )) {
            responses[url] = invalid
            assertTrue(failure { pinned.fetchLatestReleaseInfo(refresh = true) } is IllegalStateException)
        }
        responses[url] = fresh.replace(key, "cd".repeat(32))
        assertTrue(failure { pinned.fetchLatestReleaseInfo(refresh = true) } is IllegalArgumentException)
        assertEquals(key, directory.resolve("reseam-signer").readText())
        assertTrue(requests.all { it == url })
    }

    @Test fun legacySelfHostedPinUsesGitLabEvidenceWithoutRewritingForgejoBackups() = runBlocking {
        val origin = "https://git.example.org:8443"
        val root = "$origin/team/patches"
        val base = source(temporary.newFolder(), sourceEndpoint = root)
        val api = "$origin/api/v4/projects/team%2Fpatches/releases?per_page=50"
        val file = "$root/-/releases/v3/downloads/patches.rvp"
        responses[api] = """[{"tag_name":"v3","released_at":"2026-10-05T00:00:00Z",
            "assets":{"links":[{"name":"patches.rvp","url":"$file?signature=fresh"}]}}]"""
        val legacy = Json.decodeFromString<app.universal.patch.manager.network.dto.ReVancedAsset>(
            """{"download_url":"$file?signature=old","created_at":"2026-10-05T00:00:00",
                "description":"Test","version":"v3","page_url":"$root/-/releases/v3"}"""
        )
        val snapshot = PatchBundleSnapshot(root, "Test", useSpecificVersion = true, selectedVersion = legacy)
        val exported = snapshot.withoutSignedGitLabLinks()
        assertEquals("", exported.selectedVersion?.downloadUrl)
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, exported.selectedVersion))
        assertEquals("$file?signature=fresh", pinned.fetchLatestReleaseInfo(refresh = true).downloadUrl)
        val forgejo = snapshot.copy(selectedVersion = legacy.copy(pageUrl = "$root/releases/tag/v3",
            downloadUrl = "$root/releases/download/v3/patches.rvp?opaque=1"))
        assertEquals(forgejo, forgejo.withoutSignedGitLabLinks())
        token = GitLabBundleToken(origin, "test-only")
        val noPage = snapshot.copy(selectedVersion = legacy.copy(pageUrl = "https://old-user@git.example.org:8443/team/patches/-/releases/v3"))
        val sanitized = noPage.withoutSignedGitLabLinks(base.configuredReleaseSource())
        assertNull(sanitized.selectedVersion?.pageUrl)
        assertEquals("", sanitized.selectedVersion?.downloadUrl)
    }

    private val publicIndex = "https://gitlab.com/team/patches/-/raw/main/patches.json"
    private val numericIndex = "https://git.example.org/api/v4/projects/123/repository/files/patches.json/raw?ref=main"
    private val githubPage = "https://github.com/upstream/patches/releases/tag/v3"
    private val githubReleases = "https://api.github.com/repos/upstream/patches/releases"
    private val githubBody = """{"tag_name":"v3","body":"Full release notes"}"""

    private fun releaseManifest(page: String) = """{"download_url":"https://cdn.example.org/patches.rvp",
        "page_url":"$page","created_at":"2026-10-04T00:00:00","description":"Summary","version":"v3"}"""

    @Test fun publicGitLabManifestKeepsGitHubChangelog() = runBlocking {
        responses[publicIndex] = releaseManifest(githubPage)
        val tag = "$githubReleases/tags/v3"
        responses[tag] = githubBody
        val bundle = source(temporary.newFolder(), sourceEndpoint = publicIndex)
        val result = bundle.fetchLatestChangelog()
        assertEquals("Full release notes", result.asset.description)
        assertTrue(result.hasReleaseBody)
        assertEquals(githubPage, result.asset.pageUrl)
        assertEquals(listOf(publicIndex, tag), requests.toList())
    }

    @Test fun publicGitLabManifestKeepsGitHubHistory() = runBlocking {
        responses[publicIndex] = releaseManifest(githubPage)
        val history = "$githubReleases?per_page=20&page=1"
        responses[history] = """[$githubBody,{"tag_name":"v2-beta","prerelease":true},
            {"tag_name":"v2","body":"Earlier release"}]"""
        val bundle = source(temporary.newFolder(), sourceEndpoint = publicIndex)
        val entries = bundle.fetchHistoricalChangelogEntries(2)
        assertEquals(listOf("v3", "v2"), entries.map { it.version })
        assertEquals(listOf("Full release notes", "Earlier release"), entries.map { it.description })
        assertEquals(listOf(publicIndex, history), requests.toList())
    }

    @Test fun anonymousRetryKeepsOnlyPublicGitHubNotes() = runBlocking {
        token = GitLabBundleToken("https://git.example.org", "fixture")
        val sent = ConcurrentLinkedQueue<Boolean>()
        beforeResponse = { sent += it.header("Authorization") != null }
        deniedWithToken[numericIndex] = 403
        responses[numericIndex] = releaseManifest(githubPage)
        responses["$githubReleases/tags/v3"] = githubBody
        responses["$githubReleases?per_page=20&page=1"] = "[$githubBody]"
        val bundle = source(temporary.newFolder(), sourceEndpoint = numericIndex)
        val latest = bundle.fetchLatestChangelog().asset
        assertEquals("Full release notes", latest.description)
        assertEquals("", latest.gitLabNotesGeneration)
        assertNull(bundle.gitLabReleaseRecord(latest))
        val row = bundle.fetchHistoricalChangelogEntries(1).single()
        assertEquals(true, row.gitLabNotesPublic)
        assertEquals(githubPage, row.pageUrl)
        assertEquals(listOf(true, false, false, false), sent.toList())
    }

    @Test fun signedManifestDoesNotProvePublicAccess() = checkSignedNotes(null)

    @Test fun signedRetryDoesNotProvePublicAccess() = checkSignedNotes(403)

    private fun checkSignedNotes(denial: Int?) = runBlocking {
        val signed = "$numericIndex&signature=fixture"
        if (denial != null) {
            token = GitLabBundleToken("https://git.example.org", "fixture")
            deniedWithToken[signed] = denial
        }
        val sent = ConcurrentLinkedQueue<Boolean>()
        beforeResponse = { sent += it.header("Authorization") != null }
        val base = source(temporary.newFolder(), sourceEndpoint = signed)
        responses[signed] = releaseManifest(githubPage).dropLast(1) + """, "gitlab_notes_generation":""}"""
        val regular = base.fetchLatestReleaseInfo(refresh = true)
        responses[signed] = index().replace("Test", "Restricted")
        val indexed = base.fetchLatestReleaseInfo(refresh = true)
        val selected = base.fetchAvailableVersions().last()
        val expected = if (denial == null) listOf(false) else listOf(true, false)
        assertEquals(expected + expected + expected, sent.toList())
        assertEquals("Summary", regular.description)
        assertEquals("Restricted", selected.description)
        for (asset in listOf(regular, indexed, selected)) {
            assertNull(asset.gitLabNotesGeneration)
            val row = PatchBundleChangelogEntry.fromAsset(asset)
            assertNotEquals(true, row.gitLabNotesPublic)
            val saved = PatchBundleSnapshot(signed, "Source", useSpecificVersion = true, selectedVersion = asset,
                changelogHistory = listOf(row)).withoutSignedGitLabLinks()
            assertTrue(saved.changelogHistory.isEmpty())
            assertTrue(requireNotNull(saved.selectedVersion).description.isEmpty())
            assertFalse(Json.encodeToString(saved).contains("signature="))
        }
        token = GitLabBundleToken("https://git.example.org", "replacement")
        val pinned = base.withRepositorySettings(base.repositorySettings.withVersionSelection(true, selected))
        assertTrue(pinned.fetchLatestChangelog().asset.description.isEmpty())
    }

    @Test fun privateOrUnsafePagesNeverTriggerGitHubDiscovery() = runBlocking {
        suspend fun checkLocalOnly(index: String, page: String) {
            requests.clear()
            responses[index] = releaseManifest(page)
            val bundle = source(temporary.newFolder(), sourceEndpoint = index)
            val latest = bundle.fetchLatestChangelog()
            assertEquals("Summary", latest.asset.description)
            assertNull(latest.asset.pageUrl)
            assertFalse(latest.hasReleaseBody)
            assertTrue(bundle.fetchHistoricalChangelogEntries(2).isEmpty())
            assertEquals(listOf(index), requests.toList())
        }
        for (page in listOf("$githubPage?signature=fixture", "$githubPage#fragment",
            githubPage.replace("https://", "https://user@"), githubPage.replace("https://", "https://@"),
            githubPage.replace("https://", "http://"), githubPage.replace("github.com", "github.com:8443"),
            githubPage.replace("github.com", "github.com.example.org"), githubPage.replace("v3", "v4"),
            githubPage.replace("/releases/tag/", "/issues/"), githubPage.replace("upstream", "a%2Fb"))) {
            checkLocalOnly(publicIndex, page)
        }
        checkLocalOnly("$numericIndex&signature=temporary", githubPage)
        token = GitLabBundleToken("https://git.example.org", "fixture")
        checkLocalOnly(numericIndex, githubPage)
    }

    @Test fun emptyVersionPickerKeepsInstalledPage() = runBlocking {
        val page = "https://git.example.org/team/repo/-/releases/v3"
        responses[numericIndex] = releaseManifest(page)
        download = patchJar()
        val directory = temporary.newFolder()
        val bundle = source(directory, sourceEndpoint = numericIndex, installedVersionSignature = "v3")
        try {
            val asset = requireNotNull(bundle.downloadLatest().changelogAsset)
            assertEquals(page, bundle.installedGitLabReleasePage("v3"))
            val empty = bundle.withRepositorySettings(bundle.repositorySettings.withVersionSelection(true))
            requests.clear()
            assertNull(empty.selectedVersion)
            assertEquals(page, empty.installedGitLabReleasePage("v3"))
            assertNull(empty.installedGitLabReleasePage("v4"))
            val mismatched = empty.withRepositorySettings(empty.repositorySettings.withVersionSelection(true,
                asset.copy(version = "v4")))
            assertNull(mismatched.installedGitLabReleasePage("v3"))
            empty.installedGitLabReleaseFile.writeText("456\n$page")
            assertNull(empty.installedGitLabReleasePage("v3"))
            assertTrue(requests.isEmpty())
        } finally { bundle.patchesJarFile.setWritable(true) }
    }

    @Test fun equivalentReleasePageOriginsSurviveInstallation() = runBlocking {
        val origin = "https://git.example.org"
        val page = "$origin/team/patches/-/releases/v3"
        download = patchJar()
        for ((endpoint, link) in listOf(
            numericIndex to page.replace(origin, "$origin:443"),
            numericIndex.replace(origin, "$origin:443") to page
        )) {
            responses[numericIndex] = releaseManifest(link)
            val directory = temporary.newFolder()
            fun stable() = source(directory, sourceEndpoint = endpoint, installedVersionSignature = "v3")
            val bundle = stable()
            try {
                val asset = requireNotNull(bundle.downloadLatest().changelogAsset)
                assertEquals(link, PatchBundleChangelogEntry.fromAsset(asset).pageUrl)
                assertEquals(listOf("123", link), bundle.installedGitLabReleaseFile.readLines())
                assertEquals(link, stable().installedGitLabReleasePage("v3"))
                assertNull(stable().installedGitLabReleasePage("v4"))
                val project = RepositoryReleaseSource.GitLab("123", origin)
                for (invalid in listOf("https://@git.example.org", "https://user@git.example.org",
                    "https://git.example.org:8443", "http://git.example.org:443", "https://git.example.org.invalid")) {
                    assertNull(project.checkedReleasePage(page.replace(origin, invalid), "v3"))
                }
            } finally {
                bundle.patchesJarFile.setWritable(true)
            }
        }
    }

    @Test fun numericGitLabStableManifestKeepsOnlyTheInstalledTagsUnsignedPage() = runBlocking {
        val origin = "https://git.example.org:8443"
        val project = "$origin/api/v4/projects/123"
        val endpoint = "$project/repository/files/patches.json/raw?ref=main"
        val artifact = "$project/releases/v3/downloads/patches.rvp?signature=fixture"
        val page = "$origin/team/patches/-/releases/v3"
        val directory = temporary.newFolder()
        fun stable() = source(directory, sourceEndpoint = endpoint, installedVersionSignature = "v3")
        fun manifest(link: String) = """{"download_url":"$artifact","page_url":"$link",
            "created_at":"2026-10-04T00:00:00","description":"Stable","version":"v3"}"""
        responses[endpoint] = manifest("$page?signature=fixture#view")
        val bundle = stable()
        assertFalse(bundle.useLatest || bundle.usePrereleases || bundle.useSpecificVersion)
        download = patchJar()
        val transfers = ConcurrentLinkedQueue<String>()
        beforeResponse = { request ->
            if (request.method == "GET" && request.header("Range") == null) transfers += request.url.toString()
        }
        val result = bundle.downloadLatest()
        beforeResponse = null
        assertEquals("v3", result.versionSignature)
        // The downloader can also probe the artifact with HEAD and a one-byte range request.
        assertEquals(listOf(endpoint, artifact), transfers.toList())
        assertTrue(requests.all { it == endpoint || it == artifact })
        val asset = requireNotNull(result.changelogAsset)
        assertEquals(artifact, asset.downloadUrl)
        assertEquals(page, asset.pageUrl)
        val history = PatchBundleChangelogEntry.fromAsset(asset)
        assertEquals(page, history.pageUrl)
        val old = history.copy(pageUrl = "$page?signature=old#view")
        val snapshot = PatchBundleSnapshot(endpoint, "Test", changelogHistory = listOf(history, old))
        val exported = snapshot.withoutSignedGitLabLinks()
        assertEquals(listOf(history, history), exported.changelogHistory)
        val backup = Json.encodeToString(PatchBundleExportFile(listOf(exported)))
        assertFalse(backup.contains("signature="))
        assertFalse(backup.contains("#view"))
        val reloaded = stable()
        assertEquals(listOf("123", page), reloaded.installedGitLabReleaseFile.readLines())
        assertEquals(page, reloaded.installedGitLabReleasePage("v3"))
        assertNull(reloaded.installedGitLabReleasePage("v4"))
        for (invalid in listOf(page.replace(":8443", ":9443"), page.replace("v3", "v4"))) {
            responses[endpoint] = manifest("$invalid?signature=fixture")
            // Windows cannot replace a read-only target in the temporary test directory.
            reloaded.patchesJarFile.setWritable(true)
            assertNull(requireNotNull(stable().downloadLatest().changelogAsset).pageUrl)
            assertFalse(reloaded.installedGitLabReleaseFile.exists())
            assertNull(reloaded.installedGitLabReleasePage("v3"))
        }
        reloaded.patchesJarFile.setWritable(true)
        Unit
    }

    @Test fun numericGitLabTrackingPublishesOnlyTheInstalledProjectsUnsignedPage() = runBlocking {
        val origin = "https://git.example.org:8443"
        val project = "$origin/api/v4/projects/123"
        val endpoint = "$project/repository/files/patches.json/raw?ref=main"
        val api = "$project/releases?per_page=50"
        responses[endpoint] = "{}"
        for (prerelease in listOf(false, true)) {
            val tag = if (prerelease) "v3-dev" else "v3"
            val page = "$origin/team/subgroup/patches/-/releases/$tag"
            fun response(self: String) = """[{"tag_name":"$tag","released_at":"2026-10-05T00:00:00Z",
                "_links":{"self":"$self"},"assets":{"links":[{"name":"patches.rvp",
                "url":"$project/releases/$tag/downloads/patches.rvp?signature=fixture"}]}}]"""
            responses[api] = response("$page?signature=fixture#view")
            val directory = temporary.newFolder()
            fun tracked(url: String = endpoint) = source(directory, usePrereleases = prerelease,
                useLatest = !prerelease, sourceEndpoint = url, installedVersionSignature = tag)
            val bundle = tracked()
            val asset = bundle.fetchLatestReleaseInfo()
            assertEquals(page, asset.pageUrl)
            assertNull(releasePageFromArtifact(asset.downloadUrl))
            assertFalse(bundle.installedGitLabReleaseFile.exists())
            download = byteArrayOf(1)
            failure { bundle.downloadLatest() }
            assertFalse(bundle.installedGitLabReleaseFile.exists())
            download = patchJar()
            try {
                assertEquals(tag, bundle.downloadLatest().versionSignature)
                val reloaded = tracked()
                val beforeLookup = requests.size
                assertEquals(listOf("123", page), reloaded.installedGitLabReleaseFile.readLines())
                assertEquals(page, reloaded.installedGitLabReleasePage(reloaded.installedVersionSignature))
                assertNull(reloaded.installedGitLabReleasePage("$tag+other"))
                assertNull(tracked(endpoint.replace("/123/", "/456/")).installedGitLabReleasePage(tag))
                assertNull(tracked(endpoint.replace(":8443", ":9443")).installedGitLabReleasePage(tag))
                val invalidPin = reloaded.withRepositorySettings(reloaded.repositorySettings.withVersionSelection(
                    true, asset.copy(pageUrl = "$origin/team/patches/-/releases/other")))
                assertNull(invalidPin.installedGitLabReleasePage(tag))
                assertEquals(beforeLookup, requests.size)

                responses[api] = response("$origin/team/patches/-/releases/other")
                val replacement = tracked()
                assertNull(replacement.fetchLatestReleaseInfo().pageUrl)
                assertEquals(page, reloaded.installedGitLabReleasePage(tag))
                download = byteArrayOf(1)
                failure { replacement.downloadLatest() }
                assertEquals(page, reloaded.installedGitLabReleasePage(tag))
                download = patchJar()
                bundle.patchesJarFile.setWritable(true)
                replacement.downloadLatest()
                assertFalse(reloaded.installedGitLabReleaseFile.exists())
                assertNull(reloaded.installedGitLabReleasePage(tag))
            } finally {
                bundle.patchesJarFile.setWritable(true)
            }
        }
    }

    @Test fun selfHostedGitLabUsesItsOwnApiAndRelativeAssetLinks() = runBlocking {
        val endpoint = "https://git.example.org:8443/group/subgroup/patches"
        val api = "https://git.example.org:8443/api/v4/projects/group%2Fsubgroup%2Fpatches/releases?per_page=50"
        responses[api] = """[{"tag_name":"v1","released_at":"2026-10-05T00:00:00Z",
            "assets":{"links":[{"name":"patches.reseam",
            "url":"/group/subgroup/patches/-/releases/v1/downloads/patches.reseam"}]}}]"""
        val release = source(temporary.newFolder(), sourceEndpoint = endpoint).fetchLatestReleaseInfo()
        assertEquals("https://git.example.org:8443/group/subgroup/patches/-/releases/v1/downloads/patches.reseam",
            release.downloadUrl)
        assertEquals("https://git.example.org:8443/group/subgroup/patches/-/releases/v1", release.pageUrl)
        assertEquals(listOf(api), requests.toList())
    }

    @Test fun gitLabVersionPickerHandlesShortAndRepeatedPages() = runBlocking {
        val repository = "https://git.example/team/subgroup/patches"
        val api = "https://git.example/api/v4/projects/team%2Fsubgroup%2Fpatches/releases?per_page=100&page="
        fun page(tag: String) = """[{"tag_name":"$tag","released_at":"2026-10-05T00:00:00Z",
            "assets":{"links":[{"name":"patches.reseam","url":"/files/$tag.reseam"}]}}]"""
        responses[repository] = "{}"
        responses[api + 1] = page("v2")
        responses[api + 2] = page("v1")
        responses[api + 3] = page("v1")
        val versions = source(temporary.newFolder(), sourceEndpoint = repository).fetchAvailableVersions()
        assertEquals(listOf("v2", "v1"), versions.map { it.version })
        assertEquals(listOf(api + 1, api + 2, api + 3), requests.filter { it.startsWith(api) })
    }

    @Test fun gitLabChannelSearchSkipsOtherChannelsAcrossPages() = runBlocking {
        val repository = "https://git.example/team/subgroup/patches"
        val api = "https://git.example/api/v4/projects/team%2Fsubgroup%2Fpatches/releases?per_page=50"
        fun page(tag: String) = """[{"tag_name":"$tag","released_at":"2026-10-05T00:00:00Z",
            "assets":{"links":[{"name":"patches.rvp","url":"/files/$tag.rvp"}]}}]"""
        val stable = "v1.0.0+build-7"
        val preview = "v2.0.0-rc.1"
        responses[api] = page(preview)
        responses["$api&page=2"] = page(stable)
        assertEquals(stable, source(temporary.newFolder(), sourceEndpoint = repository).fetchLatestReleaseInfo().version)
        assertEquals(preview, source(temporary.newFolder(), sourceEndpoint = repository, useLatest = true)
            .fetchLatestReleaseInfo().version)
        responses[api] = page(stable)
        responses["$api&page=2"] = page(preview)
        assertEquals(preview, source(temporary.newFolder(), true, repository).fetchLatestReleaseInfo().version)
        assertEquals(listOf(api, "$api&page=2", api, api, "$api&page=2"), requests.toList())
    }

    @Test fun releaseLookupDoesNotReplaceAManifestBundleWithAnotherEngine() = runBlocking {
        val url = "https://git.example/team/patches/raw/branch/main/patches.json"
        val api = "https://git.example/api/v1/repos/team/patches/releases?limit=50"
        responses[url] = """{"download_url":"https://git.example/payload.rvp",
            "created_at":"2026-10-04T00:00:00","description":"Stable","version":"v1"}"""
        fun page(tag: String, ext: String) = """[{"tag_name":"$tag","published_at":"2026-10-05T00:00:00Z",
            "assets":[{"name":"patches.$ext","browser_download_url":"https://git.example/$tag.$ext"}]}]"""
        responses[api] = page("v3", "mpp")
        responses["$api&page=2"] = page("v2", "rvp")
        val source = source(temporary.newFolder(), sourceEndpoint = url)
        assertEquals("https://git.example/v2.rvp", source.fetchLatestReleaseInfo().downloadUrl)
        assertEquals(listOf(url, api, "$api&page=2"), requests.toList())
    }

    @Test fun gitLabFilesApiKeepsTheManifestFormatInMixedReleasesAndHistory() = runBlocking {
        val project = "https://gitlab.com/api/v4/projects/123"
        val files = "$project/repository/files/dir%2Fpatches"
        val url = "$files.json/raw?ref=main"
        val link = "/api/v4/projects/team%2Fpatches/repository/files/dist%2Fbundle%2ERVP/raw?ref=v2&lfs=true"
        responses[url] = """{"download_url":"$files.rvp/raw?ref=main","created_at":"2026-10-04T00:00:00",
            "description":"Stable","version":"v1"}"""
        val page = """[{"tag_name":"v2","released_at":"2026-10-05T00:00:00Z","assets":{"links":[
            {"name":"patches.mpp","url":"/patches.mpp"},
            {"name":"Other","url":"/other/patches.rvp/raw?ref=main"},
            {"name":"Bundle","url":"$link"}]}}]"""
        responses["$project/releases?per_page=50"] = page
        responses["$project/releases?per_page=100&page=1"] = page
        responses["$project/releases?per_page=100&page=2"] = "[]"
        val bundle = source(temporary.newFolder(), sourceEndpoint = url, useLatest = true)
        assertEquals("https://gitlab.com$link", bundle.fetchLatestReleaseInfo().downloadUrl)
        assertEquals("https://gitlab.com$link", bundle.fetchAvailableVersions().single().downloadUrl)
    }

    @Test fun githubCompatibleAssetsMatchFilesApiManifestByDownloadUrlWhenNameIsGeneric() = runBlocking {
        val url = "https://git.example/team/patches/raw/branch/main/patches.json"
        val api = "https://git.example/api/v1/repos/team/patches/releases?limit=50"
        val files = "https://git.example:8443/api/v4/projects/team%2Fpatches/repository/files"
        val download = "https://git.example/patches%2Empp?ref=v2#bundle"
        responses[url] = """{"download_url":"$files/dir%2Fpatches%2EMPP/raw?ref=main",
            "created_at":"2026-10-04T00:00:00","description":"Stable","version":"v1"}"""
        responses[api] = """[{"tag_name":"v2","published_at":"2026-10-05T00:00:00Z","assets":[
            {"name":"patches.rvp","browser_download_url":"https://git.example/patches.rvp"},
            {"name":"Bundle","browser_download_url":"$download"}]}]"""
        val bundle = source(temporary.newFolder(), sourceEndpoint = url)
        assertEquals(download, bundle.fetchLatestReleaseInfo().downloadUrl)
    }

    @Test fun gitLabHistoryAndUpdatesRespectTheManifestFormat() = runBlocking {
        val url = "https://git.example/team/subgroup/patches/-/raw/main/patches.json"
        val api = "https://git.example/api/v4/projects/team%2Fsubgroup%2Fpatches/releases?per_page="
        val fallback = "https://git.example/payload.rvp"
        responses[url] = """{"download_url":"$fallback","created_at":"2026-10-04T00:00:00",
            "description":"Stable","version":"v1"}"""
        fun page(tag: String, ext: String) = """[{"tag_name":"$tag","released_at":"2026-10-05T00:00:00Z",
            "assets":{"links":[{"name":"Bundle","url":"/files/$tag.$ext"}]}}]"""
        responses[api + "50"] = page("v3", "mpp")
        responses[api + "50&page=2"] = "[]"
        responses[api + "100&page=1"] = page("v3", "mpp")
        responses[api + "100&page=2"] = page("v2-dev", "rvp")
        responses[api + "100&page=3"] = "[]"
        val bundle = source(temporary.newFolder(), sourceEndpoint = url)
        assertEquals(fallback, bundle.fetchLatestReleaseInfo().downloadUrl)
        assertEquals(listOf("v2-dev"), bundle.fetchAvailableVersions().map { it.version })
        responses[api + "50&page=2"] = page("release-main", "rvp")
        assertEquals("release-main", bundle.fetchLatestReleaseInfo(refresh = true).version)
    }

    private suspend fun checkAssetList(gitLab: Boolean, fields: String, complete: Boolean) {
        val repository = if (gitLab) "https://git.example/team/subgroup/patches" else "https://git.example/team/patches"
        val api = if (gitLab) "https://git.example/api/v4/projects/team%2Fsubgroup%2Fpatches/releases?per_page=50"
            else "https://git.example/api/v1/repos/team/patches/releases?limit=50"
        responses[api] = if (gitLab) gitLabPage("v2", "notes") else
            """[{"tag_name":"v2","published_at":"2026-10-05T00:00:00Z","assets":[
                {"name":"bundle.rvp","browser_download_url":"https://git.example/files/bundle.rvp"}]}]"""
        val bundle = source(temporary.newFolder(), sourceEndpoint = repository)
        assertEquals("v2", bundle.fetchAvailableUpdateInfo(refresh = true).version)
        responses[api] = """[{"tag_name":"v2","created_at":"2026-10-05T00:00:00Z"$fields}]"""
        responses["$api&page=2"] = "[]"
        val error = failure { bundle.fetchAvailableUpdateInfo(refresh = true) }
        assertEquals("asset list completeness", complete, error is NoAvailableBundleException)
        if (complete) {
            assertEquals(listOf(api, api, "$api&page=2"), requests.toList())
        } else {
            assertEquals("v2", bundle.fetchLatestReleaseInfo().version)
            assertEquals(listOf(api, api), requests.toList())
        }
    }

    @Test fun forgejoMissingAssetsCannotRetireRelease() = runBlocking { checkAssetList(false, "", false) }
    @Test fun gitLabMissingAssetsCannotRetireRelease() = runBlocking { checkAssetList(true, "", false) }
    @Test fun gitLabMissingLinksCannotRetireRelease() = runBlocking { checkAssetList(true, ""","assets":{}""", false) }
    @Test fun forgejoEmptyAssetsCanRetireRelease() = runBlocking { checkAssetList(false, ""","assets":[]""", true) }
    @Test fun gitLabEmptyLinksCanRetireRelease() = runBlocking { checkAssetList(true, ""","assets":{"links":[]}""", true) }

    private suspend fun invalidReseamField(fields: String) {
        manifest = index()
        val bundle = source(temporary.newFolder(), usePrereleases = true)
        assertEquals("2-dev", bundle.fetchAvailableUpdateInfo(refresh = true).version)
        manifest = """{"bundle":{"public_key":"$key"},"releases":[{$fields}]}"""
        val error = failure { bundle.fetchAvailableUpdateInfo(refresh = true) }
        assertFalse("malformed index retired preview", error is NoAvailableBundleException)
        assertEquals("2-dev", bundle.fetchLatestReleaseInfo().version)
        assertEquals(listOf(endpoint, endpoint), requests.toList())
    }

    @Test fun booleanReseamUrlCannotRetirePreview() = runBlocking {
        invalidReseamField(""""version":"1","download_url":false""")
    }

    @Test fun numericReseamVersionCannotRetirePreview() = runBlocking {
        invalidReseamField(""""version":1,"download_url":"stable.reseam"""")
    }

    @Test fun stringReseamFlagCannotRetirePreview() = runBlocking {
        invalidReseamField(""""version":"1","download_url":"stable.reseam","prerelease":"false"""")
    }

    @Test fun gitLabMissingReleaseTimeIsNotAWithdrawal() = runBlocking {
        val repository = "https://git.example/team/subgroup/patches"
        val api = "https://git.example/api/v4/projects/team%2Fsubgroup%2Fpatches/releases?per_page=50"
        responses[api] = gitLabPage("v2", "notes")
        val bundle = source(temporary.newFolder(), sourceEndpoint = repository)
        assertEquals("v2", bundle.fetchAvailableUpdateInfo(refresh = true).version)
        responses[api] = """[{"tag_name":"v2","assets":{"links":[{"name":"bundle.rvp","url":"/files/bundle.rvp"}]}}]"""
        responses["$api&page=2"] = "[]"
        val error = failure { bundle.fetchAvailableUpdateInfo(refresh = true) }
        assertFalse("undated GitLab release retired the alert", error is NoAvailableBundleException)
        val count = requests.size
        assertEquals("v2", bundle.fetchLatestReleaseInfo().version)
        assertEquals(count, requests.size)
    }

    @Test fun forgejoInvalidReleaseTimeIsNotAWithdrawal() = runBlocking {
        val repository = "https://git.example/team/patches"
        val api = "https://git.example/api/v1/repos/team/patches/releases?limit=50"
        responses[api] = """[{"tag_name":"v2","published_at":"invalid",
            "assets":[{"name":"bundle.rvp","browser_download_url":"https://git.example/files/bundle.rvp"}]}]"""
        responses["$api&page=2"] = "[]"
        val bundle = source(temporary.newFolder(), sourceEndpoint = repository)
        val error = failure { bundle.fetchAvailableUpdateInfo(refresh = true) }
        assertFalse("invalid Forgejo release retired the alert", error is NoAvailableBundleException)
        assertEquals(api, requests.first())
    }

    private fun stableOnly() = """{"bundle":{"public_key":"$key"},"releases":[{"version":"1","download_url":"stable.reseam"}]}"""

    private fun overlappingLookups(first: String, second: String, expected: String?) = runBlocking {
        val bundle = source(temporary.newFolder(), usePrereleases = true)
        val captured = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        manifest = first
        afterBody = {
            afterBody = null
            captured.complete(Unit)
            check(resume.await(15, TimeUnit.SECONDS))
        }
        val earlier = async { runCatching { bundle.fetchLatestReleaseInfo() } }
        try {
            withTimeout(10_000) { captured.await() }
            manifest = second
            val refresh = runCatching { bundle.fetchAvailableUpdateInfo(refresh = true) }
            when (second) {
                stableOnly() -> assertTrue(refresh.exceptionOrNull() is NoAvailableBundleException)
                "{}" -> assertTrue(refresh.isFailure && refresh.exceptionOrNull() !is NoAvailableBundleException)
                else -> assertEquals("3-dev", refresh.getOrThrow().version)
            }
        } finally {
            resume.countDown()
        }
        val old = earlier.await()
        if (first == stableOnly()) assertTrue(old.exceptionOrNull() is NoAvailableBundleException)
        else assertEquals("2-dev", old.getOrThrow().version)
        val next = runCatching { bundle.fetchLatestReleaseInfo() }
        if (expected == null) {
            assertTrue("late reply undid withdrawal", next.exceptionOrNull() is NoAvailableBundleException)
            assertEquals(3, requests.size)
        } else {
            assertEquals("late reply replaced cache", expected, next.getOrThrow().version)
            assertEquals(2, requests.size)
        }
    }

    @Test fun latePreviewCannotUndoWithdrawal() = overlappingLookups(index(), stableOnly(), null)
    @Test fun latePreviewCannotReplaceNewerPreview() = overlappingLookups(index(), index().replace("2-dev", "3-dev"), "3-dev")
    @Test fun lateWithdrawalKeepsNewerPreview() = overlappingLookups(stableOnly(), index().replace("2-dev", "3-dev"), "3-dev")
    @Test fun inconclusiveRefreshAllowsEarlierPreview() = overlappingLookups(index(), "{}", "2-dev")

    @Test fun reseamEmptyPreviewChannelRetiresCachedRelease() = runBlocking {
        manifest = index()
        val bundle = source(temporary.newFolder(), usePrereleases = true)
        assertEquals("2-dev", bundle.fetchAvailableUpdateInfo(refresh = true).version)
        manifest = """{"bundle":{"public_key":"$key"},"releases":[{"version":"1","download_url":"stable.reseam"}]}"""
        val error = failure { bundle.fetchAvailableUpdateInfo(refresh = true) }
        assertTrue("valid Reseam withdrawal was inconclusive", error is NoAvailableBundleException)
        assertTrue(failure { bundle.fetchLatestReleaseInfo() } is NoAvailableBundleException)
        assertEquals(listOf(endpoint, endpoint, endpoint), requests.toList())
    }

    @Test fun malformedReseamOrChangedPublisherCannotRetireAPreview() = runBlocking {
        manifest = index()
        val bundle = source(temporary.newFolder(), usePrereleases = true)
        assertEquals("2-dev", bundle.fetchAvailableUpdateInfo(refresh = true).version)
        val stable = """{"bundle":{"public_key":"$key"},"releases":[{"version":"1","download_url":"stable.reseam"}]}"""
        for (invalid in listOf(stable.replace(key, "cd".repeat(32)), stable.replace("download_url", "missing"),
            stable.replace("[{", "[null,{"), stable.replace("[{", "[{\"prerelease\":\"unknown\","))) {
            manifest = invalid
            assertFalse(failure { bundle.fetchAvailableUpdateInfo(refresh = true) } is NoAvailableBundleException)
            assertEquals("2-dev", bundle.fetchLatestReleaseInfo().version)
        }
        assertEquals(5, requests.size)
    }

    @Test fun gitLabFindsABundleAfterAnUpcomingRelease() = runBlocking {
        val repository = "https://git.example/team/subgroup/patches"
        val api = "https://git.example/api/v4/projects/team%2Fsubgroup%2Fpatches/releases?per_page=50"
        responses[api] = """[{"tag_name":"v2","upcoming_release":true}]"""
        responses["$api&page=2"] = """[{"tag_name":"v1","released_at":"2026-10-05T00:00:00Z",
            "assets":{"links":[{"name":"patches.reseam","url":"/files/v1.reseam"}]}}]"""
        assertEquals("v1", source(temporary.newFolder(), sourceEndpoint = repository).fetchLatestReleaseInfo().version)
        assertEquals(listOf(api, "$api&page=2"), requests.toList())
    }

    @Test fun forgejoFindsStableBundleAfterAPrereleaseOnlyPage() = runBlocking {
        val repository = "https://git.example/team/patches"
        val api = "https://git.example/api/v1/repos/team/patches/releases?limit=50"
        responses[api] = """[{"tag_name":"v2-dev","prerelease":true,"published_at":"2026-10-05T00:00:00Z"}]"""
        responses["$api&page=2"] = releases()
        assertEquals("v1", source(temporary.newFolder(), sourceEndpoint = repository).fetchLatestReleaseInfo().version)
        assertEquals(listOf(api, "$api&page=2"), requests.toList())
    }

    @Test fun forgejoStopsWhenServerRepeatsAnUnusablePage() = runBlocking {
        val repository = "https://git.example/team/patches"
        val api = "https://git.example/api/v1/repos/team/patches/releases?limit=50"
        val page = """[{"tag_name":"v2-dev","prerelease":true,"published_at":"2026-10-05T00:00:00Z"}]"""
        responses[api] = page
        responses["$api&page=2"] = page
        assertTrue(failure { source(temporary.newFolder(), sourceEndpoint = repository).fetchLatestReleaseInfo() } is NoSuchElementException)
        assertEquals(listOf(api, "$api&page=2"), requests.toList())
    }

    @Test fun installedReseamRepositorySkipsOtherEnginesButFreshImportsAcceptThem() = runBlocking {
        val repository = "https://git.example/team/patches"
        val api = "https://git.example/api/v1/repos/team/patches/releases?limit=50"
        responses[api] = """[{"tag_name":"v3","published_at":"2026-10-05T00:00:00Z",
            "assets":[{"name":"patches.mpp","browser_download_url":"https://git.example/v3.mpp"}]}]"""
        responses["$api&page=2"] = releases()
        val directory = installedReseamDirectory()
        assertEquals("v1", source(directory, sourceEndpoint = repository).fetchLatestReleaseInfo().version)
        assertEquals("v3", source(temporary.newFolder(), sourceEndpoint = repository).fetchLatestReleaseInfo().version)
    }

    @Test fun changedRepositoryCanReplaceAnUnpinnedReseamArchiveWithRvp() = runBlocking {
        val repository = "https://git.example/team/replacement"
        val api = "https://git.example/api/v1/repos/team/replacement/releases?limit=50"
        val asset = "https://git.example/v3.rvp"
        val page = """[{"tag_name":"v3","published_at":"2026-10-05T00:00:00Z",
            "assets":[{"name":"patches.rvp","browser_download_url":"$asset"}]}]"""
        responses[repository] = "{}"
        responses[api] = page
        responses["$api&page=1"] = page
        responses["$api&page=2"] = "[]"
        val directory = installedReseamDirectory()
        val edited = source(directory, sourceEndpoint = repository)
            .also { it.rememberInstalledRepository("https://git.example/team/original") }
        edited.resetTrustedSigner()
        val reloaded = source(directory, sourceEndpoint = repository)
        val selection = reloaded.copy(autoUpdate = true).withReleaseChannel(RepositoryBundleReleaseChannel.RELEASE)
            .withRepositorySettings(reloaded.repositorySettings)
        assertEquals(asset, selection.fetchAvailableVersions().single().downloadUrl)
        download = patchJar()
        try {
            assertEquals("v3", reloaded.downloadLatest().versionSignature)
            assertArrayEquals(download, edited.patchesJarFile.readBytes())
            assertFalse(directory.resolve("installed-repository.sha256").exists())
        } finally {
            edited.patchesJarFile.setWritable(true)
        }
    }

    @Test fun configuredEncodedRootOpensTheGitLabReleasePage() = runBlocking {
        val origin = "https://git.example.org:8443"
        token = GitLabBundleToken(origin, "fixture")
        val root = "$origin/team/rev%2Epatches"
        val project = source(temporary.newFolder(), sourceEndpoint = root).configuredReleaseSource() as RepositoryReleaseSource.GitLab
        val repository = requireNotNull(bundleRepositoryUrl(root))
        assertEquals("$root/-/releases", repositoryReleasePage(repository, gitLabSource = project))
        assertEquals("$root/-/releases/v%2F1", repositoryReleasePage(repository, "v/1", project))
        assertEquals("$root/releases", repositoryReleasePage(repository, gitLabSource = project.copy(origin = "https://git.example.org")))
        assertEquals("$root/releases", repositoryReleasePage(repository, gitLabSource = project.copy(repositoryPath = "team/other")))
        assertEquals("$root/releases", repositoryReleasePage(repository))
    }

    @Test fun configuredGitLabRootUsesOneProjectForReleaseLookupAndPinRenewal() = runBlocking {
        val origin = "https://git.example.org:8443"
        token = GitLabBundleToken(origin, "fixture")
        for (path in listOf("team/rev%2Epatches", "team/sub/rev%2Epatches")) {
            val root = "$origin/$path"
            val canonical = path.replace("%2E", ".")
            val api = "$origin/api/v4/projects/${canonical.replace("/", "%2F")}/releases?per_page=50"
            val file = "$origin/$canonical/-/releases/v3/downloads/patches.rvp"
            fun release(signature: String) = """[{"tag_name":"v3","released_at":"2026-10-05T00:00:00Z",
                "assets":{"links":[{"name":"patches.rvp","url":"$file?signature=$signature"}]}}]"""
            val base = source(temporary.newFolder(), sourceEndpoint = root)
            assertEquals(RepositoryReleaseSource.GitLab(canonical, origin), base.configuredReleaseSource())
            assertEquals(root, customGitRepositoryUrl(root))
            responses[api] = release("old")
            requests.clear()
            val asset = base.fetchLatestReleaseInfo(refresh = true)
            assertEquals(listOf(api), requests.toList())
            val saved = PatchBundleSnapshot(root, "Test", useSpecificVersion = true, selectedVersion = asset)
                .withoutSignedGitLabLinks()
            assertEquals("", saved.selectedVersion?.downloadUrl)
            token = null
            val restored = source(temporary.newFolder(), sourceEndpoint = root)
                .withRepositorySettings(saved.restoredReleaseSettings(RepositoryBundleSettings()))
            responses[api] = release("renewed")
            assertEquals("$file?signature=renewed", restored.fetchLatestReleaseInfo(refresh = true).downloadUrl)
            assertEquals(listOf(api, api), requests.toList())
            token = GitLabBundleToken(origin, "fixture")
        }
        for (separator in listOf("%2F", "%5C")) {
            val invalid = source(temporary.newFolder(), sourceEndpoint = "$origin/team/rev${separator}patches")
            assertNull(invalid.configuredReleaseSource())
        }
    }

    @Test fun equivalentGitLabRootEditsKeepTheInstalledRepository() = runBlocking {
        val origin = "https://git.example"
        token = GitLabBundleToken(origin, "fixture")
        val literal = "$origin/team/rev.patches"
        val encoded = literal.replace("rev.", "rev%2E")
        for ((before, after) in listOf(encoded to literal, literal to encoded)) {
            val directory = installedReseamDirectory()
            val edited = source(directory, sourceEndpoint = after)
            edited.rememberInstalledRepository(before)
            assertFalse(directory.resolve("installed-repository.sha256").exists())
            edited.rememberInstalledRepository("$origin/other/rev.patches")
            assertTrue(directory.resolve("installed-repository.sha256").isFile)
        }
    }

    @Test fun encodedGitLabProjectEditDoesNotAllowAFormatChange() = runBlocking {
        val literal = "https://git.example/team/rev.patches/-/raw/main/patches.json"
        val encoded = literal.replace("rev.", "rev%2E")
        for ((before, after) in listOf(encoded to literal, literal to encoded)) {
            val directory = installedReseamDirectory()
            val edited = source(directory, sourceEndpoint = after)
            edited.rememberInstalledRepository(before)
            assertFalse(directory.resolve("installed-repository.sha256").exists())
            assertEquals(after, edited.endpoint)
            assertEquals(RepositoryReleaseSource.GitLab("team/rev.patches", "https://git.example"),
                edited.configuredReleaseSource())
            edited.rememberInstalledRepository(literal.replace("team/", "other/"))
            assertTrue(directory.resolve("installed-repository.sha256").isFile)
        }
    }

    @Test fun sameRepositoryAliasesAndPinnedEndpointChangesStillRequireReseam() = runBlocking {
        val repository = "https://git.example/team/patches"
        val api = "https://git.example/api/v1/repos/team/patches/releases?limit=50"
        responses[api] = """[{"tag_name":"v3","published_at":"2026-10-05T00:00:00Z",
            "assets":[{"name":"patches.rvp","browser_download_url":"https://git.example/v3.rvp"}]}]"""
        responses["$api&page=2"] = releases()
        val directory = installedReseamDirectory()
        val alias = source(directory, sourceEndpoint = repository)
            .also { it.rememberInstalledRepository("$repository/raw/branch/main/patches.json") }
        assertEquals("v1", alias.fetchLatestReleaseInfo().version)
        source(directory, sourceEndpoint = "https://git.example/team/other").rememberInstalledRepository(repository)
        val reverted = source(directory, sourceEndpoint = repository)
        reverted.rememberInstalledRepository("https://git.example/team/other")
        assertEquals("v1", reverted.fetchLatestReleaseInfo().version)
        directory.resolve("reseam-signer").writeText(key)
        val pinned = source(directory, sourceEndpoint = repository)
            .also { it.rememberInstalledRepository("https://git.example/team/original") }
        pinned.resetTrustedSigner()
        assertEquals("v1", pinned.fetchLatestReleaseInfo().version)
        assertEquals(key, directory.resolve("reseam-signer").readText())
    }

    @Test fun forgejoWithoutMatchingAssetsFailsBeforeDownload() = runBlocking {
        val repository = "https://git.reseam.app/reseam/patches"
        responses["https://git.reseam.app/api/v1/repos/reseam/patches/releases?limit=50"] = "[]"
        assertTrue(failure { source(temporary.newFolder(), sourceEndpoint = repository).downloadLatest() }
            is NoSuchElementException)
        assertEquals(1, requests.size)
    }

    private fun installedReseamDirectory() = temporary.newFolder().also { directory ->
        JarOutputStream(directory.resolve("patches.jar").outputStream()).use { archive ->
            archive.putNextEntry(JarEntry("mimetype"))
            archive.write(app.universal.patch.manager.patcher.patch.ReseamBundleFormat.MIME_TYPE.toByteArray())
            archive.closeEntry()
        }
    }

    private fun patchJar() = ByteArrayOutputStream().also { buffer ->
        val attributes = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes.putValue("Version", "3")
        }
        JarOutputStream(buffer, attributes).use { jar ->
            jar.putNextEntry(JarEntry("classes.dex"))
            jar.write(byteArrayOf(1, 2, 3, 4))
            jar.closeEntry()
        }
    }.toByteArray()

    private fun releases() = """[
        {"tag_name":"v3-draft","draft":true,"published_at":"2026-10-05T03:00:00Z",
         "assets":[{"name":"patches.reseam","browser_download_url":"https://example.org/draft.reseam"}]},
        {"tag_name":"v2-dev","prerelease":true,"published_at":"2026-10-05T02:00:00Z",
         "assets":[{"name":"patches.reseam","browser_download_url":"https://example.org/dev.reseam"}]},
        {"tag_name":"v1","published_at":"2026-10-05T01:00:00Z",
         "assets":[{"name":"patches.json","browser_download_url":"https://example.org/patches.json"},
                   {"name":"patches.reseam",
                    "browser_download_url":"https://git.reseam.app/reseam/patches/releases/download/v1/patches.reseam"}]}
        ]"""

    private suspend fun failure(block: suspend () -> Unit): Throwable {
        try {
            block()
        } catch (error: Throwable) {
            return error
        }
        throw AssertionError("Expected operation to fail")
    }


    private suspend fun checkBlankAssetUrl(gitLab: Boolean) {
        val repository = if (gitLab) "https://git.example/team/subgroup/patches" else "https://git.example/team/patches"
        val api = if (gitLab) "https://git.example/api/v4/projects/team%2Fsubgroup%2Fpatches/releases?per_page=50"
            else "https://git.example/api/v1/repos/team/patches/releases?limit=50"
        responses[api] = if (gitLab) gitLabPage("v2", "notes") else
            """[{"tag_name":"v2","published_at":"2026-10-05T00:00:00Z","assets":[
                {"name":"bundle.rvp","browser_download_url":"https://git.example/files/bundle.rvp"}]}]"""
        val bundle = source(temporary.newFolder(), sourceEndpoint = repository)
        assertEquals("v2", bundle.fetchAvailableUpdateInfo(refresh = true).version)
        responses[api] = if (gitLab) """[{"tag_name":"v3","released_at":"2026-10-06T00:00:00Z",
            "assets":{"links":[{"name":"bundle.rvp","url":""}]}}]"""
            else """[{"tag_name":"v3","created_at":"2026-10-06T00:00:00Z","assets":[
                {"name":"bundle.rvp","browser_download_url":""}]}]"""
        responses["$api&page=2"] = "[]"
        val error = failure { bundle.fetchAvailableUpdateInfo(refresh = true) }
        assertFalse("blank asset URL retired cached release", error is NoAvailableBundleException)
        assertEquals("v2", bundle.fetchLatestReleaseInfo().version)
        assertEquals("https://git.example/files/bundle.rvp", bundle.fetchLatestReleaseInfo().downloadUrl)
    }

    @Test fun forgejoBlankAssetUrlCannotReplaceCachedRelease() = runBlocking { checkBlankAssetUrl(false) }
    @Test fun gitLabBlankAssetUrlCannotReplaceCachedRelease() = runBlocking { checkBlankAssetUrl(true) }

    private fun source(directory: File, usePrereleases: Boolean = false, sourceEndpoint: String = endpoint,
        useLatest: Boolean = false, installedVersionSignature: String? = null) = JsonPatchBundle(
        name = "Test", uid = nextUid.incrementAndGet(), displayName = null,
        createdAt = null, updatedAt = null, installedVersionSignature = installedVersionSignature, error = null,
        directory = directory, endpoint = sourceEndpoint, autoUpdate = false, searchUpdate = false,
        lastNotifiedVersion = null, enabled = true, usePrereleases = usePrereleases, useLatest = useLatest
    )

    private fun index() = """{"bundle":{"name":"Test","public_key":"$key"},"releases":[
        {"version":"2-dev","download_url":"dev.reseam","prerelease":true},
        {"version":"1","download_url":"stable.reseam"}]}"""

    companion object {
        private val nextUid = AtomicInteger(10000)
    }
}
