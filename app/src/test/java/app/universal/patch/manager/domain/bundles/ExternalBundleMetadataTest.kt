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

    @Test fun iconLookupOnlyUpdatesTheSidecarItRead() {
        val directory = Files.createTempDirectory("bundle-icon-race-").toFile()
        val store = ExternalBundleMetadataStore
        val old = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/42"
        val target = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(snapshot.apiHost, snapshot.sourceUrl, true))
        val legacy = snapshot.toExternalBundleMetadata().copy(
            apiHost = ExternalBundlesEndpoints.STABLE_HOST, bundleId = 42, iconUrl = null, ownerAvatarUrl = null
        )
        try {
            store.write(directory, legacy)
            store.updateIcons(directory, legacy, snapshot.iconUrl, snapshot.ownerAvatarUrl)
            assertEquals(legacy.copy(iconUrl = snapshot.iconUrl, ownerAvatarUrl = snapshot.ownerAvatarUrl), store.read(directory))

            store.writeMigration(directory, snapshot.toExternalBundleMetadata(), 10, old, target)
            val migrated = requireNotNull(store.read(directory))
            store.updateIcons(directory, legacy, "stale", "stale")
            assertTrue(store.matchesMigration(directory, 10, old, target))
            assertEquals(migrated, store.read(directory))
            store.clear(directory)
            store.updateIcons(directory, migrated, "stale", "stale")
            assertNull(store.read(directory))
        } finally {
            store.clear(directory)
            directory.delete()
        }
    }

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

    @Test fun explicitMigrationRequiresExactLegacyTargetAfterRestart() {
        val directory = Files.createTempDirectory("bundle-explicit-migration-").toFile()
        val store = ExternalBundleMetadataStore
        val target = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(snapshot.apiHost, snapshot.sourceUrl, true))
        val old = target.replace(ExternalBundlesEndpoints.REGISTRY_HOST, ExternalBundlesEndpoints.STABLE_HOST)
        val metadata = snapshot.toExternalBundleMetadata()
        try {
            store.write(directory, metadata)
            assertNull(store.read(directory)?.numericMigration)
            for (invalid in listOf(old.replace("github.com", "gitlab.com"), old.replace("latest", "v1"),
                old.replace("channel=prerelease", "channel=stable"))) {
                assertFailsWith<IllegalArgumentException> { store.writeMigration(directory, metadata, 10, invalid, target) }
            }
            store.writeMigration(directory, metadata, 10, old, target)
            val file = directory.resolve("external_bundle.json")
            val persisted = file.readBytes()
            store.clear(directory)
            file.writeBytes(persisted)
            assertEquals(NumericDiscoveryMigration(10, old, target), store.read(directory)?.numericMigration)
            store.write(directory, metadata.copy(bundleId = 456))
            assertTrue(store.matchesMigration(directory, 10, old, target))
        } finally {
            store.clear(directory)
            directory.deleteRecursively()
        }
    }

    @Test fun preservedMetadataKeepsMigrationProofAfterColdRead() {
        val directory = Files.createTempDirectory("bundle-preserved-migration-").toFile()
        val store = ExternalBundleMetadataStore
        val metadata = snapshot.toExternalBundleMetadata()
        val legacy = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/crimera/piko/latest?prerelease=true"
        val target = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(snapshot.apiHost, snapshot.sourceUrl, true))
        try {
            store.writeMigration(directory, metadata, 10, legacy, target)
            val expected = metadata.copy(numericMigration = NumericDiscoveryMigration(10, legacy, target))
            assertEquals(expected, store.read(directory))
            val cold = ExternalBundleMetadataStore.read(directory)
            assertEquals(expected, cold)
            assertTrue(store.matchesMigration(directory, 10, legacy, target))
            assertFalse(store.matchesMigration(directory, 10, legacy.replace("latest", "v1"), target))
            assertFalse(store.matchesMigration(directory, 11, legacy, target))
            assertEquals(metadata.sourceUrl, cold?.sourceUrl)
            assertEquals(metadata.ownerName, cold?.ownerName)
            assertEquals(metadata.isPrerelease, cold?.isPrerelease)
        } finally {
            store.clear(directory)
            directory.deleteRecursively()
        }
    }

    @Test fun pathMigrationRejectsDifferentGitLabPathCase() {
        val directory = Files.createTempDirectory("bundle-path-case-").toFile()
        val old = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/crimera/piko/latest?prerelease=true"
        val target = requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(snapshot.apiHost,
            "https://gitlab.com/crimera/piko", true))
        val metadata = snapshot.copy(sourceUrl = "http://gitlab.com/Crimera/Piko.git/").toExternalBundleMetadata()
        try {
            assertFailsWith<IllegalArgumentException> {
                ExternalBundleMetadataStore.writeMigration(directory, metadata, 10, old, target)
            }
            assertNull(ExternalBundleMetadataStore.read(directory))
        } finally {
            ExternalBundleMetadataStore.clear(directory)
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
            val next = metadata.copy(bundleId = 567, sourceUrl = "HTTP://GitLab.COM/crimera/piko.git/")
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

    @Test fun retainedLegacySelectionRequiresExactEndpointSourceAndChannel() {
        val directory = Files.createTempDirectory("bundle-retained-legacy-").toFile()
        val store = ExternalBundleMetadataStore
        val legacy = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/crimera/piko/latest?prerelease=true"
        val registry = requireNotNull(
            ExternalBundlesEndpoints.latestBundleUrl(snapshot.apiHost, snapshot.sourceUrl, true)
        )
        try {
            for (host in listOf(ExternalBundlesEndpoints.REGISTRY_HOST, ExternalBundlesEndpoints.DEV_HOST)) {
                store.write(directory, snapshot.toExternalBundleMetadata().copy(apiHost = host))
                val plain = requireNotNull(store.read(directory))
                assertTrue(store.retainsLegacySelection(directory, 10, legacy, plain))
            }
            val plain = requireNotNull(store.read(directory))
            assertTrue(store.retainsLegacySelection(directory, 10, legacy, plain.copy(apiHost = null)))
            assertFalse(store.retainsLegacySelection(directory, 10, legacy, plain.copy(apiHost = ExternalBundlesEndpoints.STABLE_HOST)))
            assertFalse(store.retainsLegacySelection(directory, 10, legacy, plain.copy(isPrerelease = false)))
            assertFalse(store.retainsLegacySelection(directory, 10, legacy,
                plain.copy(sourceUrl = "https://github.com/crimera/other")))

            val numeric = "https://${ExternalBundlesEndpoints.DEV_HOST}/bundles/id?id=123"
            val numericMetadata = snapshot.toExternalBundleMetadata().copy(apiHost = ExternalBundlesEndpoints.DEV_HOST)
            store.write(directory, numericMetadata)
            val numericSaved = requireNotNull(store.read(directory))
            assertTrue(store.retainsLegacySelection(directory, 10, numeric, numericSaved))
            assertFalse(store.retainsLegacySelection(directory, 10, numeric, numericSaved.copy(bundleId = 456)))
            assertFalse(store.retainsLegacySelection(directory, 10, numeric,
                numericSaved.copy(apiHost = ExternalBundlesEndpoints.STABLE_HOST)))

            store.writeMigration(directory, snapshot.toExternalBundleMetadata(), 10, legacy, registry)
            val migrated = requireNotNull(store.read(directory))
            assertTrue(store.retainsLegacySelection(directory, 10, registry, migrated))
            assertTrue(store.retainsLegacySelection(directory, 10, legacy, migrated))
            assertFalse(store.retainsLegacySelection(directory, 11, registry, migrated))
            assertFalse(store.retainsLegacySelection(directory, 10,
                registry.replace("channel=prerelease", "channel=stable"), migrated))

            val file = directory.resolve("external_bundle.json")
            val persisted = file.readBytes()
            store.clear(directory)
            file.writeBytes(persisted)
            assertFalse(store.retainsLegacySelection(directory, 10, registry, migrated))
            val cold = requireNotNull(store.read(directory))
            assertTrue(store.retainsLegacySelection(directory, 10, registry, cold))
            store.clear(directory)
            store.write(directory, cold)
            val unproven = requireNotNull(store.read(directory))
            assertNull(unproven.numericMigration)
            assertFalse(store.retainsLegacySelection(directory, 10, registry, unproven))
        } finally {
            store.clear(directory)
            directory.deleteRecursively()
        }
    }
}
