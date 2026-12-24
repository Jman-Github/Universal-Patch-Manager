package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.domain.manager.GitLabTokenProvider
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.service.BundleHttp
import app.universal.patch.manager.network.service.HttpService
import app.universal.patch.manager.network.service.gitLabOrigin
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.network.utils.getOrThrow
import app.universal.patch.manager.util.isNetworkRateLimit
import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.onDownload
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.Base64

private const val MAX_PNG_BYTES = 512 * 1024
private const val MAX_RESPONSE_BYTES = 768 * 1024L // Files API JSON includes base64 overhead.

// Limit both chunked and fixed-length bodies before HttpService buffers them as text.
private val iconResponseLimit = createClientPlugin("GitLabIconResponseLimit") {
    onRequest { request, _ ->
        request.onDownload { bytes, length ->
            check(bytes <= MAX_RESPONSE_BYTES && (length ?: 0L) <= MAX_RESPONSE_BYTES)
        }
    }
}

/** Called under BundleIconRepository's mutex. A null result resumes the public lookup. */
internal class GitLabBundleIcons(
    private val json: Json,
    private val privateClient: HttpClient,
    private val credentials: GitLabTokenProvider
) {
    private class Entry(val icon: BundleIcon?, val expiresAt: Long)
    private val cache = linkedMapOf<RepositoryReleaseSource.GitLab, Entry>()
    private var cacheGeneration: String? = null

    private suspend fun currentCredential() = credentials.current().also { token ->
        if (token?.generation != cacheGeneration) {
            cache.clear()
            cacheGeneration = token?.generation
        }
    }

    suspend fun resolve(source: RepositoryReleaseSource.GitLab): BundleIcon? {
        val origin = gitLabOrigin(source.origin) ?: return null
        val project = source.copy(origin = origin)
        val generation = currentCredential()?.takeIf { it.origin == origin }?.generation ?: return null
        suspend fun matchingCredential() = currentCredential()?.takeIf {
            it.origin == origin && it.generation == generation
        }
        val now = System.currentTimeMillis()
        cache[project]?.takeIf { now < it.expiresAt }?.let { return it.icon }
        val result = try {
            withTimeoutOrNull(ExternalBundlesEndpoints.HOST_QUERY_TIMEOUT_MS) {
                // Never combine metadata and file responses from different credentials.
                privateClient.config { install(iconResponseLimit) }.use { client ->
                    val service = HttpService(json, client)
                    val http = BundleHttp(service, service) {
                        checkNotNull(matchingCredential())
                    }
                    Entry(fetch(http, project, now), now + BundleIconRepository.CACHE_TTL_MS)
                }
            } ?: error("GitLab icon lookup timed out")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            val issue = if (error.isNetworkRateLimit()) BundleIconIssue.RateLimited else BundleIconIssue.LookupFailed
            Entry(BundleIcon(checkedAt = now, issue = issue), now + BundleIconRepository.FAILURE_TTL_MS)
        }
        // The last request can finish after a token was removed or replaced.
        if (matchingCredential() == null) return BundleIcon(checkedAt = now, issue = BundleIconIssue.LookupFailed)
        // Keep private images in a small memory-only cache, never in exportable bundle metadata.
        cache[project] = result
        if (cache.size > 8) cache.remove(cache.keys.first())
        return result.icon
    }

    private suspend fun fetch(http: BundleHttp, source: RepositoryReleaseSource.GitLab, now: Long): BundleIcon? {
        fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        require(source.repositoryPath.isNotBlank() && source.repositoryPath !in setOf(".", ".."))
        val project = "${source.origin}/api/v4/projects/${encode(source.repositoryPath)}"
        val data = http.request<JsonObject>(project).getOrThrow()
        if (data["visibility"]?.jsonPrimitive?.contentOrNull == "public" &&
            data["repository_access_level"]?.jsonPrimitive?.contentOrNull != "private") return null

        // An authenticated avatar may itself be private or signed. Only pass local PNG data to Coil.
        val absent = BundleIcon(checkedAt = now, issue = BundleIconIssue.NotProvided)
        val branch = data["default_branch"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: return absent
        val file = http.request<JsonObject>("$project/repository/files/patches-bundle.png?ref=${encode(branch)}")
        if (file is APIResponse.Error && file.error.code == HttpStatusCode.NotFound) return absent
        val document = file.getOrThrow()
        check(document["encoding"]?.jsonPrimitive?.contentOrNull == "base64")
        val size = checkNotNull(document["size"]?.jsonPrimitive?.intOrNull)
        check(size in 24..MAX_PNG_BYTES)
        val content = checkNotNull(document["content"]?.jsonPrimitive?.contentOrNull)
        check(content.length <= (size + 2) / 3 * 4)
        val bytes = Base64.getDecoder().decode(content)
        check(bytes.size == size)
        // Bound the decoded surface as well as the encoded file. IHDR starts with width and height.
        val header = ByteBuffer.wrap(bytes)
        check(header.long == 0x89504E470D0A1A0AuL.toLong() && header.int == 13 && header.int == 0x49484452)
        check(header.int in 1..2048 && header.int in 1..2048)
        return BundleIcon("data:image/png;base64,$content", checkedAt = now)
    }
}
