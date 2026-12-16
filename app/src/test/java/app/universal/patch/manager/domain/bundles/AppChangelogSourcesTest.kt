package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.data.room.bundles.Source
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AppChangelogSourcesTest {
    private val dir = Files.createTempDirectory("app-changelog").toFile()

    @AfterTest fun cleanup() {
        ExternalBundleMetadataStore.clear(dir)
        dir.deleteRecursively()
    }

    private fun remote(uid: Int, endpoint: String = "https://example.test/$uid") =
        JsonPatchBundle("Remote", uid, null, null, null, null, null, dir, endpoint, false, true, null, true)

    private fun bundle(uid: Int, endpoint: String?) =
        PatchProfilePayload.Bundle(uid, listOf("Patch"), emptyMap(), sourceEndpoint = endpoint)

    private fun pages(
        sources: List<RemotePatchBundle>,
        recorded: List<PatchProfilePayload.Bundle>,
        legacy: Map<Int, Boolean> = emptyMap(),
        pending: Set<Int> = emptySet(),
        updated: (RemotePatchBundle, PatchProfilePayload.Bundle) -> Boolean = { _, _ -> false },
    ) = appChangelogSources(sources, recorded, legacy, updated).changelogPages(pending).map { it.uid }

    @Test fun allUsedRemotesAreIncludedWithAppAndDownloadUpdatesFirst() {
        val sources = listOf(4, 2, 6, 3, 1).map { remote(it) }
        val recorded = listOf(bundle(1, "https://example.test/1"), bundle(2, "https://example.test/2"))
        val legacy = mapOf(4 to false, 6 to false, 7 to true)
        assertEquals(listOf(2, 1, 4, 6), pages(sources, recorded, legacy, setOf(2, 3)) { src, _ -> src.uid == 1 })
    }

    @Test fun remapsKnownEndpointWithoutBorrowingNotesFromAReusedUid() {
        val sources = listOf(remote(1), remote(9))
        val recorded = listOf(bundle(1, "https://example.test/9/"), bundle(1, "https://example.test/gone"))
        assertEquals(listOf(9), pages(sources, recorded, mapOf(1 to true, 9 to false)))
    }

    @Test fun aReusedLocalUidDoesNotShowAnotherBundlesNotesButLegacySelectionsStillWork() {
        val sources = listOf(remote(4))
        val legacy = mapOf(4 to false)
        assertEquals(emptyList(), pages(sources, listOf(bundle(4, null)), legacy, setOf(4)))
        assertEquals(emptyList(), pages(sources, listOf(bundle(4, "/")), legacy))
        assertEquals(listOf(4), pages(sources, emptyList(), legacy))
    }

    @Test fun reopeningAfterRemapUsesBothRecordedRemotesAndOrdersByResolvedRevision() {
        val one = "https://example.test/one"
        val two = "https://example.test/two"
        val saved = PatchProfilePayload(listOf(bundle(1, one), bundle(2, two), bundle(3, null)))
        // A local remap must not turn a recorded remote whose UID was reused into a local record.
        val remapped = saved.copy(bundles = listOf(bundle(1, null), bundle(2, two), bundle(5, null)))
        val reopened = remapped.retainRecordedRemoteOrigins(saved)
        assertEquals(listOf(bundle(1, one), bundle(2, two), bundle(5, null)), reopened.bundles)
        val sources = listOf(remote(2, one), remote(4, two))
        val result = pages(sources, reopened.bundles) { source, record ->
            assertEquals(record.sourceEndpoint, source.endpoint)
            source.uid == 4
        }
        assertEquals(listOf(4, 2), result)
    }

    @Test fun localOnlyAppHasNoChangelogAction() {
        assertEquals(emptyList(), pages(listOf(remote(4)), emptyList(), mapOf(1 to false), setOf(4)))
    }

    @Test fun officialAliasNeedsAnUnambiguousChannel() {
        val stable = remote(7, legacyOfficialBundleRegistryUrl(false))
        val dev = remote(9, legacyOfficialBundleRegistryUrl(true))
        for (alias in listOf("api", LEGACY_OFFICIAL_PATCHES_URL)) {
            val saved = listOf(bundle(7, alias))
            assertEquals(listOf(7), pages(listOf(stable), saved))
            assertEquals(emptyList(), pages(listOf(stable, dev), saved))
        }
        assertEquals(listOf(9), pages(listOf(stable, dev), listOf(bundle(7, dev.endpoint))))
    }

    private fun registry(prerelease: Boolean?) = Source.from(requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
        ExternalBundlesEndpoints.REGISTRY_HOST, "https://github.com/crimera/piko", prerelease
    ))).toString()

    @Test fun migratedDiscoveryUsesTheResolvedRevisionAndNeverCrossesChannels() {
        val old = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/crimera/piko/latest"
        val saved = bundle(10, old)
        val stable = remote(20, registry(false))
        val other = remote(30)
        val records = listOf(saved, bundle(30, other.endpoint), saved.copy(bundleUid = 11))
        val result = pages(listOf(other, remote(10), stable), records, mapOf(10 to true)) { source, record ->
            if (record.sourceEndpoint == old) assertEquals(20, source.uid)
            record.bundleUid == 10
        }
        assertEquals(listOf(20, 30), result)
        for (channel in listOf(true, null)) {
            assertEquals(emptyList(), pages(listOf(remote(10, registry(channel))), listOf(saved), mapOf(10 to true)))
        }
        assertEquals(emptyList(), pages(listOf(stable, remote(21, stable.endpoint)), listOf(saved)))
    }

    @Test fun numericDiscoveryRequiresTheVerifiedMigrationAtThisUidAndChannel() {
        val store = ExternalBundleMetadataStore
        val old = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/42"
        val saved = listOf(bundle(10, old))
        val target = registry(false)
        val metadata = ExternalBundleMetadata(bundleId = 42, version = "v1", downloadUrl = "https://example.test/piko.rvp",
            apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, sourceUrl = "https://github.com/crimera/piko", isPrerelease = false)
        fun source(uid: Int = 10, url: String = target) = ExternalGraphqlPatchBundle(
            "Remote", uid, null, null, null, null, null, dir, url, false, true, null, true, metadata)
        store.write(dir, metadata)
        assertEquals(emptyList(), pages(listOf(source()), saved, mapOf(10 to true)))
        store.writeMigration(dir, metadata, 10, old, target)
        store.write(dir, metadata.copy(bundleId = 101, version = "v2"))
        assertEquals(listOf(10), pages(listOf(source()), saved))
        assertEquals(emptyList(), pages(listOf(source(url = registry(true))), saved))
        assertEquals(emptyList(), pages(listOf(source(20)), listOf(bundle(20, old))))
        assertEquals(emptyList(), pages(listOf(source()), listOf(bundle(10, old.replace("42", "43")))))
        store.clear(dir)
        assertEquals(emptyList(), pages(listOf(source()), saved, mapOf(10 to true)))
    }
}
