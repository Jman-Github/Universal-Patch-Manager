package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.network.dto.ReVancedAsset
import app.universal.patch.manager.network.service.sameOrigin
import java.net.URI
import java.net.URISyntaxException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Reseam's patches.json publishing index and official single-release API response. */
// https://reseam.app/docs/patches/publishing/
// https://git.reseam.app/reseam/manager/src/commit/3cab4b1fad/composeApp/src/jvmCommonMain/kotlin/app/reseam/manager/data/ReleaseIndex.kt
internal object ReseamBundleIndex {
    sealed interface Selection
    data class Release(val asset: ReVancedAsset, val publicKey: String?) : Selection
    data class EmptyChannel(val publicKey: String?) : Selection

    private fun resolveDownloadUrl(endpoint: String, reference: String): String {
        val link = try {
            URI(reference)
        } catch (_: URISyntaxException) {
            // URI syntax errors include the input, which can contain a signed query.
            throw IllegalArgumentException("Invalid Reseam download URL.")
        }
        require(reference.isNotBlank() && (!link.isAbsolute || !link.rawAuthority.isNullOrEmpty())) {
            "Invalid Reseam download URL."
        }
        val api = requireNotNull(endpoint.toHttpUrlOrNull()) { "Invalid Reseam index URL." }
        val parts = api.pathSegments
        // The Files API encodes the entire repository path in one segment; /raw is the
        // operation, not the index's filename. Resolve a sibling against the file, on the same ref.
        if (parts.size == 8 && parts.take(3) == listOf("api", "v4", "projects") &&
            parts.subList(4, 6) == listOf("repository", "files") && parts.last() == "raw" &&
            !link.isAbsolute && link.rawAuthority == null && !link.rawPath.isNullOrEmpty() && !link.rawPath.startsWith('/')) {
            val fileBase = api.newBuilder().encodedPath("/").addPathSegments(parts[6]).query(null).fragment(null).build()
            val file = requireNotNull(fileBase.resolve(reference)) { "Invalid Reseam download URL." }
            return api.newBuilder().setPathSegment(6, file.pathSegments.joinToString("/"))
                .encodedQuery(file.encodedQuery).encodedFragment(file.encodedFragment).apply {
                    if ("ref" !in file.queryParameterNames) api.queryParameter("ref")?.let { addQueryParameter("ref", it) }
                    // A relative download names the payload, not its Git LFS pointer.
                    if ("lfs" !in file.queryParameterNames) addQueryParameter("lfs", "true")
                }.build().toString()
        }
        val file = requireNotNull(api.resolve(reference)) { "Invalid Reseam download URL." }
        // Resolving a sibling drops the query. A GitLab branch and tag can share the same name.
        val refType = api.queryParameterValues("ref_type").singleOrNull()
        if (!link.isAbsolute && link.rawAuthority == null && api.sameOrigin(file) &&
            refType in setOf("heads", "tags") && "ref_type" !in file.queryParameterNames) {
            val project = parts.gitLabWebRawProject()
            if (project != null && file.pathSegments.gitLabWebRawProject() == project) {
                val refIndex = project.size + 2 // project/-/raw/ref/file
                if (parts[refIndex] == file.pathSegments[refIndex]) {
                    return file.newBuilder().addQueryParameter("ref_type", refType).build().toString()
                }
            }
        }
        return file.toString()
    }

    fun parseAll(json: JsonObject, endpoint: String): List<Release>? {
        if (json["bundle"] !is JsonObject) return null
        val releases = json["releases"] as? JsonArray
            ?: return listOfNotNull(parse(json, endpoint, null))
        require(releases.isNotEmpty()) { "Reseam index has no releases." }
        return releases.map { release ->
            require(release is JsonObject) { "Invalid Reseam release." }
            requireNotNull(parse(JsonObject(json + ("releases" to JsonArray(listOf(release)))), endpoint, null))
        }
    }

    fun parse(json: JsonObject, endpoint: String, prerelease: Boolean?): Release? =
        when (val selected = select(json, endpoint, prerelease)) {
            null -> null
            is Release -> selected
            is EmptyChannel -> error("Reseam index has no release in the selected channel.")
        }

    fun select(json: JsonObject, endpoint: String, prerelease: Boolean?): Selection? {
        val publisher = json["bundle"] as? JsonObject ?: return null
        val releases = (json["releases"] as? JsonArray)?.map {
            require(it is JsonObject) { "Invalid Reseam release." }
            it
        } ?: listOfNotNull(json["release"] as? JsonObject)
        require(releases.isNotEmpty()) { "Reseam index has no releases." }
        val release = releases.firstOrNull { row ->
            val preview = row["prerelease"]?.let {
                require(it is JsonPrimitive && !it.isString) { "Invalid Reseam channel." }
                requireNotNull(it.booleanOrNull) { "Invalid Reseam channel." }
            } ?: false
            prerelease == null || preview == prerelease
        } ?: run {
            // Only a complete, usable index can prove absence. A single-release reply cannot.
            require(json["releases"] is JsonArray) { "Reseam release is outside the selected channel." }
            val available = requireNotNull(parseAll(json, endpoint))
            return EmptyChannel(available.first().publicKey)
        }
        fun JsonObject.text(key: String) = get(key)?.let {
            require(it is JsonPrimitive && it.isString) { "Invalid Reseam $key." }
            it.content
        }
        val downloadUrl = resolveDownloadUrl(endpoint, requireNotNull(release.text("download_url")))
        val key = publisher.text("public_key")?.also {
            require(it.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid Reseam publisher key." }
        }
        return Release(
            ReVancedAsset(
                downloadUrl = downloadUrl,
                // The index does not publish dates. A fixed value keeps update checks deterministic.
                createdAt = LocalDateTime(1970, 1, 1, 0, 0),
                pageUrl = endpoint,
                description = publisher.text("name").orEmpty(),
                version = requireNotNull(release.text("version")).also {
                    require(it.isNotBlank()) { "Missing Reseam release version." }
                }
            ),
            key
        )
    }
}
