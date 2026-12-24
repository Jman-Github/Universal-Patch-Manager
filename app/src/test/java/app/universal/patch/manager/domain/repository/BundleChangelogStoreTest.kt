package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.domain.bundles.ExternalBundleMetadata
import app.universal.patch.manager.domain.bundles.ExternalBundleMetadataStore
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.bundles.RepositoryBundleSettings
import app.universal.patch.manager.domain.bundles.RepositoryBundleSettingsStore
import app.universal.patch.manager.domain.bundles.discoveryRegistryMigration
import app.universal.patch.manager.domain.bundles.legacyDiscoveryEndpoint
import app.universal.patch.manager.domain.bundles.mergePatchBundleChangelogs
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.dto.ReVancedAsset
import app.universal.patch.manager.ui.viewmodel.PatchBundleSnapshot
import app.universal.patch.manager.ui.viewmodel.withoutSignedGitLabLinks
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BundleChangelogStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val source = "https://git.example.org/team/repo|history|channel=RELEASE"
    private val first = "$source|credential=first"
    private val second = "$source|credential=second"
    private val notes = listOf(PatchBundleChangelogEntry("v1", "Account notes", gitLabNotesPublic = false))

    @Test fun lateLegacyWriteCannotUndoPreparedMigration() = checkLateWrite(false)
    @Test fun lateLegacyWriteCannotReplaceNewHistory() = checkLateWrite(true)

    private fun checkLateWrite(writeTarget: Boolean) {
        val directory = temp.newFolder()
        val legacy = "https://catalog.example/api/v1/bundle/42|history|owner=a|repo=b|prerelease=false"
        val target = "https://registry.example/api/v3/bundle?channel=stable|history|owner=a|repo=b|prerelease=false"
        val store = BundleChangelogStore(directory)
        // A prepared migration keeps the old key readable until Room accepts the endpoint.
        directory.resolve("changelog_history.json").writeText(
            """{"identity":"$legacy","migratedIdentity":"$target","entries":${Json.encodeToString(notes)}}"""
        )
        assertEquals(notes, store.read(legacy))
        assertEquals(notes, store.read(target))
        val expected = if (writeTarget) notes + PatchBundleChangelogEntry("v2", "New") else notes
        if (writeTarget) store.write(target, expected)
        for (late in listOf(listOf(PatchBundleChangelogEntry("v3", "Late")), emptyList())) {
            BundleChangelogStore(directory).write(legacy, late)
            assertEquals(expected, BundleChangelogStore(directory).read(target))
        }
    }

    @Test fun identicalRefreshKeepsPublicRowsAcrossAccountChanges() {
        for (description in listOf("Publisher", "")) {
            val public = PatchBundleChangelogEntry("v1", description, 10L,
                "https://git.example.org/team/repo/-/releases/v1", hasReleaseBody = description.isNotEmpty(),
                gitLabNotesPublic = true)
            for (other in listOf(public.copy(gitLabNotesPublic = false), public.copy(gitLabNotesPublic = null))) {
                checkPortableRow(public, other, public)
                checkPortableRow(other, public, public)
            }
        }
    }

    @Test fun changedAccountRowsDoNotInheritPublicVisibility() {
        val public = PatchBundleChangelogEntry("v1", "Publisher", 10L, gitLabNotesPublic = true)
        val account = public.copy(gitLabNotesPublic = false)
        for (changed in listOf(account.copy(description = "Correction"), account.copy(publishedAtMillis = 20L),
            account.copy(pageUrl = "https://git.example.org/team/repo/-/releases/v1"), account.copy(version = "1"),
            account.copy(hasReleaseBody = true))) {
            val store = BundleChangelogStore(temp.newFolder())
            store.write(first, mergePatchBundleChangelogs(listOf(public), listOf(changed), 20))
            assertEquals(listOf(changed), store.read(first))
            assertTrue(store.read(second).isEmpty())
            val saved = PatchBundleSnapshot(source.substringBefore('|'), "Test", changelogHistory = store.read(first))
            assertTrue(saved.withoutSignedGitLabLinks().changelogHistory.isEmpty())
        }
    }

    @Test fun privateMetadataCannotFollowPublicNotes() {
        val public = PatchBundleChangelogEntry("v1", "Upstream body", 10L,
            "https://github.com/team/repo/releases/tag/v1", hasReleaseBody = true, gitLabNotesPublic = true)
        val account = notes.single().copy(version = "1", publishedAtMillis = 20L,
            pageUrl = "https://git.example.org/team/repo/-/releases/1")
        for (other in listOf(account, account.copy(gitLabNotesPublic = null))) {
            checkPortableRow(public, other, public)
        }
    }

    @Test fun publicCorrectionsNeverInheritPrivateMetadata() {
        val account = notes.single().copy(publishedAtMillis = 20L,
            pageUrl = "https://git.example.org/team/repo/-/releases/v1")
        val public = PatchBundleChangelogEntry("v1", "Public correction", hasReleaseBody = true, gitLabNotesPublic = true)
        for (other in listOf(account, account.copy(gitLabNotesPublic = null))) {
            checkPortableRow(other, public, public)
        }
    }

    private fun checkPortableRow(old: PatchBundleChangelogEntry, incoming: PatchBundleChangelogEntry,
        expected: PatchBundleChangelogEntry) {
        val store = BundleChangelogStore(temp.newFolder())
        store.write(first, mergePatchBundleChangelogs(listOf(old), listOf(incoming), 20))
        val saved = PatchBundleSnapshot(source.substringBefore('|'), "Test", changelogHistory = store.read(first))
        assertEquals(listOf(expected), saved.withoutSignedGitLabLinks().changelogHistory)
        assertEquals(listOf(expected), store.read(second))
        assertEquals(listOf(expected), store.read(source))
    }

    @Test fun restoreAcceptsExactPublicMatchesOnce() {
        for (description in listOf("Release body", "")) {
            val public = PatchBundleChangelogEntry("v1", description, 10L,
                "https://git.example.org/team/repo/-/releases/v1", hasReleaseBody = description.isNotEmpty(),
                gitLabNotesPublic = true)
            for (visibility in listOf(false, null)) {
                val directory = temp.newFolder()
                val store = BundleChangelogStore(directory)
                val unrelated = notes.single().copy(version = "v0", publishedAtMillis = 5L)
                store.write(first, listOf(public.copy(gitLabNotesPublic = visibility), unrelated))
                assertTrue(store.restore(first, listOf(public), 20))
                val reopened = BundleChangelogStore(directory)
                assertEquals(listOf(public, unrelated), reopened.read(first))
                assertFalse(reopened.restore(first, listOf(public), 20))
                assertEquals(listOf(public), reopened.read(second))
                assertEquals(listOf(public), reopened.read(source))
            }
        }
    }

    @Test fun restoreKeepsDifferentAccountRowsPrivate() {
        val public = PatchBundleChangelogEntry("v1", "Publisher", 10L, gitLabNotesPublic = true)
        val alternatives = listOf(public.copy(description = "Correction"), public.copy(version = "1"),
            public.copy(publishedAtMillis = 20L), public.copy(hasReleaseBody = true),
            public.copy(pageUrl = "https://git.example.org/team/repo/-/releases/v1"))
        for (visibility in listOf(false, null)) {
            val local = public.copy(gitLabNotesPublic = visibility)
            val store = BundleChangelogStore(temp.newFolder())
            store.write(first, listOf(local))
            for (different in alternatives) {
                assertFalse(store.restore(first, listOf(different), 20))
                assertEquals(listOf(local), store.read(first))
                assertTrue(store.read(second).isEmpty())
                assertTrue(store.read(source).isEmpty())
            }
        }
    }

    @Test fun restoringPortableHistoryPreservesOnlyMatchingLocalNotes() {
        val store = BundleChangelogStore(temp.newFolder())
        val account = notes.single().copy(publishedAtMillis = 10L)
        val public = PatchBundleChangelogEntry("v2", "Public", 20L, gitLabNotesPublic = true)
        val newer = public.copy(version = "v3", publishedAtMillis = 30L)
        val duplicate = public.copy(version = "1", hasReleaseBody = true)
        store.write(first, listOf(public, account))
        assertFalse(store.restore(first, listOf(public), 20))
        assertFalse(store.restore(first, listOf(duplicate), 20))
        assertTrue(store.restore(first, listOf(newer), 20))
        assertEquals(listOf(newer, public, account), store.read(first))
        assertTrue(store.restore(second, listOf(duplicate), 20))
        assertEquals(listOf(newer, public, duplicate), store.read(second))
        val channel = second.replace("RELEASE", "LATEST")
        assertTrue(store.restore(channel, listOf(public), 20))
        assertEquals(listOf(public), store.read(channel))
        val legacy = public.copy(gitLabNotesPublic = null, version = "legacy")
        assertTrue(store.restore(channel, listOf(legacy), 20))
        assertEquals(listOf(legacy), store.read(channel))
    }

    @Test fun onlyVerifiedPublicNotesSurviveCredentialChangesAndTheNextMerge() {
        val directory = temp.newFolder()
        val public = PatchBundleChangelogEntry("v2", "Anonymous", gitLabNotesPublic = true)
        val unknown = PatchBundleChangelogEntry("v0", "Unknown")
        val store = BundleChangelogStore(directory)
        store.write(source, listOf(public, unknown))
        assertEquals(listOf(public), BundleChangelogStore(directory).read(first))
        val mixed = app.universal.patch.manager.domain.bundles.mergePatchBundleChangelogs(
            store.read(first), notes + unknown, 20
        )
        store.write(first, mixed)
        assertEquals(mixed, store.read(first))
        for (identity in listOf(second, source)) {
            assertEquals(listOf(public), BundleChangelogStore(directory).read(identity))
        }
        val replacement = notes.single().copy(version = "v3", description = "Replacement")
        store.write(second, store.read(second) + replacement)
        assertEquals(listOf(public, replacement), store.read(second))
        assertEquals(listOf(public), store.read(source))
        assertEquals(listOf(public), store.read(first))
    }

    @Test fun portableNotesNeverCrossEndpointsChannelsOrUnverifiedRecords() {
        val directory = temp.newFolder()
        val store = BundleChangelogStore(directory)
        val public = listOf(PatchBundleChangelogEntry("v2", "Public", gitLabNotesPublic = true))
        store.write(first, public)
        for (other in listOf(null, "", first.replace("repo", "other"), second.replace("RELEASE", "LATEST"),
            second.replace("RELEASE", "PRERELEASE"), "$source|credential=", "$second|credential=more")) {
            assertTrue(store.read(other).isEmpty())
        }
        val history = directory.resolve("changelog_history.json")
        history.writeText(Json.encodeToString(public))
        directory.resolve("changelog_history_identity.txt").writeText(first)
        assertTrue(store.read(second).isEmpty())
        assertEquals(public, store.read(first))
        history.writeText("{")
        assertTrue(store.read(second).isEmpty())
    }

    @Test fun legacyNumericCloneListRequiresTheSameUnscopedRepository() {
        val directory = temp.newFolder()
        val current = "https://registry.example/api/v1/bundle/12|history|owner=example|repo=patches|prerelease=null"
        val legacy = current.replace("patches", "patches.git")
        val sidecar = directory.resolve("changelog_history_identity.txt")
        directory.resolve("changelog_history.json").writeText(Json.encodeToString(notes))
        sidecar.writeText(legacy)
        val store = BundleChangelogStore(directory)
        for (other in listOf(current.replace("12", "13"), current.replace("=example", "=other"),
            current.replace("patches", "other"), current.replace("null", "true"), "$current|verifiedPath",
            "$current|forge=gitlab.com", "$current|credential=other")) {
            assertTrue(other, store.read(other).isEmpty())
        }
        for (repo in listOf(".", "..", "patches.git", "nested/patches", "patches%2Fmore")) {
            sidecar.writeText(legacy.replace("patches", repo))
            assertTrue(repo, store.read(current.replace("patches", repo)).isEmpty())
        }
        sidecar.writeText(legacy)
        assertEquals("Legacy numeric list", notes, store.read(current))
    }

    @Test fun queryCloneListRequiresMatchingNumericKey() {
        val directory = temp.newFolder()
        val endpoint = "https://registry.example/bundles/id?id=42"
        val current = "$endpoint|history|owner=example|repo=patches|prerelease=false"
        val legacy = current.replace("=example", "=Example").replace("=patches", "=Patches.git")
        directory.resolve("changelog_history.json").writeText(Json.encodeToString(notes))
        val sidecar = directory.resolve("changelog_history_identity.txt")
        val store = BundleChangelogStore(directory)
        sidecar.writeText(legacy)
        for (foreign in listOf(current.replace("42", "43"), current.replace("registry", "another"),
            current.replace("=example", "=other"), current.replace("patches", "different"), current.replace("false", "true"))) {
            assertTrue(foreign, store.read(foreign).isEmpty())
        }
        for (scope in listOf("|verifiedPath", "|forge=gitlab.com", "|credential=test")) {
            sidecar.writeText(legacy + scope)
            assertTrue(scope, store.read(current + scope).isEmpty())
        }
        for (id in listOf("0", "-1", "42&id=43", "42&source_url=other", "42/extra", "999999999999")) {
            sidecar.writeText(legacy.replace("42", id))
            assertTrue(id, store.read(current.replace("42", id)).isEmpty())
        }
        sidecar.writeText(legacy)
        assertEquals("Query clone list", notes, store.read(current))
    }

    @Test fun legacyNotesRequireAnExactReadableIdentity() {
        val directory = temp.newFolder()
        val history = directory.resolve("changelog_history.json")
        val sidecar = directory.resolve("changelog_history_identity.txt")
        val original = Json.encodeToString(notes)
        history.writeText(original)
        fun checkUnverified() {
            for (identity in listOf(source, second, first, null)) {
                assertTrue(BundleChangelogStore(directory).read(identity).isEmpty())
            }
            assertEquals(original, history.readText())
        }
        checkUnverified()
        assertFalse(sidecar.exists())
        sidecar.writeText("  ")
        checkUnverified()
        assertTrue(sidecar.delete() && sidecar.mkdir())
        checkUnverified()
        assertTrue(sidecar.delete())
        sidecar.writeText(first)
        assertTrue(BundleChangelogStore(directory).read(second).isEmpty())
        assertTrue(BundleChangelogStore(directory).read(source).isEmpty())
        assertEquals(notes, BundleChangelogStore(directory).read(first))
    }

    @Test fun cachedIdentityAndEntriesChangeTogetherDespiteAnUndeletableSidecar() {
        val directory = temp.newFolder()
        val sidecar = directory.resolve("changelog_history_identity.txt")
        assertTrue(sidecar.mkdir())
        sidecar.resolve("occupied").writeText("fixture")
        val store = BundleChangelogStore(directory)
        store.write(first, notes)
        assertEquals(notes, BundleChangelogStore(directory).read(first))
        for (identity in listOf(source, second, null)) assertTrue(store.read(identity).isEmpty())
        val replacement = listOf(notes.single().copy(description = "Replacement"))
        store.write(second, replacement)
        assertTrue(sidecar.isDirectory)
        assertTrue(store.read(first).isEmpty())
        assertEquals(replacement, BundleChangelogStore(directory).read(second))
        store.clear()
        assertTrue(store.read(second).isEmpty())
    }

    @Test fun failedPublicationDoesNotRelabelLegacyNotes() {
        val directory = temp.newFolder()
        val history = directory.resolve("changelog_history.json")
        val sidecar = directory.resolve("changelog_history_identity.txt")
        sidecar.writeText(first)
        history.writeText(Json.encodeToString(notes))
        var attempted = false
        val store = BundleChangelogStore(directory) { _, _, _ ->
            attempted = true
            throw java.io.IOException("Publication failed")
        }
        store.write(second, listOf(PatchBundleChangelogEntry("v2", "Replacement")))
        assertTrue(attempted)
        assertEquals(first, sidecar.readText())
        assertTrue(BundleChangelogStore(directory).read(second).isEmpty())
        assertEquals(notes, BundleChangelogStore(directory).read(first))
    }

    @Test fun corruptRecordNeverUsesTheOldIdentityAndUnscopedReadsStaySeparate() {
        val directory = temp.newFolder()
        val store = BundleChangelogStore(directory)
        store.write(first, notes)
        directory.resolve("changelog_history_identity.txt").writeText(second)
        assertTrue(store.read(second).isEmpty())
        val history = directory.resolve("changelog_history.json")
        history.writeText(history.readText().dropLast(1))
        assertTrue(store.read(second).isEmpty())
        assertTrue(store.read(first).isEmpty())
        val local = listOf(PatchBundleChangelogEntry("v1", "Local"))
        store.write(null, local)
        assertEquals(local, BundleChangelogStore(directory).read(null))
        assertTrue(store.read(source).isEmpty())
    }

    private val legacyEndpoint =
        "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/group/patches/latest"
    private val migratedEndpoint = requireNotNull(
        discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(legacyEndpoint)))
    ).endpoint

    private fun pinnedMetadata(
        sourceUrl: String = "https://github.com/group/patches",
        prerelease: Boolean = false
    ) = ExternalBundleMetadata(
        bundleId = 42,
        downloadUrl = "https://example.com/patches.rvp",
        version = "v2",
        ownerName = "group",
        repoName = "patches",
        isPrerelease = prerelease,
        sourceUrl = sourceUrl,
        apiHost = ExternalBundlesEndpoints.REGISTRY_HOST
    )

    private fun pinJson(directory: java.io.File) {
        RepositoryBundleSettingsStore.write(directory, RepositoryBundleSettings(
            useSpecificVersion = true,
            selectedVersion = ReVancedAsset(
                "https://example.com/patches.rvp", LocalDateTime(2026, 1, 1, 0, 0),
                description = "Pinned", version = "v2"
            )
        ))
    }

    @Test fun pinnedJsonSidecarPersistsSyncedNotesAndRestoresHistory() {
        val directory = temp.newFolder()
        ExternalBundleMetadataStore.write(directory, pinnedMetadata())
        pinJson(directory)
        val identity = "$legacyEndpoint|history|channel=RELEASE"
        val fetched = listOf(PatchBundleChangelogEntry("v2", "Synced notes", 20L,
            "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true))
        val store = BundleChangelogStore(directory)
        store.write(identity, fetched)
        assertEquals(fetched, store.read(identity))
        assertEquals(fetched, BundleChangelogStore(directory).read(identity))
        val backup = listOf(PatchBundleChangelogEntry("v1", "Backup notes", 10L,
            "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true))
        assertTrue(store.restore(identity, backup, 20))
        assertEquals(backup, store.read(identity))
        assertEquals(backup, BundleChangelogStore(directory).read(identity))
    }

    @Test fun pinnedJsonSidecarRequiresExactChannelPublisherAndMigrationProof() {
        val directory = temp.newFolder()
        ExternalBundleMetadataStore.write(directory, pinnedMetadata())
        pinJson(directory)
        val store = BundleChangelogStore(directory)
        val wrongChannel = "$legacyEndpoint|history|channel=PRERELEASE"
        store.write(wrongChannel, notes)
        assertTrue(store.read(wrongChannel).isEmpty())
        assertFalse(store.restore(wrongChannel, notes, 20))

        val foreignDir = temp.newFolder()
        ExternalBundleMetadataStore.write(foreignDir, pinnedMetadata("https://gitlab.com/group/patches"))
        pinJson(foreignDir)
        val identity = "$legacyEndpoint|history|channel=RELEASE"
        val foreign = BundleChangelogStore(foreignDir)
        foreign.write(identity, notes)
        assertTrue(foreign.read(identity).isEmpty())

        val registryDir = temp.newFolder()
        ExternalBundleMetadataStore.write(registryDir, pinnedMetadata())
        pinJson(registryDir)
        val registryIdentity = "$migratedEndpoint|history|channel=RELEASE"
        BundleChangelogStore(registryDir).write(registryIdentity, notes)
        assertTrue(BundleChangelogStore(registryDir).read(registryIdentity).isEmpty())
    }

    @Test fun migratedPinnedJsonSidecarRequiresExactEndpointProof() {
        val directory = temp.newFolder()
        ExternalBundleMetadataStore.writeMigration(directory, pinnedMetadata(), 7,
            legacyEndpoint, migratedEndpoint)
        pinJson(directory)
        val identity = "$legacyEndpoint|history|channel=RELEASE"
        val store = BundleChangelogStore(directory)
        store.write(identity, notes)
        assertEquals(notes, store.read(identity))

        val registryDirectory = temp.newFolder()
        ExternalBundleMetadataStore.writeMigration(registryDirectory, pinnedMetadata(), 7,
            legacyEndpoint, migratedEndpoint)
        pinJson(registryDirectory)
        val registryIdentity = "$migratedEndpoint|history|channel=RELEASE"
        val registryStore = BundleChangelogStore(registryDirectory)
        registryStore.write(registryIdentity, notes)
        assertEquals(notes, BundleChangelogStore(registryDirectory).read(registryIdentity))

        val wrongDirectory = temp.newFolder()
        ExternalBundleMetadataStore.writeMigration(wrongDirectory, pinnedMetadata(), 7,
            legacyEndpoint, migratedEndpoint)
        pinJson(wrongDirectory)
        val otherLegacy = legacyEndpoint.replace("latest", "v2")
        val wrongIdentity = "$otherLegacy|history|channel=RELEASE"
        BundleChangelogStore(wrongDirectory).write(wrongIdentity, notes)
        assertTrue(BundleChangelogStore(wrongDirectory).read(wrongIdentity).isEmpty())
    }

    @Test fun unpinnedSidecarStillRetiresLegacyJsonWriters() {
        val directory = temp.newFolder()
        ExternalBundleMetadataStore.writeMigration(directory, pinnedMetadata(), 7,
            legacyEndpoint, migratedEndpoint)
        val graphqlIdentity =
            "$legacyEndpoint|history|owner=group|repo=patches|prerelease=false"
        val graphRows = listOf(PatchBundleChangelogEntry("v3", "GraphQL notes", 30L,
            "https://github.com/group/patches/releases/tag/v3", hasReleaseBody = true))
        val store = BundleChangelogStore(directory)
        store.write(graphqlIdentity, graphRows)
        assertEquals(graphRows, BundleChangelogStore(directory).read(graphqlIdentity))
        val jsonIdentity = "$legacyEndpoint|history|channel=RELEASE"
        store.write(jsonIdentity, notes)
        assertTrue(store.read(jsonIdentity).isEmpty())
        assertEquals(graphRows, BundleChangelogStore(directory).read(graphqlIdentity))
        assertFalse(store.restore(jsonIdentity, notes, 20))
        assertEquals(graphRows, BundleChangelogStore(directory).read(graphqlIdentity))
    }

    @Test fun pinnedJsonSidecarPreservesBackupMergeAndImportedReleaseRetention() {
        val directory = temp.newFolder()
        ExternalBundleMetadataStore.write(directory, pinnedMetadata())
        pinJson(directory)
        val identity = "$legacyEndpoint|history|channel=RELEASE"
        val store = BundleChangelogStore(directory)
        val local = PatchBundleChangelogEntry("v1", "Local notes", 10L,
            "https://github.com/group/patches/releases/tag/v1", gitLabNotesPublic = false)
        store.write(identity, listOf(local))
        assertEquals(listOf(local), BundleChangelogStore(directory).read(identity))
        val public = local.copy(gitLabNotesPublic = true)
        assertTrue(store.restore(identity, listOf(public), 20))
        assertEquals(listOf(public), BundleChangelogStore(directory).read(identity))

        val importedDirectory = temp.newFolder()
        ExternalBundleMetadataStore.write(importedDirectory, pinnedMetadata())
        pinJson(importedDirectory)
        val imported = BundleChangelogStore(importedDirectory)
        val downloaded = PatchBundleChangelogEntry("v3", "Downloaded notes", 30L,
            "https://github.com/group/patches/releases/tag/v3")
        imported.write(identity, listOf(downloaded), importedVersion = "v3")
        assertEquals(listOf(downloaded), BundleChangelogStore(importedDirectory).read(identity))
        val backup = listOf(PatchBundleChangelogEntry("v1", "Old backup", 10L,
            "https://github.com/group/patches/releases/tag/v1"))
        assertTrue(imported.restore(identity, backup, 20))
        val afterFirst = BundleChangelogStore(importedDirectory).read(identity)
        assertTrue(afterFirst.any { it.version == "v3" })
        assertTrue(afterFirst.any { it.version == "v1" })
        val second = listOf(PatchBundleChangelogEntry("v4", "Second backup", 40L,
            "https://github.com/group/patches/releases/tag/v4"))
        assertTrue(imported.restore(identity, second, 20))
        val afterSecond = BundleChangelogStore(importedDirectory).read(identity)
        assertTrue(afterSecond.any { it.version == "v3" })
        assertTrue(afterSecond.any { it.version == "v4" })
    }

    @Test fun pinnedJsonSidecarCanReplacePreparedGraphqlAlias() {
        val directory = temp.newFolder()
        ExternalBundleMetadataStore.writeMigration(directory, pinnedMetadata(), 7,
            legacyEndpoint, migratedEndpoint)
        pinJson(directory)
        val ownerIdentity =
            "$legacyEndpoint|history|owner=group|repo=patches|prerelease=false"
        val targetIdentity =
            "$migratedEndpoint|history|owner=group|repo=patches|prerelease=false"
        val initial = listOf(PatchBundleChangelogEntry("v1", "Migrated notes", 10L))
        directory.resolve("changelog_history.json").writeText(
            """{"identity":"$ownerIdentity","migratedIdentity":"$targetIdentity","entries":${Json.encodeToString(initial)}}"""
        )
        val pinned = listOf(PatchBundleChangelogEntry("v2", "Pinned notes", 20L,
            "https://github.com/group/patches/releases/tag/v2"))
        val identity = "$legacyEndpoint|history|channel=RELEASE"
        val store = BundleChangelogStore(directory)
        store.write(identity, pinned)
        assertEquals(pinned, BundleChangelogStore(directory).read(identity))
        assertEquals(pinned, store.read(ownerIdentity))
    }

    @Test fun pinnedExplicitVersionLegacyJsonKeepsHistory() {
        for (sidecarPrerelease in listOf(null, true, false)) {
            val directory = temp.newFolder()
            val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/group/patches/v2"
            val identity = "$endpoint|history|channel=RELEASE"
            ExternalBundleMetadataStore.write(directory,
                pinnedMetadata().copy(isPrerelease = sidecarPrerelease))
            pinJson(directory)
            val store = BundleChangelogStore(directory)
            val synced = listOf(PatchBundleChangelogEntry("v2", "Synced notes", 20L,
                "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true))
            store.write(identity, synced)
            assertEquals("prerelease=$sidecarPrerelease", synced, store.read(identity))
            assertEquals("reopen=$sidecarPrerelease", synced, BundleChangelogStore(directory).read(identity))
            val backup = listOf(PatchBundleChangelogEntry("v3", "Backup notes", 30L,
                "https://github.com/group/patches/releases/tag/v3", hasReleaseBody = true))
            assertTrue("restore=$sidecarPrerelease", store.restore(identity, backup, 20))
            assertEquals("restored=$sidecarPrerelease", backup, BundleChangelogStore(directory).read(identity))
        }
    }

    @Test fun pinnedAnyChannelLegacyJsonKeepsHistory() {
        for (sidecarPrerelease in listOf(false, true, null)) {
            val directory = temp.newFolder()
            val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v3/bundle" +
                "?source_url=https%3A%2F%2Fgithub.com%2Fgroup%2Fpatches&version=latest&channel=any"
            val identity = "$endpoint|history|channel=LATEST"
            ExternalBundleMetadataStore.write(directory,
                pinnedMetadata().copy(isPrerelease = sidecarPrerelease))
            pinJson(directory)
            val store = BundleChangelogStore(directory)
            val synced = listOf(PatchBundleChangelogEntry("v2", "Synced notes", 20L,
                "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true))
            store.write(identity, synced)
            assertEquals("prerelease=$sidecarPrerelease", synced, store.read(identity))
            assertEquals("reopen=$sidecarPrerelease", synced, BundleChangelogStore(directory).read(identity))
            val backup = listOf(PatchBundleChangelogEntry("v3", "Backup notes", 30L,
                "https://github.com/group/patches/releases/tag/v3", hasReleaseBody = true))
            assertTrue("restore=$sidecarPrerelease", store.restore(identity, backup, 20))
            assertEquals("restored=$sidecarPrerelease", backup, BundleChangelogStore(directory).read(identity))
        }
    }

    @Test fun pinnedNumericLegacyJsonKeepsHistory() {
        for (path in listOf("/api/v1/bundle/42", "/bundles/id?id=42")) {
            for (sidecarPrerelease in listOf(null, true, false)) {
                val directory = temp.newFolder()
                val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}$path"
                val identity = "$endpoint|history|channel=RELEASE"
                ExternalBundleMetadataStore.write(directory,
                    pinnedMetadata().copy(isPrerelease = sidecarPrerelease))
                pinJson(directory)
                val store = BundleChangelogStore(directory)
                val synced = listOf(PatchBundleChangelogEntry("v2", "Synced notes", 20L,
                    "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true))
                store.write(identity, synced)
                assertEquals("$path prerelease=$sidecarPrerelease", synced, store.read(identity))
                assertEquals("$path reopen=$sidecarPrerelease", synced,
                    BundleChangelogStore(directory).read(identity))
                val backup = listOf(PatchBundleChangelogEntry("v3", "Backup notes", 30L,
                    "https://github.com/group/patches/releases/tag/v3", hasReleaseBody = true))
                assertTrue("$path restore=$sidecarPrerelease", store.restore(identity, backup, 20))
                assertEquals("$path restored=$sidecarPrerelease", backup,
                    BundleChangelogStore(directory).read(identity))
            }
        }
    }

    @Test fun migratedPathSidecarAllowsLaggingChannel() {
        val legacyPath = "https://${ExternalBundlesEndpoints.DEV_HOST}" +
            "/api/v2/bundle/group/patches/latest?channel=prerelease"
        val target = requireNotNull(discoveryRegistryMigration(requireNotNull(legacyDiscoveryEndpoint(legacyPath)))).endpoint
        for (identityEndpoint in listOf(legacyPath, target)) {
            val directory = temp.newFolder()
            ExternalBundleMetadataStore.writeMigration(directory, pinnedMetadata(prerelease = true), 7,
                legacyPath, target)
            ExternalBundleMetadataStore.write(directory, pinnedMetadata(prerelease = false))
            val saved = requireNotNull(ExternalBundleMetadataStore.read(directory))
            assertEquals(false, saved.isPrerelease)
            assertEquals(target, saved.numericMigration?.registryEndpoint)
            pinJson(directory)
            val identity = "$identityEndpoint|history|channel=PRERELEASE"
            val store = BundleChangelogStore(directory)
            val synced = listOf(PatchBundleChangelogEntry("v2", "Synced notes", 20L,
                "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true))
            store.write(identity, synced)
            assertEquals(identityEndpoint, synced, store.read(identity))
            assertEquals(identityEndpoint, synced, BundleChangelogStore(directory).read(identity))
            val backup = listOf(PatchBundleChangelogEntry("v3", "Backup notes", 30L,
                "https://github.com/group/patches/releases/tag/v3", hasReleaseBody = true))
            assertTrue(identityEndpoint, store.restore(identity, backup, 20))
            assertEquals(identityEndpoint, backup, BundleChangelogStore(directory).read(identity))
        }
    }

    @Test fun pinnedLegacyJsonStillRejectsUnprovenSidecars() {
        val synced = listOf(PatchBundleChangelogEntry("v2", "Synced notes", 20L,
            "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true))
        val explicit = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/group/patches/v2"
        val explicitIdentity = "$explicit|history|channel=RELEASE"

        val foreign = temp.newFolder()
        ExternalBundleMetadataStore.write(foreign,
            pinnedMetadata(sourceUrl = "https://gitlab.com/group/patches"))
        pinJson(foreign)
        val foreignStore = BundleChangelogStore(foreign)
        foreignStore.write(explicitIdentity, synced)
        assertTrue(foreignStore.read(explicitIdentity).isEmpty())
        assertFalse(foreignStore.restore(explicitIdentity, synced, 20))

        val unpinned = temp.newFolder()
        ExternalBundleMetadataStore.write(unpinned, pinnedMetadata())
        val unpinnedStore = BundleChangelogStore(unpinned)
        unpinnedStore.write(explicitIdentity, synced)
        assertTrue(unpinnedStore.read(explicitIdentity).isEmpty())
        assertFalse(unpinnedStore.restore(explicitIdentity, synced, 20))

        val numericEndpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        val numericIdentity = "$numericEndpoint|history|channel=RELEASE"
        val mismatched = temp.newFolder()
        ExternalBundleMetadataStore.write(mismatched, pinnedMetadata().copy(bundleId = 99))
        pinJson(mismatched)
        val mismatchedStore = BundleChangelogStore(mismatched)
        mismatchedStore.write(numericIdentity, synced)
        assertTrue(mismatchedStore.read(numericIdentity).isEmpty())
        assertFalse(mismatchedStore.restore(numericIdentity, synced, 20))

        val wrongHost = temp.newFolder()
        ExternalBundleMetadataStore.write(wrongHost,
            pinnedMetadata().copy(apiHost = ExternalBundlesEndpoints.STABLE_HOST))
        pinJson(wrongHost)
        val wrongHostStore = BundleChangelogStore(wrongHost)
        wrongHostStore.write(numericIdentity, synced)
        assertTrue(wrongHostStore.read(numericIdentity).isEmpty())
        assertFalse(wrongHostStore.restore(numericIdentity, synced, 20))
    }

    @Test fun numericPinnedJsonKeepsSidecarPublisherBodies() {
        for (path in listOf("/api/v1/bundle/42", "/bundles/id?id=42")) {
            val directory = temp.newFolder()
            val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}$path"
            val identity = "$endpoint|history|channel=RELEASE"
            ExternalBundleMetadataStore.write(directory, pinnedMetadata())
            pinJson(directory)
            val store = BundleChangelogStore(directory)
            val publisher = PatchBundleChangelogEntry("v2", "Publisher body", 20L,
                "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true)
            val mirror = PatchBundleChangelogEntry("v1", "Mirror body", 10L,
                "https://github.com/mirror/files/releases/tag/v1", hasReleaseBody = true)
            val summary = PatchBundleChangelogEntry("v3", "Summary", 30L,
                "https://github.com/group/patches", hasReleaseBody = false)
            store.write(identity, listOf(publisher, mirror, summary))
            assertEquals(path, listOf(publisher, summary),
                BundleChangelogStore(directory).read(identity))
            val backupPublisher = PatchBundleChangelogEntry("v4", "Backup publisher body", 40L,
                "https://github.com/group/patches/releases/tag/v4", hasReleaseBody = true)
            val backupMirror = PatchBundleChangelogEntry("v5", "Backup mirror body", 50L,
                "https://github.com/mirror/files/releases/tag/v5", hasReleaseBody = true)
            assertTrue(path, store.restore(identity, listOf(backupPublisher, backupMirror), 20))
            val restored = BundleChangelogStore(directory).read(identity)
            assertTrue(path, restored.any { it == backupPublisher })
            assertTrue(path, restored.any { it == publisher })
            assertTrue(path, restored.any { it == summary })
            assertTrue(path, restored.none { it.version == "v5" || it.version == "v1" })
        }
    }

    @Test fun numericPinnedJsonRejectsForeignMirrorForGitLabSource() {
        val directory = temp.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        val identity = "$endpoint|history|channel=RELEASE"
        ExternalBundleMetadataStore.write(directory,
            pinnedMetadata(sourceUrl = "https://gitlab.com/group/patches"))
        pinJson(directory)
        val publisher = PatchBundleChangelogEntry("v2", "GitLab body", 20L,
            "https://gitlab.com/group/patches/-/releases/v2", hasReleaseBody = true)
        val mirror = PatchBundleChangelogEntry("v1", "GitHub mirror body", 10L,
            "https://github.com/mirror/files/releases/tag/v1", hasReleaseBody = true)
        val store = BundleChangelogStore(directory)
        store.write(identity, listOf(publisher, mirror))
        assertEquals(listOf(publisher), BundleChangelogStore(directory).read(identity))
    }

    @Test fun numericJsonWithoutSidecarProofStillDropsReleaseBodies() {
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        val identity = "$endpoint|history|channel=RELEASE"
        val publisher = PatchBundleChangelogEntry("v2", "Body", 20L,
            "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true)
        val summary = PatchBundleChangelogEntry("v3", "Summary", 30L, pageUrl = null, hasReleaseBody = false)
        for (proof in listOf("missing", "mismatch", "unpinned")) {
            val directory = temp.newFolder()
            when (proof) {
                "missing" -> pinJson(directory)
                "mismatch" -> {
                    ExternalBundleMetadataStore.write(directory, pinnedMetadata().copy(bundleId = 99))
                    pinJson(directory)
                }
                else -> ExternalBundleMetadataStore.write(directory, pinnedMetadata())
            }
            directory.resolve("changelog_history.json").writeText(Json.encodeToString(listOf(publisher, summary)))
            directory.resolve("changelog_history_identity.txt").writeText(identity)
            assertEquals(proof, listOf(summary), BundleChangelogStore(directory).read(identity))
        }
    }

    @Test fun publicBackupKeepsImportedReleaseAndLocalNotes() {
        val directory = temp.newFolder()
        val fresh = PatchBundleChangelogEntry("v3", "Fresh public body", 30L,
            "https://git.example.org/team/repo/-/releases/v3", hasReleaseBody = true, gitLabNotesPublic = true)
        val local = PatchBundleChangelogEntry("v2", "Local private note", 20L,
            "https://git.example.org/team/repo/-/releases/v2", gitLabNotesPublic = false)
        val store = BundleChangelogStore(directory)
        store.write(first, listOf(fresh, local), importedVersion = "v3")
        val stale = PatchBundleChangelogEntry("v3", "Stale public backup", 10L,
            "https://git.example.org/team/repo/-/releases/v3", hasReleaseBody = true, gitLabNotesPublic = true)
        val newer = PatchBundleChangelogEntry("v4", "New public backup", 40L,
            "https://git.example.org/team/repo/-/releases/v4", hasReleaseBody = true, gitLabNotesPublic = true)
        assertTrue(store.restore(first, listOf(stale, newer), 20))
        val expected = listOf(newer, fresh, local)
        assertEquals(expected, BundleChangelogStore(directory).read(first))
        assertTrue(directory.resolve("changelog_history.json").readText().contains("\"importedVersion\":\"v3\""))
        val retry = stale.copy(description = "Another stale backup", publishedAtMillis = 50L)
        assertFalse(store.restore(first, listOf(retry), 20))
        assertEquals(expected, BundleChangelogStore(directory).read(first))
    }

    @Test fun pinnedPublicBackupKeepsImportedReleaseAndPublisherIdentity() {
        val directory = temp.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        val identity = "$endpoint|history|channel=RELEASE"
        ExternalBundleMetadataStore.write(directory, pinnedMetadata())
        pinJson(directory)
        val fresh = PatchBundleChangelogEntry("v3", "Fresh publisher body", 30L,
            "https://github.com/group/patches/releases/tag/v3", hasReleaseBody = true, gitLabNotesPublic = true)
        val store = BundleChangelogStore(directory)
        store.write(identity, listOf(fresh), importedVersion = "v3")
        val stale = fresh.copy(description = "Stale public backup", publishedAtMillis = 10L)
        val mirror = PatchBundleChangelogEntry("v4", "Mirror public backup", 40L,
            "https://github.com/mirror/files/releases/tag/v4", hasReleaseBody = true, gitLabNotesPublic = true)
        val newer = PatchBundleChangelogEntry("v5", "New publisher backup", 50L,
            "https://github.com/group/patches/releases/tag/v5", hasReleaseBody = true, gitLabNotesPublic = true)
        assertTrue(store.restore(identity, listOf(stale, mirror, newer), 20))
        assertEquals(listOf(newer, fresh), BundleChangelogStore(directory).read(identity))
        assertTrue(BundleChangelogStore(directory).read(identity.replace("RELEASE", "PRERELEASE")).isEmpty())
    }

    @Test fun reverseMigrationHandoffRequiresExistingDiscoveryHistory() {
        val directory = temp.newFolder()
        val store = BundleChangelogStore(directory)
        val ownerIdentity = "$migratedEndpoint|history|owner=group|repo=patches|prerelease=false"
        val jsonIdentity = "$legacyEndpoint|history|channel=RELEASE"
        assertFalse(store.handOffDiscoveryHistory(ownerIdentity, jsonIdentity))
        assertTrue(store.read(jsonIdentity).isEmpty())
        store.write(ownerIdentity, notes)
        assertTrue(store.handOffDiscoveryHistory(ownerIdentity, jsonIdentity))
        assertEquals(notes, BundleChangelogStore(directory).read(jsonIdentity))
    }

    @Test fun reverseMigrationHandoffPreservesDiscoveryHistoryAcrossWritesAndBackups() {
        val directory = temp.newFolder()
        ExternalBundleMetadataStore.writeMigration(directory, pinnedMetadata(), 7,
            legacyEndpoint, migratedEndpoint)
        pinJson(directory)
        val ownerIdentity = "$migratedEndpoint|history|owner=group|repo=patches|prerelease=false"
        val jsonIdentity = "$legacyEndpoint|history|channel=RELEASE"
        val discovery = PatchBundleChangelogEntry("v2", "Discovery notes", 20L,
            "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true)
        val mirror = PatchBundleChangelogEntry("v1", "Mirror body", 10L,
            "https://github.com/mirror/files/releases/tag/v1", hasReleaseBody = true)
        val summary = PatchBundleChangelogEntry("v0", "Summary", 5L)
        val store = BundleChangelogStore(directory)
        store.write(ownerIdentity, listOf(discovery, mirror, summary))
        assertEquals(listOf(discovery, summary), store.read(ownerIdentity))
        assertTrue(store.handOffDiscoveryHistory(ownerIdentity, jsonIdentity))
        assertEquals(listOf(discovery, summary), BundleChangelogStore(directory).read(jsonIdentity))

        val fresh = PatchBundleChangelogEntry("v3", "Fresh notes", 30L,
            "https://github.com/group/patches/releases/tag/v3", hasReleaseBody = true)
        store.write(jsonIdentity, listOf(fresh, discovery, summary), importedVersion = "v3")
        assertEquals(listOf(fresh, discovery, summary), BundleChangelogStore(directory).read(jsonIdentity))
        val backup = PatchBundleChangelogEntry("v1", "Backup notes", 10L,
            "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true)
        assertTrue(store.restore(jsonIdentity, listOf(backup), 20))
        assertEquals(listOf(fresh, discovery, backup, summary),
            BundleChangelogStore(directory).read(jsonIdentity))
        assertFalse(store.restore(jsonIdentity, listOf(backup), 20))
        assertEquals(listOf(fresh, discovery, backup, summary),
            BundleChangelogStore(directory).read(jsonIdentity))
    }

    @Test fun reverseMigrationHandoffPreservesPublicDiscoveryHistoryAlongsideBackup() {
        val directory = temp.newFolder()
        ExternalBundleMetadataStore.writeMigration(directory, pinnedMetadata(), 7,
            legacyEndpoint, migratedEndpoint)
        pinJson(directory)
        val ownerIdentity = "$migratedEndpoint|history|owner=group|repo=patches|prerelease=false"
        val jsonIdentity = "$legacyEndpoint|history|channel=RELEASE"
        val discovery = PatchBundleChangelogEntry("v3", "Discovery public", 30L,
            "https://github.com/group/patches/releases/tag/v3", hasReleaseBody = true,
            gitLabNotesPublic = true)
        val store = BundleChangelogStore(directory)
        store.write(ownerIdentity, listOf(discovery))
        assertTrue(store.handOffDiscoveryHistory(ownerIdentity, jsonIdentity))
        val fresh = PatchBundleChangelogEntry("v4", "Fresh public", 40L,
            "https://github.com/group/patches/releases/tag/v4", hasReleaseBody = true,
            gitLabNotesPublic = true)
        store.write(jsonIdentity, listOf(fresh, discovery), importedVersion = "v4")
        val stale = PatchBundleChangelogEntry("v4", "Stale fresh backup", 10L,
            "https://github.com/group/patches/releases/tag/v4", hasReleaseBody = true,
            gitLabNotesPublic = true)
        val backup = PatchBundleChangelogEntry("v2", "Older public backup", 20L,
            "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true,
            gitLabNotesPublic = true)
        assertTrue(store.restore(jsonIdentity, listOf(stale, backup), 20))
        assertEquals(listOf(fresh, discovery, backup),
            BundleChangelogStore(directory).read(jsonIdentity))
    }

    @Test fun reverseMigrationHandoffToNumericLegacyAfterSidecarRemovalPreservesDiscoveryHistory() {
        for (path in listOf("/api/v1/bundle/42", "/bundles/id?id=42")) {
            val directory = temp.newFolder()
            val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}$path"
            ExternalBundleMetadataStore.writeMigration(directory, pinnedMetadata(), 7, endpoint, migratedEndpoint)
            pinJson(directory)
            val ownerIdentity = "$migratedEndpoint|history|owner=group|repo=patches|prerelease=false"
            val jsonIdentity = "$endpoint|history|channel=RELEASE"
            val backfill = PatchBundleChangelogEntry("v5", "Backfill body", 50L,
                pageUrl = null, hasReleaseBody = true)
            val page = PatchBundleChangelogEntry("v4", "GitHub page body", 40L,
                "https://github.com/group/patches/releases/tag/v4", hasReleaseBody = true)
            val summary = PatchBundleChangelogEntry("v3", "Summary", 30L,
                "https://github.com/group/patches", hasReleaseBody = false)
            val mirror = PatchBundleChangelogEntry("v2", "Mirror body", 20L,
                "https://github.com/mirror/files/releases/tag/v2", hasReleaseBody = true)
            val store = BundleChangelogStore(directory)
            store.write(ownerIdentity, listOf(backfill, page, summary, mirror))
            assertEquals(listOf(backfill, page, summary), store.read(ownerIdentity))
            ExternalBundleMetadataStore.clear(directory)
            assertTrue(path, store.handOffDiscoveryHistory(ownerIdentity, jsonIdentity))
            val handedOff = listOf(backfill, page, summary)
            assertEquals(path, handedOff, BundleChangelogStore(directory).read(jsonIdentity))

            val fresh = PatchBundleChangelogEntry("v6", "Fresh body", 60L,
                "https://github.com/group/patches/releases/tag/v6", hasReleaseBody = true)
            val merged = mergePatchBundleChangelogs(store.read(jsonIdentity), listOf(fresh), 20)
            assertEquals(path, listOf(fresh) + handedOff, merged)
            store.write(jsonIdentity, merged, importedVersion = "v6")
            assertEquals(path, merged, BundleChangelogStore(directory).read(jsonIdentity))

            val trimmed = mergePatchBundleChangelogs(emptyList(), merged, 20)
            store.write(jsonIdentity, trimmed)
            assertEquals(path, merged, BundleChangelogStore(directory).read(jsonIdentity))

            val backup = PatchBundleChangelogEntry("v1", "Backup body", 10L,
                "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true)
            val mirrorSummary = PatchBundleChangelogEntry("v0", "Mirror summary", 1L,
                "https://github.com/mirror/files", hasReleaseBody = false)
            assertTrue(path, store.restore(jsonIdentity, listOf(mirror, mirrorSummary, backup), 20))
            val restored = BundleChangelogStore(directory).read(jsonIdentity)
            assertEquals(path, listOf(fresh, backfill, page, summary, backup), restored)
            assertTrue(path, restored.none { it == mirror || it == mirrorSummary })
        }
    }

    @Test fun numericLegacyHandoffProofStaysScopedToExactIdentityAndSidecarProof() {
        val directory = temp.newFolder()
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        ExternalBundleMetadataStore.writeMigration(directory, pinnedMetadata(), 7, endpoint, migratedEndpoint)
        pinJson(directory)
        val ownerIdentity = "$migratedEndpoint|history|owner=group|repo=patches|prerelease=false"
        val jsonIdentity = "$endpoint|history|channel=RELEASE"
        val body = PatchBundleChangelogEntry("v2", "Publisher body", 20L,
            "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true)
        val store = BundleChangelogStore(directory)
        store.write(ownerIdentity, listOf(body))
        ExternalBundleMetadataStore.clear(directory)
        assertTrue(store.handOffDiscoveryHistory(ownerIdentity, jsonIdentity))
        assertEquals(listOf(body), BundleChangelogStore(directory).read(jsonIdentity))
        assertTrue(BundleChangelogStore(directory).read("$endpoint|history|channel=PRERELEASE").isEmpty())

        val foreign = pinnedMetadata(sourceUrl = "https://gitlab.com/group/patches")
        ExternalBundleMetadataStore.write(directory, foreign)
        assertTrue(BundleChangelogStore(directory).read(jsonIdentity).isEmpty())

        val plain = temp.newFolder()
        pinJson(plain)
        val plainStore = BundleChangelogStore(plain)
        plainStore.write(jsonIdentity, listOf(body))
        assertTrue(plainStore.read(jsonIdentity).isEmpty())
    }

    private fun numericMigrationEndpoint(endpoint: String, prerelease: Boolean?): String =
        requireNotNull(discoveryRegistryMigration(
            requireNotNull(legacyDiscoveryEndpoint(endpoint)),
            sourceUrl = "https://github.com/group/patches",
            isPrerelease = prerelease
        )).endpoint

    private fun pinnedSettings(channel: String): RepositoryBundleSettings {
        val selected = ReVancedAsset(
            "https://example.com/patches.rvp", LocalDateTime(2026, 1, 1, 0, 0),
            description = "Pinned", version = "v2"
        )
        return when (channel) {
            "LATEST" -> RepositoryBundleSettings(useLatest = true, useSpecificVersion = true, selectedVersion = selected)
            "PRERELEASE" -> RepositoryBundleSettings(usePrereleases = true, useSpecificVersion = true, selectedVersion = selected)
            else -> RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = selected)
        }
    }

    @Test fun channelScopedJsonReverseHandoffRetainsNumericHistoryAndRetiresOldChannel() {
        val rows = listOf(
            PatchBundleChangelogEntry("v8", "Backfill history", 8L, pageUrl = null, hasReleaseBody = true),
            PatchBundleChangelogEntry("v7", "GitHub page history", 7L,
                "https://github.com/group/patches/releases/tag/v7", hasReleaseBody = true),
            PatchBundleChangelogEntry("v6", "Summary history", 6L,
                "https://github.com/group/patches", hasReleaseBody = false),
            PatchBundleChangelogEntry("v5", "Mirror history", 5L,
                "https://github.com/mirror/files/releases/tag/v5", hasReleaseBody = true)
        )
        val retained = rows.take(3)
        val fresh = PatchBundleChangelogEntry("v9", "Fresh history", 9L,
            "https://github.com/group/patches/releases/tag/v9", hasReleaseBody = true)
        val backup = PatchBundleChangelogEntry("v1", "Backup history", 1L,
            "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true)
        val stale = PatchBundleChangelogEntry("v4", "Stale old channel", 4L,
            "https://github.com/group/patches/releases/tag/v4", hasReleaseBody = true)
        for (path in listOf("/api/v1/bundle/42", "/bundles/id?id=42")) {
            val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}$path"
            val otherEndpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}${path.replace("42", "43")}"
            for (channel in listOf("RELEASE", "PRERELEASE", "LATEST")) {
                val prerelease = when (channel) {
                    "RELEASE" -> false
                    "PRERELEASE" -> true
                    else -> null
                }
                val directory = temp.newFolder()
                val registry = numericMigrationEndpoint(endpoint, prerelease)
                ExternalBundleMetadataStore.writeMigration(directory,
                    pinnedMetadata().copy(isPrerelease = prerelease), 7, endpoint, registry)
                RepositoryBundleSettingsStore.write(directory, pinnedSettings(channel))
                val previousIdentity = "$registry|history|channel=$channel"
                val targetIdentity = "$endpoint|history|channel=$channel"
                val otherChannel = if (channel == "RELEASE") "PRERELEASE" else "RELEASE"
                val store = BundleChangelogStore(directory)
                store.write(previousIdentity, rows)
                assertEquals("$path $channel previous", retained,
                    BundleChangelogStore(directory).read(previousIdentity))
                ExternalBundleMetadataStore.clear(directory)
                assertTrue("$path $channel handoff",
                    store.handOffDiscoveryHistory(previousIdentity, targetIdentity))
                assertEquals("$path $channel target", retained,
                    BundleChangelogStore(directory).read(targetIdentity))
                assertEquals("$path $channel other channel", emptyList<PatchBundleChangelogEntry>(),
                    BundleChangelogStore(directory).read("$endpoint|history|channel=$otherChannel"))
                assertEquals("$path $channel other endpoint", emptyList<PatchBundleChangelogEntry>(),
                    BundleChangelogStore(directory).read("$otherEndpoint|history|channel=$channel"))

                val merged = mergePatchBundleChangelogs(store.read(targetIdentity), listOf(fresh), 20)
                store.write(targetIdentity, merged, importedVersion = "v9")
                assertEquals("$path $channel write", listOf(fresh) + retained,
                    BundleChangelogStore(directory).read(targetIdentity))

                val trimmed = mergePatchBundleChangelogs(emptyList(), merged, 20)
                store.write(targetIdentity, trimmed)
                assertEquals("$path $channel trim", merged,
                    BundleChangelogStore(directory).read(targetIdentity))

                val mirrorSummary = PatchBundleChangelogEntry("v0", "Mirror summary", 0L,
                    "https://github.com/mirror/files", hasReleaseBody = false)
                assertTrue("$path $channel restore",
                    store.restore(targetIdentity, listOf(rows[3], mirrorSummary, backup), 20))
                val restored = listOf(fresh) + retained + listOf(backup)
                assertEquals("$path $channel restore read", restored,
                    BundleChangelogStore(directory).read(targetIdentity))
                assertEquals("$path $channel cold reopen", restored,
                    BundleChangelogStore(directory).read(targetIdentity))

                store.write(previousIdentity, listOf(stale))
                assertEquals("$path $channel old writer blocked", restored,
                    BundleChangelogStore(directory).read(targetIdentity))
                store.write(previousIdentity.replace("channel=$channel", "channel=$otherChannel"), listOf(stale))
                assertEquals("$path $channel old other channel blocked", restored,
                    BundleChangelogStore(directory).read(targetIdentity))
            }
        }
        val credentialDirectory = temp.newFolder()
        val credentialEndpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        val credentialRegistry = numericMigrationEndpoint(credentialEndpoint, false)
        ExternalBundleMetadataStore.writeMigration(credentialDirectory,
            pinnedMetadata(), 7, credentialEndpoint, credentialRegistry)
        RepositoryBundleSettingsStore.write(credentialDirectory, pinnedSettings("RELEASE"))
        val previousCredential = "$credentialRegistry|history|channel=RELEASE|credential=token1"
        val targetCredential = "$credentialEndpoint|history|channel=RELEASE|credential=token1"
        val credentialStore = BundleChangelogStore(credentialDirectory)
        credentialStore.write(previousCredential, rows)
        assertEquals(retained, BundleChangelogStore(credentialDirectory).read(previousCredential))
        ExternalBundleMetadataStore.clear(credentialDirectory)
        assertTrue(credentialStore.handOffDiscoveryHistory(previousCredential, targetCredential))
        assertEquals(retained, BundleChangelogStore(credentialDirectory).read(targetCredential))
        assertTrue(BundleChangelogStore(credentialDirectory).read(
            "$credentialEndpoint|history|channel=RELEASE").isEmpty())
        credentialStore.write(previousCredential, listOf(stale))
        assertEquals(retained, BundleChangelogStore(credentialDirectory).read(targetCredential))
    }

    @Test fun channelScopedJsonHandoffRejectsMismatchedSidecarsAndArbitraryScopes() {
        val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42"
        val registry = numericMigrationEndpoint(endpoint, false)
        val previousIdentity = "$registry|history|channel=RELEASE"
        val targetIdentity = "$endpoint|history|channel=RELEASE"
        val body = PatchBundleChangelogEntry("v2", "Publisher body", 20L,
            "https://github.com/group/patches/releases/tag/v2", hasReleaseBody = true)
        val summary = PatchBundleChangelogEntry("v1", "Summary", 10L,
            pageUrl = null, hasReleaseBody = false)
        val rows = listOf(body, summary)

        val mismatched = temp.newFolder()
        ExternalBundleMetadataStore.writeMigration(mismatched, pinnedMetadata(), 7, endpoint, registry)
        RepositoryBundleSettingsStore.write(mismatched, pinnedSettings("RELEASE"))
        val mismatchedStore = BundleChangelogStore(mismatched)
        mismatchedStore.write(previousIdentity, rows)
        assertEquals(rows, BundleChangelogStore(mismatched).read(previousIdentity))
        ExternalBundleMetadataStore.write(mismatched,
            pinnedMetadata(sourceUrl = "https://gitlab.com/mirror/patches"))
        val mismatchedHistory = mismatched.resolve("changelog_history.json")
        val mismatchedBefore = mismatchedHistory.readBytes()
        assertFalse(mismatchedStore.handOffDiscoveryHistory(previousIdentity, targetIdentity))
        assertTrue("invalid sidecar rewrote history",
            mismatchedBefore.contentEquals(mismatchedHistory.readBytes()))
        assertTrue(mismatchedStore.read(targetIdentity).isEmpty())
        val otherTarget = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/43|history|channel=RELEASE"
        assertFalse(mismatchedStore.handOffDiscoveryHistory(previousIdentity, otherTarget))
        assertTrue(mismatchedBefore.contentEquals(mismatchedHistory.readBytes()))
        assertTrue(mismatchedStore.read(otherTarget).isEmpty())
        ExternalBundleMetadataStore.clear(mismatched)

        val valid = temp.newFolder()
        ExternalBundleMetadataStore.writeMigration(valid, pinnedMetadata(), 7, endpoint, registry)
        RepositoryBundleSettingsStore.write(valid, pinnedSettings("RELEASE"))
        val store = BundleChangelogStore(valid)
        store.write(previousIdentity, rows)
        ExternalBundleMetadataStore.clear(valid)
        assertTrue(store.handOffDiscoveryHistory(previousIdentity, targetIdentity))
        assertEquals(rows, BundleChangelogStore(valid).read(targetIdentity))
        assertEquals(emptyList<PatchBundleChangelogEntry>(),
            BundleChangelogStore(valid).read("$endpoint|history|channel=PRERELEASE"))
        assertEquals(emptyList<PatchBundleChangelogEntry>(),
            BundleChangelogStore(valid).read("https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/43|history|channel=RELEASE"))
        ExternalBundleMetadataStore.write(valid,
            pinnedMetadata(sourceUrl = "https://gitlab.com/mirror/patches"))
        assertEquals("invalid sidecar drops publisher bodies", listOf(summary),
            store.read(targetIdentity))
        ExternalBundleMetadataStore.clear(valid)
        assertEquals("proof restored after sidecar removal", rows,
            BundleChangelogStore(valid).read(targetIdentity))

        val arbitrary = temp.newFolder()
        val arbitraryIdentity = "https://mirror.example/unregistered/api/v1/bundle/7|history|channel=RELEASE"
        val arbitraryStore = BundleChangelogStore(arbitrary)
        arbitraryStore.write(arbitraryIdentity, rows)
        assertEquals(rows, BundleChangelogStore(arbitrary).read(arbitraryIdentity))
        val arbitraryHistory = arbitrary.resolve("changelog_history.json")
        val arbitraryBefore = arbitraryHistory.readBytes()
        assertFalse(arbitraryStore.handOffDiscoveryHistory(arbitraryIdentity, targetIdentity))
        assertTrue("arbitrary mirror rewrote history",
            arbitraryBefore.contentEquals(arbitraryHistory.readBytes()))
        assertTrue(arbitraryStore.read(targetIdentity).isEmpty())
        val arbitraryRecord = Json.parseToJsonElement(arbitraryHistory.readText()).jsonObject
        assertEquals(JsonNull, arbitraryRecord["discoveryPublisherProof"])
        assertEquals(JsonNull, arbitraryRecord["retiredEndpoint"])

        val wrongChannel = temp.newFolder()
        val wrongIdentity = "$registry|history|channel=PRERELEASE"
        val wrongTarget = "$endpoint|history|channel=PRERELEASE"
        val wrongStore = BundleChangelogStore(wrongChannel)
        wrongStore.write(wrongIdentity, rows)
        assertEquals(rows, BundleChangelogStore(wrongChannel).read(wrongIdentity))
        val wrongHistory = wrongChannel.resolve("changelog_history.json")
        val wrongBefore = wrongHistory.readBytes()
        assertFalse(wrongStore.handOffDiscoveryHistory(wrongIdentity, wrongTarget))
        assertTrue("wrong channel rewrote history",
            wrongBefore.contentEquals(wrongHistory.readBytes()))
        assertTrue(wrongStore.read(wrongTarget).isEmpty())
        val wrongRecord = Json.parseToJsonElement(wrongHistory.readText()).jsonObject
        assertEquals(JsonNull, wrongRecord["discoveryPublisherProof"])
        assertEquals(JsonNull, wrongRecord["retiredEndpoint"])
    }

    @Test fun numericMigrationSidecarAllowsRegistryBundleIdDriftAcrossHistoryLifecycle() {
        val rows = listOf(
            PatchBundleChangelogEntry("v8", "Backfill history", 8L, pageUrl = null, hasReleaseBody = true),
            PatchBundleChangelogEntry("v7", "GitHub page history", 7L,
                "https://github.com/group/patches/releases/tag/v7", hasReleaseBody = true),
            PatchBundleChangelogEntry("v6", "Summary history", 6L,
                "https://github.com/group/patches", hasReleaseBody = false),
            PatchBundleChangelogEntry("v5", "Mirror history", 5L,
                "https://github.com/mirror/files/releases/tag/v5", hasReleaseBody = true)
        )
        val retained = rows.take(3)
        val fresh = PatchBundleChangelogEntry("v9", "Fresh history", 9L,
            "https://github.com/group/patches/releases/tag/v9", hasReleaseBody = true)
        val targetFresh = PatchBundleChangelogEntry("v10", "New target history", 10L,
            "https://github.com/group/patches/releases/tag/v10", hasReleaseBody = true)
        val backup = PatchBundleChangelogEntry("v1", "Backup history", 1L,
            "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true)
        val stale = PatchBundleChangelogEntry("v4", "Stale old registry", 4L,
            "https://github.com/group/patches/releases/tag/v4", hasReleaseBody = true)
        for (path in listOf("/api/v1/bundle/42", "/bundles/id?id=42")) {
            val endpoint = "https://${ExternalBundlesEndpoints.DEV_HOST}$path"
            val registry = numericMigrationEndpoint(endpoint, false)
            val previousIdentity = "$registry|history|channel=RELEASE"
            val targetIdentity = "$endpoint|history|channel=RELEASE"
            for ((initialBundle, nextBundle) in listOf(123 to 567, 567 to 123)) {
                for (clearBeforeHandoff in listOf(false, true)) {
                    val directory = temp.newFolder()
                    ExternalBundleMetadataStore.writeMigration(directory,
                        pinnedMetadata().copy(bundleId = initialBundle), 7, endpoint, registry)
                    RepositoryBundleSettingsStore.write(directory, pinnedSettings("RELEASE"))
                    val store = BundleChangelogStore(directory)
                    store.write(previousIdentity, rows)
                    assertEquals("$path $initialBundle initial", retained,
                        BundleChangelogStore(directory).read(previousIdentity))
                    val merged = mergePatchBundleChangelogs(store.read(previousIdentity), listOf(fresh), 20)
                    store.write(previousIdentity, merged, importedVersion = "v9")
                    val preHandoff = listOf(fresh) + retained
                    assertEquals("$path $initialBundle merge", preHandoff,
                        BundleChangelogStore(directory).read(previousIdentity))
                    if (clearBeforeHandoff) ExternalBundleMetadataStore.clear(directory)
                    assertTrue("$path $initialBundle handoff $clearBeforeHandoff",
                        store.handOffDiscoveryHistory(previousIdentity, targetIdentity))
                    assertEquals("$path $initialBundle target", preHandoff,
                        BundleChangelogStore(directory).read(targetIdentity))
                    if (!clearBeforeHandoff) {
                        ExternalBundleMetadataStore.writeMigration(directory,
                            pinnedMetadata().copy(bundleId = nextBundle), 7, endpoint, registry)
                        assertEquals("$path $initialBundle drifted sidecar", preHandoff,
                            BundleChangelogStore(directory).read(targetIdentity))
                    }
                    val targetMerged = mergePatchBundleChangelogs(listOf(targetFresh), preHandoff, 20)
                    store.write(targetIdentity, targetMerged, importedVersion = "v9")
                    assertEquals("$path $initialBundle target write", listOf(targetFresh) + preHandoff,
                        BundleChangelogStore(directory).read(targetIdentity))
                    assertTrue("$path $initialBundle restore",
                        store.restore(targetIdentity, listOf(backup, rows[3]), 20))
                    val restored = listOf(targetFresh) + preHandoff + listOf(backup)
                    assertEquals("$path $initialBundle restore read", restored,
                        BundleChangelogStore(directory).read(targetIdentity))
                    assertEquals("$path $initialBundle cold reopen", restored,
                        BundleChangelogStore(directory).read(targetIdentity))
                    store.write(previousIdentity, listOf(stale))
                    assertEquals("$path $initialBundle old writer blocked", restored,
                        BundleChangelogStore(directory).read(targetIdentity))
                }
            }
        }
    }

    @Test fun namedLegacyReverseHandoffRetiresOwnerAndChannelWriters() {
        val rows = listOf(
            PatchBundleChangelogEntry("v8", "Backfill history", 8L, pageUrl = null, hasReleaseBody = true),
            PatchBundleChangelogEntry("v7", "GitHub page history", 7L,
                "https://github.com/group/patches/releases/tag/v7", hasReleaseBody = true),
            PatchBundleChangelogEntry("v6", "Summary history", 6L,
                "https://github.com/group/patches", hasReleaseBody = false),
            PatchBundleChangelogEntry("v5", "Mirror history", 5L,
                "https://github.com/mirror/files/releases/tag/v5", hasReleaseBody = true)
        )
        val retained = rows.take(3)
        val stale = PatchBundleChangelogEntry("v4", "Stale old writer", 4L,
            "https://github.com/group/patches/releases/tag/v4", hasReleaseBody = true)
        val fresh = PatchBundleChangelogEntry("v9", "Fresh target history", 9L,
            "https://github.com/group/patches/releases/tag/v9", hasReleaseBody = true)
        val namedTargets = listOf(
            "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/group/patches/latest",
            "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v2/bundle/group/patches/latest?channel=stable"
        )
        for (namedLegacy in namedTargets) {
            val registry = requireNotNull(discoveryRegistryMigration(
                requireNotNull(legacyDiscoveryEndpoint(namedLegacy))
            )).endpoint
            for (scope in listOf("owner", "channel")) {
                val previousIdentity = if (scope == "owner")
                    "$registry|history|owner=group|repo=patches|prerelease=false"
                else "$registry|history|channel=RELEASE"
                val targetIdentity = "$namedLegacy|history|channel=RELEASE"
                val directory = temp.newFolder()
                ExternalBundleMetadataStore.writeMigration(directory, pinnedMetadata(), 7,
                    namedLegacy, registry)
                RepositoryBundleSettingsStore.write(directory, pinnedSettings("RELEASE"))
                val store = BundleChangelogStore(directory)
                store.write(previousIdentity, rows)
                assertEquals("$namedLegacy $scope initial", retained,
                    BundleChangelogStore(directory).read(previousIdentity))
                ExternalBundleMetadataStore.clear(directory)
                assertTrue("$namedLegacy $scope handoff",
                    store.handOffDiscoveryHistory(previousIdentity, targetIdentity))
                assertEquals("$namedLegacy $scope target", retained,
                    BundleChangelogStore(directory).read(targetIdentity))
                val record = Json.parseToJsonElement(
                    directory.resolve("changelog_history.json").readText()
                ).jsonObject
                assertEquals("$namedLegacy $scope retired", JsonPrimitive(registry),
                    record["retiredEndpoint"])
                store.write(previousIdentity, listOf(stale))
                assertEquals("$namedLegacy $scope stale write blocked", retained,
                    BundleChangelogStore(directory).read(targetIdentity))
                store.write(previousIdentity, emptyList())
                assertEquals("$namedLegacy $scope empty stale write blocked", retained,
                    BundleChangelogStore(directory).read(targetIdentity))
                val merged = mergePatchBundleChangelogs(store.read(targetIdentity), listOf(fresh), 20)
                store.write(targetIdentity, merged, importedVersion = "v9")
                assertEquals("$namedLegacy $scope valid target write", listOf(fresh) + retained,
                    BundleChangelogStore(directory).read(targetIdentity))
            }
        }
    }

    @Test fun handOffRejectsInvalidProofWithoutRewritingTargetRecord() {
        val existing = PatchBundleChangelogEntry("v1", "Existing target", 10L,
            pageUrl = null, hasReleaseBody = false)
        val registryStable = numericMigrationEndpoint(
            "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42", false
        )
        val namedLegacy = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/group/patches/latest"
        val records = listOf(
            Triple("https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/42|history|channel=RELEASE",
                "https://mirror.example/unregistered/api/v1/bundle/7|history|channel=RELEASE",
                "https://mirror.example/unregistered/api/v1/bundle/7"),
            Triple("$namedLegacy|history|channel=RELEASE",
                "$registryStable|history|channel=PRERELEASE",
                registryStable)
        )
        for ((targetIdentity, previousIdentity, previousEndpoint) in records) {
            val directory = temp.newFolder()
            val history = directory.resolve("changelog_history.json")
            history.writeText(
                """{"identity":"$targetIdentity","entries":${Json.encodeToString(listOf(existing))},"migratedIdentity":"$previousIdentity","retiredEndpoint":"$previousEndpoint","discoveryPublisherProof":"$registryStable|history|channel=RELEASE"}"""
            )
            val before = history.readBytes()
            val store = BundleChangelogStore(directory)
            assertEquals("$targetIdentity existing", listOf(existing), store.read(targetIdentity))
            assertFalse("$targetIdentity proof rejection",
                store.handOffDiscoveryHistory(previousIdentity, targetIdentity))
            assertTrue("$targetIdentity history rewritten",
                before.contentEquals(history.readBytes()))
            val record = Json.parseToJsonElement(history.readText()).jsonObject
            assertEquals("$targetIdentity proof kept",
                JsonPrimitive("$registryStable|history|channel=RELEASE"),
                record["discoveryPublisherProof"])
            assertEquals("$targetIdentity retirement kept", JsonPrimitive(previousEndpoint),
                record["retiredEndpoint"])
            assertEquals("$targetIdentity entries kept", listOf(existing), store.read(targetIdentity))
        }
    }
}
