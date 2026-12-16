package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.bundles.mergePatchBundleChangelogs
import app.universal.patch.manager.ui.viewmodel.PatchBundleSnapshot
import app.universal.patch.manager.ui.viewmodel.withoutSignedGitLabLinks
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
}
