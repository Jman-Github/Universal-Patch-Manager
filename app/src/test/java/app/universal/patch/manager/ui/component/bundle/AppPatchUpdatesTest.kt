package app.universal.patch.manager.ui.component.bundle

import app.universal.patch.manager.domain.bundles.AppliedChangelogSource
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.patcher.patch.CompatiblePackage
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInfo
import java.nio.file.Files
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertEquals

class AppPatchUpdatesTest {
    private val subject = AppChangelogSubject(
        "com.google.android.youtube", setOf("YouTube"), setOf("Hide ads"), setOf("YouTube Music")
    )
    private val change = "- **YouTube:** fixed playback"
    private val peer = "- **YouTube Music - Hide ads:** changed playback"

    @Test fun subjectKeepsAliasesAndResolvesPeerLabels() {
        val dir = Files.createTempDirectory("app-patch-updates").toFile()
        try {
            val source = JsonPatchBundle(
                "Remote", 7, null, null, null, null, null, dir, "https://example.test/7", false, true, null, true
            )
            val page = AppliedChangelogSource(source, true, mapOf("ads" to setOf("Hide ads")))
            val music = "com.google.android.apps.youtube.music"
            val patch = PatchInfo("Unused", null, true, null, null).copy(
                compatiblePackages = persistentListOf(CompatiblePackage(music, null))
            )
            val info = PatchBundleInfo.Global("Live", null, 7, PatchBundleType.MORPHE, true, listOf(patch))
            val labels = mapOf(subject.packageName to "YouTube", music to "YouTube Music")
            val actual = page.updateSubject(
                subject.packageName, "custom.player", "20", null, "Player", labels, mapOf(7 to info), emptyList()
            )
            assertEquals(subject.copy(
                appNames = setOf("Player", "YouTube"), patchNames = setOf("ads", "Hide ads"),
                otherAppNames = setOf(music, "YouTube Music"), currentPackageName = "custom.player"
            ), actual)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun returnsOnlyMissedChangesNewestFirstEvenWhenTheLatestIsUnrelated() {
        val earlier = PatchBundleChangelogEntry("v1.9", change, publishedAtMillis = 200)
        val later = PatchBundleChangelogEntry("1.10", "- **Shared - Hide ads:** fixed", publishedAtMillis = 100)
        val history = listOf(
            earlier, PatchBundleChangelogEntry("V2", peer), later,
            earlier.copy(version = "v1.8"), earlier.copy(version = "1.7"),
            earlier.copy(version = "2.1"), earlier.copy(version = "nightly")
        )
        assertEquals(listOf(later, earlier), relevantPatchReleases(history, "V1.8", "2.0", subject))
    }

    @Test fun currentReleasePreservesMetadataButShowsOnlySanitizedMatches() {
        val release = PatchBundleChangelogEntry(
            "v2.0", "<details>$change\n$peer\n</details>", 42, "https://example.test/v2", true, false
        )
        assertEquals(
            listOf(release.copy(description = change)),
            relevantPatchReleases(listOf(release), "2.0-dev.3", "2.0", subject)
        )
    }

    @Test fun noFullNotesFallbackForPeersGenericNotesOrCode() {
        val history = listOf(peer, "- Updated dependencies", "```\n$change\n```", "").mapIndexed { index, body ->
            PatchBundleChangelogEntry("1.$index", body)
        }
        assertEquals(emptyList(), relevantPatchReleases(history, "0.9", "1.3", subject))
    }

    @Test fun unknownBoundsDowngradesAndRebuildsDoNotShowAnUpdate() {
        val history = listOf(PatchBundleChangelogEntry("1.0+build.2", change))
        for (unknown in listOf(null, " ", "nightly")) {
            assertEquals(emptyList(), relevantPatchReleases(history, unknown, "1", subject))
            assertEquals(emptyList(), relevantPatchReleases(history, "0.9", unknown, subject))
        }
        for (installed in listOf("V1", "1.0+build.1", "2")) {
            assertEquals(emptyList(), relevantPatchReleases(history, installed, "v1.0+build.2", subject))
        }
    }
}
