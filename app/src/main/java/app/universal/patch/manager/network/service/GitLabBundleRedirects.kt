package app.universal.patch.manager.network.service

import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.takeFrom
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.net.URI

private val githubMetadataPath = Regex(
    "/(?:repos/[^/]+/[^/]+|repositories/[0-9]+)/(?:releases(?:/.*)?|pulls/[0-9]+|actions/runs(?:/[0-9]+/artifacts)?)"
)

/** Both automatic redirect handlers are disabled. Network policy can suspend, so follow
 * redirects in the caller's coroutine rather than blocking an OkHttp dispatcher thread. */
internal val GitLabBundleRedirects = createClientPlugin("GitLabBundleRedirects") {
    on(Send) { request ->
        val origin = request.url.buildString().toHttpUrl()
        // A registry query has a fixed endpoint. Never replay its POST body at a redirect target.
        if (request.method == HttpMethod.Post) {
            require(origin.isHttps && request.headers[HttpHeaders.Authorization] == null)
            currentCoroutineContext().ensureActive()
            return@on proceed(request)
        }
        require(request.method in setOf(HttpMethod.Get, HttpMethod.Head) && origin.isHttps)
        val download = request.attributes.getOrNull(BundleRequestGuard.Download)
        val credential = request.attributes.getOrNull(BundleRequestGuard.Credential)
        val github = credential == null && origin.host == "api.github.com"
        var current = origin
        repeat(10) { hop ->
            if (hop > 0) download?.check?.invoke()
            // A retry starts at hop zero. Check after any network-policy wait, just before sending.
            if (request.headers[HttpHeaders.Authorization] != null) credential?.check?.invoke()
            currentCoroutineContext().ensureActive()
            val call = proceed(request)
            if (call.response.status.value !in setOf(301, 302, 303, 307, 308)) return@on call
            val location = call.response.headers[HttpHeaders.Location] ?: return@on call
            call.cancel()
            val uri = runCatching { URI(location) }.getOrNull()
            val target = current.resolve(location)
            if (uri == null || uri.rawUserInfo != null || target == null || !target.isHttps ||
                target.username.isNotEmpty() || target.password.isNotEmpty()) {
                throw IOException("Unsafe GitLab bundle redirect")
            }
            current = target
            request.url.takeFrom(Url(target.toString()))
            // Once removed, never reattach the credential later in the redirect chain.
            val allowedPath = if (github) githubMetadataPath.matches(origin.encodedPath) &&
                githubMetadataPath.matches(target.encodedPath)
                else target.encodedPath.startsWith("/api/v4/projects/")
            if (!origin.sameOrigin(target) || !allowedPath) {
                request.headers.remove(HttpHeaders.Authorization)
            }
        }
        throw IOException("Too many GitLab bundle redirects")
    }
}
