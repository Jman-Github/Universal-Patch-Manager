package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BundleReleasePrivacyTest {
    private val registry = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}/api/v3/bundle?source_url=https%3A%2F%2Fgithub.com%2Fa%2Fb&version=latest"

    @Test fun gitLabLatestAssetKeepsTheWholePermalinkButNotDownloadParameters() {
        val releases = "https://forge.example:9443/team/project/-/releases"
        val latest = "$releases/permalink/latest"
        assertEquals(latest, releasePageFromArtifact("$latest/downloads/bin/patches.rvp?signature=fixture#view"))
        assertEquals(latest, releasePageFromArtifact(latest))
        assertEquals("$releases/permalink", releasePageFromArtifact("$releases/permalink/downloads/bin/file.mpp"))
    }

    @Test fun gitLabApiArtifactsKeepTheExactTagAndProjectButNotDownloadParameters() {
        val origin = "https://forge.example:9443"
        val api = "$origin/api/v4/projects/team%2Fsub%2Frepo/releases"
        val releases = "$origin/team/sub/repo/-/releases"
        for (tag in listOf("v1.0", "release%2Fbeta", "permalink/latest", "tag", "download")) {
            assertEquals("$releases/$tag", releasePageFromArtifact("$api/$tag/downloads/bin/manifest.json?signature=fixture#view"))
        }
    }

    @Test fun gitLabApiLinksNeverGuessAProjectOrTreatFilesAsReleases() {
        val projects = "https://gitlab.com/api/v4/projects"
        assertNull(releasePageFromArtifact("$projects/42/releases/v1/downloads/file.mpp"))
        assertNull(releasePageFromArtifact("$projects/42/releases/tag/downloads/file.mpp"))
        assertNull(releasePageFromArtifact("$projects/team%2Frepo/repository/files/manifest.json/raw?ref=main"))
        assertNull(releasePageFromArtifact("https://user@gitlab.com/api/v4/projects/a%2Fb/releases/v1/downloads/a.mpp"))
    }

    @Test fun directAndLocalBundlesDoNotConsultTheCatalog() = runBlocking {
        for (endpoint in listOf(null, "https://git.example/team/app/-/raw/main/bundle.json", registry.replace("/api/", ":8443/api/"))) {
            var called = false
            assertNull(lookupCatalogReleasePage(endpoint, "https://cdn.example/file?signature=fixture") { called = true; "unexpected" })
            assertFalse(called)
        }
    }

    @Test fun registryBundlesCanUseHistoryWithoutForwardingTemporaryDownloadCredentials() = runBlocking {
        val clean = "https://cdn.example/archive/bundle.mpp"
        for ((artifact, expected) in listOf(clean to clean, "$clean?signature=fixture" to null, "$clean#fragment" to null,
            "https://user@cdn.example/archive/bundle.mpp" to null)) {
            assertEquals("history", lookupCatalogReleasePage(registry, artifact) { passed ->
                assertEquals(expected, passed); "history"
            })
        }
    }
}
