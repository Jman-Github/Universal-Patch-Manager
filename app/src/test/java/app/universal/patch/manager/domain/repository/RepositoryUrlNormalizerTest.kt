package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.network.service.bundleEndpointForExport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RepositoryUrlNormalizerTest {
    @Test
    fun rejectsHttpGitLabImportsBeforeManifestRewrites() {
        val message = "GitLab bundle URLs must use HTTPS."
        for (input in listOf(
            "http://gitlab.com/group/patches",
            "http://gitlab.com:9080/group/patches/-/blob/main/patches.json",
            "http://gitlab.com/api/v4/projects/123/repository/files/dir%2Fpatches.json/raw?ref=main",
            "http://git.example:9080/group/subgroup/patches",
            "http://git.example:9080/group/patches/%2D/raw/main/patches.json",
            "http://git.example:9080/api/v4/projects/team%2Frepo/releases/v1/downloads/patches.json",
        )) {
            val failure = assertFailsWith<IllegalArgumentException>(input) {
                validatedGitLabImportUri(input, io.ktor.http.Url(input)) { message }
            }
            assertEquals(message, failure.message, input)
        }
    }

    @Test
    fun gitLabImportValidationPreservesHttpsOriginsAndIgnoresOtherHosts() {
        fun validate(input: String) = validatedGitLabImportUri(input, io.ktor.http.Url(input)) {
            error("Unexpected rejection of $input")
        }
        for (origin in listOf("https://gitlab.com:9443", "https://git.example:8443")) {
            val input = "$origin/team/patches/-/raw/main/patches.json?download=1"
            assertEquals(java.net.URI(input), validate(input))
        }
        assertNull(validate("http://github.com/team/patches"))
        assertNull(validate("http://forge.example/team/patches/raw/branch/main/patches.json"))
        assertNull(validate("http://example.org/files/patches.json"))
    }

    @Test
    fun directJsonImportsKeepNondefaultPortsButForgeRewritesDoNot() {
        val path = "/patches/index.json"
        for (authority in listOf("patches.example:9443", "[::1]:9443")) {
            val url = io.ktor.http.Url("https://$authority$path?channel=dev#view")
            assertEquals("https://$authority$path?channel=dev", normalizedJsonManifestUrl(url, url.host, path, null))
        }
        val github = io.ktor.http.Url("https://github.com:8443/team/project/blob/main/index.json")
        assertEquals("https://raw.githubusercontent.com/team/project/main/index.json",
            normalizedJsonManifestUrl(github, "raw.githubusercontent.com", "/team/project/main/index.json", null))
    }

    @Test
    fun normalizesGitHubRepositoryReleasesPage() {
        assertEquals(
            "https://raw.githubusercontent.com/rushiranpise/morphe-patches/HEAD/patches-bundle.json",
            gitHubRepositoryManifestUrl(
                listOf("rushiranpise", "morphe-patches", "releases")
            )
        )
    }

    @Test
    fun doesNotTreatSpecificGitHubReleaseAsRepositoryPage() {
        assertNull(
            gitHubRepositoryManifestUrl(
                listOf("owner", "patches", "releases", "tag", "v1.0.0")
            )
        )
        assertNull(
            gitHubRepositoryManifestUrl(
                listOf("owner", "patches", "releases", "download", "v1.0.0", "bundle.mpp")
            )
        )
    }

    @Test
    fun preservesGitLabApiManifestsWithoutRewritingThemAsRepositoryRoots() {
        for (origin in listOf("https://gitlab.com", "https://git.example:9443")) {
            val project = "$origin/api/v4/projects/team%2Frepo"
            val manifest = "$project/repository/files/manifests%2Fpatches.json/raw?ref=feature%2Ftv"
            assertEquals(manifest, gitLabProjectApiManifestUrl(java.net.URI("$manifest#fragment")))
            assertNull(gitLabProjectApiManifestUrl(java.net.URI(manifest.replace(".json", ".bin"))))
            assertNull(gitLabProjectApiManifestUrl(java.net.URI(manifest.replace("://", "://user@"))))
            val release = "$project/releases/v1/downloads/manifest.json"
            assertEquals(release, gitLabProjectApiManifestUrl(java.net.URI(release)))
        }
    }

    @Test
    fun validatesEncodedGitLabManifestFilenamesWithoutRewritingTheUrl() {
        fun normalize(input: String) = validatedGitLabImportUri(input, io.ktor.http.Url(input)) {
            "GitLab bundle URLs must use HTTPS."
        }?.let(::gitLabProjectApiManifestUrl)

        val files = "https://git.example:9443/api/v4/projects/team%2Frepo/repository/files"
        val manifest = "$files/manifests%2Fpatches%2Ejson/raw?ref=main"
        assertEquals(manifest, normalize("$manifest#fragment"))
        val encoded = "$files/manifests%2Fbuild+tv%2e%4A%53%4F%4E/raw?ref=feature%2Ftv"
        assertEquals(encoded, normalize(encoded))
        assertNull(normalize(manifest.replace("%2Ejson", "%252Ejson")))
        assertNull(normalize(manifest.replace("%2Ejson", "%2Ejson%2Fbundle.bin")))
        val splitPath = manifest.replace("manifests%2F", "manifests/")
        assertNull(gitLabProjectApiManifestUrl(java.net.URI(splitPath)))
        // A ref selector is valid only on a well-formed Files API route.
        assertFailsWith<IllegalArgumentException> { normalize(splitPath) }
        assertFailsWith<IllegalArgumentException> { normalize(manifest.replace("://", "://user@")) }
        assertFailsWith<IllegalArgumentException> { normalize("$manifest&private%5Ftoken=invalid") }
    }

    @Test fun gitLabManifestsAcceptOnlyDurableSelectorsAndStripOldSignaturesOnExport() {
        fun validate(input: String) = validatedGitLabImportUri(input, io.ktor.http.Url(input)) { "HTTPS required" }
        val api = "https://git.example/api/v4/projects/123/repository/files/index.json/raw?ref=feat%2Ftv&lfs=true"
        val raw = "https://gitlab.com/team/patches/-/raw/feat%2Ftv/index.json?ref_type=heads"
        for (url in listOf(api, raw)) {
            assertEquals(java.net.URI(url), validate(url))
            assertEquals(url, url.bundleEndpointForExport())
            for (suffix in listOf("signature=temporary", "X-Amz-Signature=temporary", "access%5Ftoken=temporary",
                "s%69gnature=temporary", "unknown=temporary")) {
                assertFailsWith<IllegalArgumentException> { validate("$url&$suffix") }
                assertEquals(url, "$url&$suffix#temporary".bundleEndpointForExport())
            }
        }
        for (bad in listOf("$api&ref=other", "$api&lfs=false", "$raw&ref_type=tags", "$raw&ref=other")) {
            assertFailsWith<IllegalArgumentException> { validate(bad) }
        }
        val other = "https://example.com/patches.json?channel=dev"
        assertEquals(other, other.bundleEndpointForExport())
    }

    @Test fun gitLabTreeImportsKeepBranchAndTagSelectorsOnBothHostTypes() {
        for (origin in listOf("https://gitlab.com:9443", "https://git.example:8443")) {
            for (selector in listOf("tags", "heads")) {
                val repo = "$origin/group/subgroup/patches"
                val input = "$repo/-/tree/release%2Ftv?ref_type=$selector#view"
                val parsed = io.ktor.http.Url(input)
                val uri = requireNotNull(validatedGitLabImportUri(input, parsed) { "HTTPS required" })
                val result = if (parsed.host == "gitlab.com") {
                    gitLabRepositoryManifestUrl(parsed.encodedPath.trim('/').split('/'),
                        "${uri.scheme}://${uri.rawAuthority}", parsed.encodedQuery)
                } else customGitRepositoryUrl(input)
                assertEquals("$repo/-/raw/release%2Ftv/patches-bundle.json?ref_type=$selector", result)
            }
        }
    }

    @Test
    fun normalizesGitLabRepositoryReleasesPage() {
        assertEquals(
            "https://gitlab.com/group/patches/-/raw/HEAD/patches-bundle.json",
            gitLabRepositoryManifestUrl(
                listOf("group", "patches", "-", "releases")
            )
        )
    }

    @Test
    fun doesNotTreatSpecificGitLabReleaseAsRepositoryPage() {
        assertNull(
            gitLabRepositoryManifestUrl(
                listOf("group", "patches", "-", "releases", "v1.0.0")
            )
        )
    }
}
