package app.universal.patch.manager.network.service

import app.universal.patch.manager.domain.manager.GitLabCredentialReadException
import app.universal.patch.manager.domain.manager.GitLabTokenProvider
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.network.utils.getOrThrow
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.url
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.net.URI

/** The token can change between fetching a document and decoding its release format. */
internal class BundleManifest(
    private val document: JsonObject,
    private val sensitive: Boolean,
    // Empty means verified public. Null means the URL itself may have authorized access.
    val notesGeneration: String?,
) {
    fun <T> decode(parse: (JsonObject) -> T): T = try {
        parse(document)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        if (!sensitive) throw error
        // Serialization errors can include the input, even in a nested cause.
        throw IOException("Invalid private bundle manifest")
    }
}

/** Only bundle metadata and artifacts opt into this credential, never generic HTTP traffic. */
internal class BundleHttp(
    private val anonymous: HttpService,
    private val authenticated: HttpService,
    private val credentials: GitLabTokenProvider,
) {
    constructor(anonymous: HttpService) : this(anonymous, anonymous, { null })

    suspend fun credentialGeneration(origin: String): String? =
        credentials.current()?.takeIf { it.origin == gitLabOrigin(origin) }?.generation

    suspend fun isConfiguredOrigin(origin: String): Boolean = credentialGeneration(origin) != null

    // Classify the URL without touching the store. Eligibility alone never authorizes a send.
    private fun gitLabApi(raw: String): HttpUrl? {
        val authority = runCatching { URI(raw).rawAuthority }.getOrNull() ?: return null
        return gitLabApiUrl(raw, "https://$authority")?.toHttpUrlOrNull()
    }

    internal class AuthenticatedRoute(val generation: String, val configure: HttpRequestBuilder.() -> Unit)

    // The successful request owns the notes. The original route still controls diagnostic redaction.
    class Metadata<T>(val response: APIResponse<T>, val credentialGeneration: String?)

    private suspend fun route(
        api: HttpUrl?,
        onCredentialReadFailure: () -> Unit = {},
    ): AuthenticatedRoute? {
        if (api == null) return null
        val token = credentials.current() ?: return null
        val allowed = gitLabOrigin(token.origin)?.toHttpUrlOrNull() ?: return null
        if (!api.sameOrigin(allowed)) return null
        val guard = BundleRequestGuard {
            val current = try {
                credentialGeneration(token.origin)
            } catch (error: GitLabCredentialReadException) {
                onCredentialReadFailure()
                throw error
            }
            if (current != token.generation) {
                throw IOException("GitLab credentials changed. Retry the request.")
            }
        }
        return AuthenticatedRoute(token.generation) {
            url(api.toString())
            attributes.put(BundleRequestGuard.Credential, guard)
            bearerAuth(token.value)
        }
    }

    suspend inline fun <reified T> request(raw: String): APIResponse<T> = requestMetadata<T>(raw).response

    suspend inline fun <reified T> requestMetadata(raw: String): Metadata<T> =
        requestRouted(raw, route(gitLabApi(raw)))

    suspend fun requestManifest(raw: String): BundleManifest {
        // HttpService strips private transport errors, including failures thrown by the send guard.
        // Keep only the local failure category so discovery cannot mistake it for a missing index.
        var readFailed = false
        val route = route(gitLabApi(raw)) { readFailed = true }
        val signed = raw != raw.bundleEndpointForExport()
        val result = requestRouted<JsonObject>(raw, route, signed)
        if (readFailed) throw GitLabCredentialReadException()
        val owner = result.credentialGeneration ?: "".takeUnless { signed }
        return BundleManifest(result.response.getOrThrow(), route != null || signed, owner)
    }

    private suspend inline fun <reified T> requestRouted(
        raw: String, route: AuthenticatedRoute?, signed: Boolean = false,
    ): Metadata<T> {
        if (route == null) return Metadata(anonymous.request<T>(sensitive = signed) { url(raw) }, null)
        val result = authenticated.request<T>(sensitive = true, builder = route.configure)
        if (result !is APIResponse.Error || !result.error.code.deniesAccess()) {
            return Metadata(result, route.generation)
        }
        // Retry without the bearer, not without the private client's redirect and diagnostic policy.
        return Metadata(authenticated.request<T>(sensitive = true) { url(raw) }, null)
    }

    suspend fun download(
        raw: String,
        file: File,
        progress: ((Long, Long?) -> Unit)?,
        privateSource: Boolean = false,
        beforeRequest: (suspend () -> Unit)? = null,
    ) {
        // A range probe, retry delay or reconnect may have outlived the original network.
        suspend fun fetch(service: HttpService, configure: HttpRequestBuilder.() -> Unit) =
            service.downloadToFile(file, builder = {
                beforeRequest?.let { check ->
                    check()
                    attributes.put(BundleRequestGuard.Download, BundleRequestGuard(check))
                }
                configure()
            }, onProgress = progress)
        val api = gitLabApi(raw)
        val route = route(api)
        if (route == null && !privateSource) {
            // Public assets can redirect to storage too. Only route.configure attaches a bearer.
            return fetch(if (api != null || beforeRequest != null) authenticated else anonymous) { url(raw) }
        }
        try {
            if (route != null) {
                try {
                    return fetch(authenticated, route.configure)
                } catch (e: HttpService.HttpException) {
                    if (!e.status.deniesAccess()) throw e
                }
            }
            // Direct storage links need the same privacy and redirect checks, but never a bearer.
            fetch(authenticated) { url(raw) }
        } catch (e: HttpService.HttpException) {
            // The reason phrase is server-supplied; expose only the canonical HTTP status.
            throw HttpService.HttpException(HttpStatusCode.fromValue(e.status.value))
        } catch (_: IOException) {
            // Transport exceptions can include signed redirect URLs. Do not retain their cause.
            throw IOException("Private bundle download failed")
        }
    }

    private fun HttpStatusCode.deniesAccess() = this == HttpStatusCode.Unauthorized || this == HttpStatusCode.Forbidden
}
