package app.universal.patch.manager.domain.bundles

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ReseamBundleIndexTest {
    private val endpoint = "https://example.com/patches/index.json"
    private fun parse(value: String, prerelease: Boolean? = false) =
        ReseamBundleIndex.parse(Json.parseToJsonElement(value).jsonObject, endpoint, prerelease)

    @Test fun selectsStableAndResolvesDownloadUrl() {
        val json = """{"bundle":{"name":"Test"},"releases":[
            {"version":"2-dev","download_url":"dev.reseam","prerelease":true},
            {"version":"1","download_url":"release.reseam"}]}"""
        assertEquals("1", parse(json)!!.asset.version)
        assertEquals("https://example.com/patches/release.reseam", parse(json)!!.asset.downloadUrl)
        assertEquals("2-dev", parse(json, null)!!.asset.version)
        assertEquals("2-dev", parse(json, true)!!.asset.version)
        assertEquals(parse(json)!!.asset.createdAt, parse(json)!!.asset.createdAt)
    }

    @Test fun gitLabRawRelativeAssetsKeepOnlyTheMatchingBranchOrTagSelector() {
        val raw = "https://git.example:9443/team/patches/-/raw"
        val base = "$raw/release%2Ftv"
        fun resolve(reference: String, query: String): String {
            val json = Json.parseToJsonElement("""{"bundle":{},"release":{
                "version":"1","download_url":"$reference"}}""").jsonObject
            return ReseamBundleIndex.parse(json, "$base/sub/index.json?$query", null)!!.asset.downloadUrl
        }
        for (kind in listOf("tags", "heads")) {
            val selector = "ref_type=$kind"
            assertEquals("$base/sub/bundle.reseam?$selector", resolve("bundle.reseam", selector))
            assertEquals("$base/out.reseam?download=1&$selector",
                resolve("../out.reseam?download=1", "$selector&signature=fixture"))
        }
        val tag = "ref_type=tags"
        assertEquals("$base/sub/file?ref_type=heads", resolve("file?ref_type=heads", tag))
        assertEquals("$raw/other/file", resolve("../../other/file", tag))
        assertEquals("https://storage.example/file", resolve("//storage.example/file", tag))
        assertEquals("$base/file", resolve("$base/file", tag))
        assertEquals("$base/sub/file", resolve("file", "$tag&ref_type=heads"))
        assertEquals("$base/sub/file", resolve("file", "ref_type=other"))
    }

    @Test fun filesApiRelativeAssetsStayInTheRepositoryAndOnTheRequestedRef() {
        val api = "https://git.example:9443/api/v4/projects/team%2Fpatches/repository/files/"
        val endpoint = api + "sub%2Findex.json/raw?ref=feature%2Ftv"
        val index = Json.parseToJsonElement("""{"bundle":{},"releases":[
            {"version":"2","download_url":"../builds/test%20one.reseam"},
            {"version":"1","download_url":"https://storage.example/archive.reseam"}]}""").jsonObject
        assertEquals(listOf(api + "builds%2Ftest%20one.reseam/raw?ref=feature%2Ftv&lfs=true",
            "https://storage.example/archive.reseam"),
            ReseamBundleIndex.parseAll(index, endpoint)!!.map { it.asset.downloadUrl })
    }

    @Test fun queryOnlyAssetStaysOnTheIndexPath() {
        val json = """{"bundle":{},"release":{"version":"1","download_url":"?asset=bundle"}}"""
        assertEquals("$endpoint?asset=bundle", parse(json)!!.asset.downloadUrl)
    }

    @Test fun acceptsOfficialSingleReleaseResponse() {
        val json = """{"bundle":{"name":"Test"},"release":{"version":"1","download_url":"https://example.com/test.reseam"}}"""
        assertEquals("1", parse(json)!!.asset.version)
        assertNull(parse(json)!!.publicKey)
    }

    @Test fun versionPickerIncludesBothChannelsAndResolvesEachUrl() {
        val json = Json.parseToJsonElement("""{"bundle":{"name":"Test"},"releases":[
            {"version":"2-dev","download_url":"dev.reseam","prerelease":true},
            {"version":"1","download_url":"release.reseam"}]}""").jsonObject
        val releases = ReseamBundleIndex.parseAll(json, endpoint)!!
        assertEquals(listOf("2-dev", "1"), releases.map { it.asset.version })
        assertEquals("https://example.com/patches/release.reseam", releases[1].asset.downloadUrl)
    }

    @Test(expected = IllegalArgumentException::class)
    fun versionPickerRejectsInvalidUrlsInOlderReleases() {
        val json = Json.parseToJsonElement("""{"bundle":{},"releases":[
            {"version":"2","download_url":"new.reseam"},
            {"version":"1","download_url":"file:///tmp/unsafe.reseam"}]}""").jsonObject
        ReseamBundleIndex.parseAll(json, endpoint)
    }

    @Test fun rejectsEmptyAndHostlessDownloadReferencesBeforeOfferingThem() {
        for (ref in listOf("", "https:artifact.reseam", "https:/artifact.reseam")) {
            val index = Json.parseToJsonElement("""{"bundle":{},"releases":[{"version":"1","download_url":"$ref"}]}""").jsonObject
            assertThrows(IllegalArgumentException::class.java) { ReseamBundleIndex.parse(index, endpoint, null) }
            assertThrows(IllegalArgumentException::class.java) { ReseamBundleIndex.parseAll(index, endpoint) }
        }
    }

    @Test fun malformedSignedDownloadsNeverAppearInDiagnostics() {
        for (ref in listOf("https://cdn.example/file.reseam?sig=private%zz", "bad path.reseam?sig=private")) {
            val index = Json.parseToJsonElement("""{"bundle":{},"releases":[{"version":"1","download_url":"$ref"}]}""").jsonObject
            val failures = listOf(
                assertThrows(IllegalArgumentException::class.java) { ReseamBundleIndex.parse(index, endpoint, null) },
                assertThrows(IllegalArgumentException::class.java) { ReseamBundleIndex.parseAll(index, endpoint) },
            )
            for (failure in failures) {
                assertEquals("Invalid Reseam download URL.", failure.message)
                assertNull(failure.cause)
                assertFalse(failure.stackTraceToString().contains("sig=private"))
            }
        }
    }

    @Test fun existingRevancedManifestIsNotIntercepted() {
        assertNull(parse("""{"version":"1","download_url":"https://example.com/test.rvp"}"""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedPublisherKey() {
        parse("""{"bundle":{"public_key":"bad"},"releases":[{"version":"1","download_url":"test.reseam"}]}""")
    }
}
