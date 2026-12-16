package app.universal.patch.manager.network.service

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

internal const val DEFAULT_GITLAB_ORIGIN = "https://gitlab.com"

/** A token belongs to one explicit HTTPS origin, not every server that looks like GitLab. */
internal fun gitLabOrigin(input: String): String? {
    val raw = input.trim()
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", true) || uri.host == null || uri.rawUserInfo != null ||
        uri.rawPath !in setOf("", "/") || uri.rawQuery != null || uri.rawFragment != null) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    return url.toString().trimEnd('/')
}

private fun isGitLabBundlePath(host: String, parts: List<String>) = host.equals("gitlab.com", true) ||
    parts.take(3) == listOf("api", "v4", "projects") || parts.indexOf("-") >= 2

internal fun HttpUrl.durableManifestParameter(name: String): Boolean {
    val value = queryParameterValues(name).singleOrNull() ?: return false
    val parts = pathSegments
    val filesApi = parts.size == 8 && parts.take(3) == listOf("api", "v4", "projects") &&
        parts.subList(4, 6) == listOf("repository", "files") && parts.last() == "raw"
    val dash = parts.indexOf("-")
    return when (name) {
        "ref" -> filesApi && value.isNotBlank()
        "lfs" -> filesApi && value in setOf("true", "false")
        "ref_type" -> dash >= 2 && parts.getOrNull(dash + 1) in setOf("raw", "blob", "tree") &&
            value in setOf("heads", "tags")
        "download" -> dash >= 2 && value in setOf("0", "1", "true", "false")
        else -> false
    }
}

// Old sources may predate import validation. Keep the same selectors in every backup section.
internal fun String.bundleEndpointForExport(): String {
    val url = toHttpUrlOrNull() ?: return this
    if (!isGitLabBundlePath(url.host, url.pathSegments)) return this
    if (url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
        url.queryParameterNames.all(url::durableManifestParameter)) return this
    val clean = url.newBuilder().username("").password("").query(null).fragment(null)
    for (name in url.queryParameterNames.filter(url::durableManifestParameter)) {
        clean.addQueryParameter(name, url.queryParameter(name))
    }
    return clean.build().toString()
}

internal fun Iterable<String>.conflictingBundleExportKeys(): Set<String> =
    distinct().groupingBy { it.bundleEndpointForExport() }.eachCount().filterValues { it > 1 }.keys

// Derive aliases only from installed sources. Local records have literal addresses;
// a backup reader can require evidence that a signed sibling was saved separately.
internal fun <T : Any> Map<String, T>.withBundleExportAliases(
    preferExactOver: (String) -> Boolean = { true }
): Map<String, T?> = buildMap {
    putAll(this@withBundleExportAliases)
    for ((endpoint, source) in this@withBundleExportAliases) {
        val exported = endpoint.bundleEndpointForExport()
        if (exported == endpoint || (exported in this@withBundleExportAliases && preferExactOver(endpoint))) continue
        put(exported, if (containsKey(exported)) null else source)
    }
}

// Web project names occupy separate path segments. The API instead encodes the whole
// project in one segment, and refs and filenames may also contain encoded slashes.
private fun List<String>.hasWebProjectSeparator(): Boolean {
    if (take(3) == listOf("api", "v4", "projects")) return false
    val dash = indexOf("-")
    return dash >= 0 && take(dash).any { '/' in it || '\\' in it }
}

/** Classify the path as the importer and OkHttp will see it, before rewriting any authority.
 * The placeholder is only a base for parsing a path; no network request is made. */
internal fun gitLabBundleInputUri(raw: String, host: String, encodedPath: String): URI? {
    val path = encodedPath.split('/').filter(String::isNotBlank).joinToString("/", prefix = "/")
    val parts = (DEFAULT_GITLAB_ORIGIN + path).toHttpUrlOrNull()?.pathSegments.orEmpty()
    if (!isGitLabBundlePath(host, parts)) return null
    val uri = runCatching { URI(raw) }.getOrNull()
    require(uri != null && uri.host.equals(host, true) && uri.rawUserInfo == null &&
        uri.scheme?.lowercase() in setOf("https", "http")) { "Invalid GitLab bundle origin" }
    // Source URLs are persisted and exportable; credentials belong only in the device-local store.
    val page = requireNotNull(raw.toHttpUrlOrNull()) { "Invalid GitLab bundle URL" }
    require(!page.pathSegments.hasWebProjectSeparator()) { "Invalid GitLab project path" }
    require(page.queryParameterNames.all(page::durableManifestParameter)) {
        "Use a permanent GitLab URL and keep credentials in Settings."
    }
    return uri
}

internal fun gitLabApiUrl(raw: String, origin: String): String? {
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    if (uri.rawUserInfo != null || uri.host == null) return null
    val page = raw.toHttpUrlOrNull() ?: return null
    val allowed = gitLabOrigin(origin)?.toHttpUrlOrNull() ?: return null
    if (!page.sameOrigin(allowed)) return null
    val parts = page.pathSegments
    if (parts.take(3) == listOf("api", "v4", "projects") && parts.size > 3) return page.toString()
    val dash = parts.indexOf("-")
    if (dash < 2 || parts.hasWebProjectSeparator()) return null
    val api = allowed.newBuilder().addPathSegments("api/v4/projects")
        .addPathSegment(parts.take(dash).joinToString("/"))
    val path = parts.drop(dash + 1)
    return when {
        path.size >= 3 && path[0] == "raw" -> {
            val ref = if ("ref_type" in page.queryParameterNames) {
                if (!page.durableManifestParameter("ref_type")) return null
                "refs/${page.queryParameter("ref_type")}/${path[1]}"
            } else path[1]
            api.addPathSegments("repository/files")
                .addPathSegment(path.drop(2).joinToString("/")).addPathSegment("raw")
                .addQueryParameter("ref", ref)
                // GitLab web raw links serve LFS contents; the Files API otherwise returns a pointer.
                .addQueryParameter("lfs", "true").build().toString()
        }
        path.size >= 4 && path[0] == "releases" && "downloads" in path.drop(2).dropLast(1) -> {
            path.forEach { api.addPathSegment(it) }
            api.build().toString()
        }
        else -> null
    }
}

internal fun HttpUrl.sameOrigin(other: HttpUrl) = scheme == other.scheme && host == other.host && port == other.port
