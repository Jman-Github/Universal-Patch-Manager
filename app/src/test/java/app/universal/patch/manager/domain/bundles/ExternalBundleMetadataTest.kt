package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.dto.ExternalBundleSnapshot
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExternalBundleMetadataTest {
    private val snapshot = ExternalBundleSnapshot(
        apiHost = ExternalBundlesEndpoints.REGISTRY_HOST,
        sourceUrl = "https://github.com/crimera/piko",
        ownerName = "crimera", repoName = "piko", bundleId = 123,
        downloadUrl = "https://example.com/piko.rvp", version = "v1.2.3-dev.1",
        signatureDownloadUrl = "https://example.com/piko.rvp.asc",
        createdAt = "2026-10-26T12:00:00", description = "Release notes",
        iconUrl = "https://example.com/icon.png", ownerAvatarUrl = "https://example.com/avatar.png",
        fileHash = "sha256:example", isPrerelease = true
    )

    @Test fun persistedRegistryMetadataRetainsIconsWithoutAnotherLookup() {
        val directory = Files.createTempDirectory("bundle-metadata-icons-").toFile()
        try {
            val metadata = snapshot.toExternalBundleMetadata()
            ExternalBundleMetadataStore.write(directory, metadata)
            val restored = ExternalBundleMetadataStore.read(directory)
            assertEquals(metadata, restored)
            assertEquals(snapshot.iconUrl, restored?.iconUrl)
            assertEquals(snapshot.ownerAvatarUrl, restored?.ownerAvatarUrl)
            assertEquals(snapshot.bundleId, restored?.bundleId)
            assertEquals(snapshot.fileHash, restored?.fileHash)
            assertEquals(snapshot.signatureDownloadUrl, restored?.signatureDownloadUrl)
        } finally {
            directory.resolve("external_bundle.json").delete()
            directory.delete()
        }
    }

    @Test fun numericMigrationSurvivesNewReleaseIdsAndColdReads() {
        val directory = Files.createTempDirectory("bundle-migration-").toFile()
        val store = ExternalBundleMetadataStore
        try {
            for (old in listOf("https://${ExternalBundlesEndpoints.STABLE_HOST}/bundles/id?id=42",
                "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42")) {
                for (channel in listOf(null, true, false)) {
                    val target = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(snapshot.apiHost, snapshot.sourceUrl, channel))
                    store.writeMigration(directory, snapshot.toExternalBundleMetadata(channel), 10, old, target)
                    val next = snapshot.copy(bundleId = 567, version = "v2", sourceUrl = "${snapshot.sourceUrl}.git/")
                        .toExternalBundleMetadata(channel)
                    store.write(directory, next)
                    val file = directory.resolve("external_bundle.json")
                    val persisted = file.readBytes()
                    store.clear(directory)
                    file.writeBytes(persisted)
                    // The profile lookup only consults the association loaded with the bundle.
                    assertFalse(store.matchesMigration(directory, 10, old, target))
                    assertEquals(next.copy(numericMigration = NumericDiscoveryMigration(10, old, target)), store.read(directory))
                    assertTrue(store.matchesMigration(directory, 10, old, target))
                }
            }
        } finally {
            store.clear(directory)
            directory.deleteRecursively()
        }
    }

    @Test fun changedMetadataAndReusedDirectoriesDropNumericMigrations() {
        val directory = Files.createTempDirectory("bundle-migration-reuse-").toFile()
        val store = ExternalBundleMetadataStore
        val old = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/42"
        val metadata = snapshot.toExternalBundleMetadata()
        val target = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(snapshot.apiHost, snapshot.sourceUrl, true))
        try {
            for (replacement in listOf(metadata.copy(sourceUrl = "https://gitlab.com/crimera/piko"),
                metadata.copy(sourceUrl = "https://github.com/crimera/other"), metadata.copy(isPrerelease = false),
                metadata.copy(isPrerelease = null), metadata.copy(apiHost = ExternalBundlesEndpoints.DEV_HOST))) {
                store.writeMigration(directory, metadata, 10, old, target)
                store.write(directory, replacement)
                assertNull(requireNotNull(store.read(directory)).numericMigration)
                assertFalse(store.matchesMigration(directory, 10, old, target))
            }
            store.writeMigration(directory, metadata, 10, old, target)
            val stale = requireNotNull(store.read(directory))
            directory.deleteRecursively()
            directory.mkdirs()
            store.write(directory, stale)
            assertNull(requireNotNull(store.read(directory)).numericMigration)
            assertFalse(store.matchesMigration(directory, 10, old, target))
        } finally {
            store.clear(directory)
            directory.deleteRecursively()
        }
    }

    @Test fun repositoryPathMigrationRequiresMatchingRegistryMetadataAndTarget() {
        val directory = Files.createTempDirectory("bundle-path-migration-").toFile()
        val store = ExternalBundleMetadataStore
        val old = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v2/bundle/crimera/piko/latest?channel=prerelease"
        val gitLab = snapshot.copy(sourceUrl = "https://gitlab.com/crimera/piko")
        val metadata = gitLab.toExternalBundleMetadata()
        fun target(source: String, channel: Boolean = true) =
            requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(snapshot.apiHost, source, channel))
        val endpoint = target(gitLab.sourceUrl)
        val unrelated = "https://gitlab.com/crimera/other"
        try {
            for ((invalid, url) in listOf(
                metadata.copy(apiHost = ExternalBundlesEndpoints.DEV_HOST) to endpoint,
                metadata.copy(sourceUrl = snapshot.sourceUrl) to endpoint,
                metadata.copy(sourceUrl = null) to target(snapshot.sourceUrl),
                metadata.copy(sourceUrl = unrelated) to target(snapshot.sourceUrl),
                metadata.copy(sourceUrl = unrelated) to target(unrelated),
                metadata.copy(isPrerelease = false) to endpoint,
                metadata.copy(isPrerelease = false) to target(gitLab.sourceUrl, false),
                metadata to endpoint.replace("version=latest", "version=v1")
            )) {
                assertFailsWith<IllegalArgumentException>(url) { store.writeMigration(directory, invalid, 10, old, url) }
            }
            store.writeMigration(directory, metadata, 10, old, endpoint)
            val next = metadata.copy(bundleId = 567, sourceUrl = "http://gitlab.com/Crimera/Piko.git/")
            store.write(directory, next)
            val file = directory.resolve("external_bundle.json")
            val persisted = file.readBytes()
            store.clear(directory)
            file.writeBytes(persisted)
            assertNull(store.migrationTarget(directory, 10, old))
            store.read(directory)
            assertEquals(endpoint, store.migrationTarget(directory, 10, old))
            store.write(directory, next.copy(isPrerelease = false))
            assertEquals(endpoint, store.migrationTarget(directory, 10, old))
            assertFalse(store.matchesMigration(directory, 10, old, target(gitLab.sourceUrl, false)))
            assertNull(store.migrationTarget(directory, 20, old))
            val stale = requireNotNull(store.read(directory))
            store.write(directory, snapshot.toExternalBundleMetadata())
            assertNull(store.migrationTarget(directory, 10, old))
            store.clear(directory)
            store.write(directory, next.copy(isPrerelease = false))
            store.write(directory, stale)
            assertNull(store.migrationTarget(directory, 10, old))
        } finally {
            store.clear(directory)
            directory.deleteRecursively()
        }
    }

    @Test fun latestSelectionStaysLatestWhileRetainingTheSelectedArtifact() {
        val metadata = snapshot.toExternalBundleMetadata(prerelease = null)
        assertNull(metadata.isPrerelease)
        assertEquals(snapshot.version, metadata.version)
        assertEquals(snapshot.downloadUrl, metadata.downloadUrl)
        assertEquals(snapshot.iconUrl, metadata.iconUrl)
    }

    @Test fun blankIconDoesNotHideAnAvailableAvatar() {
        val metadata = snapshot.copy(iconUrl = "  ").toExternalBundleMetadata()
        assertNull(metadata.iconUrl)
        assertEquals(snapshot.ownerAvatarUrl, metadata.ownerAvatarUrl)
    }

    @Test fun fallbackDownloadUrlUsedWhenSnapshotDownloadUrlIsBlank() {
        val metadata = snapshot.copy(downloadUrl = null)
            .toExternalBundleMetadata(fallbackDownloadUrl = "https://example.com/fallback.rvp")
        assertEquals("https://example.com/fallback.rvp", metadata.downloadUrl)
    }
}
