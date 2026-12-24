package app.universal.patch.manager.network.api

import android.app.Application
import app.universal.patch.manager.R
import app.universal.patch.manager.domain.bundles.DiscoveryChangelogOrigin
import app.universal.patch.manager.domain.bundles.conflictsWithRepository
import app.universal.patch.manager.util.networkWarningMessage
import app.universal.patch.manager.network.dto.*
import app.universal.patch.manager.network.service.CatalogRequestPolicy
import app.universal.patch.manager.network.service.HttpService
import app.universal.patch.manager.network.utils.APIFailure
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.network.utils.getOrNull
import app.universal.patch.manager.network.utils.getOrThrow
import app.universal.patch.manager.network.utils.transform
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal fun ExternalBundleSnapshot.matchesPickerRelease(release: HistoricalRelease, publisher: String): Boolean {
    if (sourceUrl.isBlank() || version.isBlank() || version.equals("latest", true) ||
        (!release.version.isNullOrBlank() && version != release.version) || isPrerelease != release.isPrerelease
    ) return false
    val path = Url(publisher).encodedPath.trim('/')
    return !conflictsWithRepository(path.substringBeforeLast('/'), path.substringAfterLast('/'), publisher)
}

internal interface CatalogEnvironment {
    val cacheDir: File
    fun getString(id: Int, vararg args: Any): String
    fun networkWarningMessage(error: Throwable): String?
    fun retryNow(): Long = System.currentTimeMillis()
    fun retryJitter(maxMillis: Long): Long = kotlin.random.Random.nextLong(50L, maxMillis + 1)
    suspend fun waitForRetry(millis: Long) = delay(millis)
}

internal class AndroidCatalogEnvironment(private val app: Application) : CatalogEnvironment {
    override val cacheDir get() = app.cacheDir
    override fun getString(id: Int, vararg args: Any) = app.getString(id, *args)
    override fun networkWarningMessage(error: Throwable) = app.networkWarningMessage(error)
}

data class ExternalBundlesPage(
    val bundles: List<ExternalBundleSnapshot>,
    val apiHost: String,
    val refreshJob: RefreshJobNode?,
    val catalogGeneration: String? = null
)

@Serializable
data class CatalogFilters(
    val query: String = "",
    val packageName: String = "",
    val sourceUrl: String = "",
    val version: String = "",
    val bundleType: String = "",
    val release: String = "latest",
    val sort: String = "updated_desc",
    val exactPackage: Boolean = false
) {
    fun bundleWhere(currentOnly: Boolean = true) = buildJsonObject {
        if ((currentOnly && sourceUrl.isBlank()) || release == "latest") put("is_latest", comparison(true))
        if (sourceUrl.isNotBlank()) put("source", buildJsonObject { put("url", comparison(sourceUrl)) })
        if (version.isNotBlank()) put("version", comparison(version))
        if (bundleType.isNotBlank()) put("bundle_type", comparison(bundleType))
        if (release == "release" || release == "prerelease") {
            put("is_prerelease", comparison(release == "prerelease"))
        }
        if (packageName.isNotBlank()) {
            put("metadata_status", comparison("verified"))
            put("patches", buildJsonObject {
                put("metadata_status", comparison("verified"))
                put("patch_packages", buildJsonObject {
                    put("package", buildJsonObject {
                        val parts = packageName.split('@', limit = 2)
                        put("name", if (exactPackage) comparison(parts[0]) else comparison(parts[0], "_ilike", wildcard = true))
                        parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
                            put("_or", buildJsonArray {
                                add(buildJsonObject { put("version", comparison(it)) })
                                add(buildJsonObject { put("version", buildJsonObject { put("_is_null", true) }) })
                            })
                        }
                    })
                })
            })
        }
        if (query.isNotBlank()) put("_or", buildJsonArray {
            add(buildJsonObject { put("version", comparison(query, "_ilike", true)) })
            add(buildJsonObject { put("source", buildJsonObject {
                put("url", comparison(query, "_ilike", true))
            }) })
            add(buildJsonObject { put("source", buildJsonObject {
                put("source_metadatum", buildJsonObject {
                    put("repo_description", comparison(query, "_ilike", true))
                })
            }) })
        })
    }
}

internal fun CatalogFilters.patchWhere(): JsonObject {
    val where = bundleWhere()
    return buildJsonObject {
        put("metadata_status", comparison("verified"))
        where["patches"]?.jsonObject?.get("patch_packages")?.let { put("patch_packages", it) }
        put("bundle", JsonObject(where.filterKeys { it != "patches" }))
    }
}

private fun comparison(value: String, operator: String = "_eq", wildcard: Boolean = false) =
    buildJsonObject {
        val escaped = value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        put(operator, if (wildcard) "%$escaped%" else value)
    }

private fun comparison(value: Boolean) = buildJsonObject { put("_eq", value) }

private fun JsonObject.acceptsSource(url: String?) =
    JsonPrimitive(url?.canonicalSourceOrigin()) in getValue("_in").jsonArray

internal fun sourceUrlMatches(first: String, second: String): Boolean {
    val a = first.trim()
    val b = second.trim()
    if (a == b) return true
    return sourceUrlComparison(a).acceptsSource(b) || sourceUrlComparison(b).acceptsSource(a)
}

private fun appsIndexGenerationValid(data: JsonObject, expected: String = ""): Boolean {
    val element = data["catalog_generation"] as? JsonPrimitive ?: return false
    if (!element.isString) return false
    val generation = element.content
    return generation.isNotBlank() && (expected.isBlank() || generation == expected)
}

private fun sourceUrlComparison(url: String): JsonObject {
    val clean = url.trim().removeSuffix("/")
    val base = clean.removeSuffix(".git").removeSuffix("/")
    val altSchemeClean = when {
        clean.startsWith("https://", ignoreCase = true) -> "http://" + clean.substring(8)
        clean.startsWith("http://", ignoreCase = true) -> "https://" + clean.substring(7)
        else -> null
    }
    val altSchemeBase = altSchemeClean?.removeSuffix(".git")?.removeSuffix("/")
    // GitHub repository names are case insensitive. Other forges keep literal paths
    // in both the request and the allowlist used to validate returned rows.
    val github = clean.startsWith("https://github.com/", ignoreCase = true) ||
        clean.startsWith("http://github.com/", ignoreCase = true)
    val variants = linkedSetOf<String>().apply {
        listOfNotNull(
            clean, "$clean/", base, "$base/", "$base.git", "$base.git/",
            altSchemeClean, altSchemeClean?.let { "$it/" },
            altSchemeBase, altSchemeBase?.let { "$it/" }, altSchemeBase?.let { "$it.git" }, altSchemeBase?.let { "$it.git/" }
        ).forEach {
            add(it)
            add(it.canonicalSourceOrigin())
            if (github) add(it.lowercase())
        }
    }.filter(String::isNotBlank)
    return buildJsonObject {
        put("_in", buildJsonArray {
            variants.forEach { add(JsonPrimitive(it)) }
        })
    }
}

/** Read-only registry queries. Pages and details share a bounded, persistent cache. */
data class ExternalAppsPage(val apps: List<PackageNode>, val catalogGeneration: String?)

class ExternalBundlesApi internal constructor(private val client: HttpService, private val app: CatalogEnvironment) {
    private val cacheDir = File(app.cacheDir, "registry_graphql").also { it.mkdirs() }
    private val requestMutex = Mutex()
    private val discoveryMutex = Mutex()
    private val indexCache = File(app.cacheDir, "registry-indexes-v1.json")
    private val discoveryIndexes by lazy {
        runCatching {
            client.json.decodeFromString<Map<String, Pair<Long, BundlesQueryData>>>(indexCache.readText())
                .filterValues { !it.second.catalogGeneration.isNullOrBlank() }
                .toMap(linkedMapOf())
        }.getOrElse { linkedMapOf() }
    }
    private val compatibilityCache = linkedMapOf<String, Pair<Long, Set<Int>>>()
    private val failedRequests = linkedMapOf<String, Pair<Long, String>>()
    private val retryAt = mutableMapOf<String, Long>()
    private val savedIndex = File(app.cacheDir, "registry-latest-v1.json")
    private val appsIndexValidationJson = Json { ignoreUnknownKeys = true }

    private val appsIndex = CatalogAppsIndex { query, variables, force, identity, budget ->
        val browse = BrowseRead(null, budget)
        browse.retryPage {
            graphql<JsonObject>(query, variables, forceRefresh = force,
                cacheIdentity = identity, requestBudget = budget, browse = browse,
                responseValid = { appsIndexNetworkValid(it, query, variables) },
                cacheMatches = { appsIndexResponseValid(it, identity, query, variables) })
        }
    }

    private fun appsIndexShapeValid(data: JsonObject, query: String, variables: JsonObject): Boolean {
        fun validBundleIds(rows: JsonArray?): Boolean = rows != null && rows.all { item ->
            val row = item as? JsonObject ?: return@all false
            (row["catalog_id"] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } == true
        }
        return when {
            "CatalogAppIndex" in query -> {
                val apps = data["historical_apps"] as? JsonArray ?: return false
                apps.all { element ->
                    runCatching { appsIndexValidationJson.decodeFromJsonElement<CatalogApp>(element) }.isSuccess
                }
            }
            "AppScopeBundles" in query -> validBundleIds(data["bundle"] as? JsonArray)
            else -> {
                val idsKeys = variables.keys.filter { it.startsWith("ids") }
                    .sortedBy { it.removePrefix("ids").toIntOrNull() ?: Int.MAX_VALUE }
                idsKeys.isNotEmpty() && idsKeys.withIndex().all { (index, key) ->
                    val requested = variables[key] as? JsonArray ?: return@all false
                    val rows = data["m$index"] as? JsonArray ?: return@all false
                    validBundleIds(rows) && rows.all { it.jsonObject.getValue("catalog_id") in requested }
                }
            }
        }
    }

    private fun appsIndexNetworkValid(data: JsonObject, query: String, variables: JsonObject): Boolean =
        appsIndexGenerationValid(data) && appsIndexShapeValid(data, query, variables)

    private fun appsIndexResponseValid(data: JsonObject, expected: String, query: String, variables: JsonObject): Boolean =
        appsIndexGenerationValid(data, expected) && appsIndexShapeValid(data, query, variables)

    suspend fun getBundles(
        packageNameQuery: String? = null,
        limit: Int = 30,
        offset: Int = 0,
        filters: CatalogFilters = CatalogFilters(packageName = packageNameQuery.orEmpty()),
        forceRefresh: Boolean = false,
        onPreview: (suspend (ExternalBundlesPage) -> Unit)? = null,
        onRetry: (suspend (Int) -> Unit)? = null
    ): APIResponse<ExternalBundlesPage> {
        val browse = BrowseRead(onRetry)
        if (offset == 0 && filters.sourceUrl.isBlank() && filters.packageName.isBlank() &&
            filters.release == "latest" && onPreview != null) {
            browse.preview = { rows, generation ->
                val visible = orderedBundles(rows.filter(filters::matchesBundle), filters)
                    .take(limit.coerceIn(1, 100)).map { it.toSnapshot() }
                if (visible.isNotEmpty()) {
                    onPreview(ExternalBundlesPage(visible, ExternalBundlesEndpoints.REGISTRY_HOST, null, generation))
                    browse.preview = null
                }
            }
        }
        val result = readBundles(limit, offset, filters, forceRefresh, browse)
        if (offset == 0) {
            try {
                result.getOrThrow()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (failure.message.orEmpty().contains("Catalog changed", true)) {
                    browse.budget.reset()
                    return readBundles(limit, offset, filters, true, browse)
                }
            }
        }
        return result
    }

    private suspend fun readBundles(limit: Int, offset: Int, filters: CatalogFilters,
        forceRefresh: Boolean, browse: BrowseRead): APIResponse<ExternalBundlesPage> {
        return withContext(Dispatchers.IO) {
            discoveryMutex.withLock {
                try {
                    // Reuse a light index while the user edits filters instead of repeatedly
                    // asking the worker to search/sort its entire release history.
                    val reload = forceRefresh && offset == 0
                    val targeted = filters.isAppHistory()
                    val index = if (targeted) appHistoryIndex(filters, reload, browse)
                        else discoveryIndex(filters.discoveryWhere(), reload, browse)
                    var matches = index.bundle.filter(filters::matchesBundle)
                    val checkPackage = !targeted && filters.packageName.isNotBlank() && matches.isNotEmpty()
                    if (checkPackage && matches.all { it.catalogId != null }) {
                        val supported = appsIndex.matchingBundles(filters.copy(query = ""), matches,
                            index.catalogGeneration, reload)
                        matches = matches.filter { it.id in supported }
                    } else if (checkPackage) {
                        val names = matchingPackages(filters, reload)
                        val supported = mutableSetOf<Int>()
                        val budget = CatalogRequestBudget()
                        val groups = if (names.size <= 8) names.map { listOf(it) } else listOf(names)
                        for (group in groups) {
                            supported += compatibleBundleIds(group,
                                filters.packageName.substringAfter('@', "").takeIf(String::isNotBlank),
                                matches, reload, budget)
                        }
                        matches = matches.filter { it.id in supported }
                    }
                    val ordered = orderedBundles(matches, filters)
                    APIResponse.Success(ExternalBundlesPage(
                        ordered.drop(offset.coerceAtLeast(0)).take(limit.coerceIn(1, 100))
                            .map { it.toSnapshot() }, ExternalBundlesEndpoints.REGISTRY_HOST, null, index.catalogGeneration))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    failure(app.networkWarningMessage(error) ?: error.message ?: app.getString(R.string.catalog_search_failed))
                }
            }
        }
    }

    private fun List<BundleNode>.newestReleases(): List<BundleNode> {
        val times = associate { it.id to it.releaseTime() }
        return sortedWith(compareByDescending<BundleNode> { times[it.id] }.thenBy { it.id })
    }

    private fun orderedBundles(rows: List<BundleNode>, filters: CatalogFilters): List<BundleNode> {
        // The offline version picker uses this same All index and the live history limit.
        if (filters.sourceUrl.isNotBlank() && filters.release == "all" && filters.sort.equals("updated_desc", true)) {
            return rows.newestReleases()
        }
        // A source's stable and preview rows can land on different pages. Resolve Latest
        // after compatibility filtering, before applying the display sort and offset.
        val selected = if (filters.release == "latest") {
            rows.groupBy { it.source?.url?.takeIf(String::isNotBlank) ?: "id:${it.id}" }
                .values.mapNotNull { it.selectRelease() }
        } else rows
        val sort = filters.sort
        val order = if (sort.contains("name", ignoreCase = true)) {
            compareBy<BundleNode> {
                listOfNotNull(it.source?.sourceMetadata?.ownerName,
                    it.source?.sourceMetadata?.repoName).joinToString("/").lowercase()
            }
        } else {
            val times = selected.associate { it.id to it.releaseTime() }
            compareBy<BundleNode> { times[it.id] }
        }
        val ordered = selected.sortedWith(order.thenBy { it.id })
        return if (sort.endsWith("desc", ignoreCase = true)) ordered.asReversed() else ordered
    }

    private fun CatalogFilters.isAppHistory() = exactPackage && packageName.substringBefore('@').isNotBlank() &&
        sourceUrl.isBlank() && release in setOf("all", "release", "prerelease")

    // Search and ordering are applied locally to the complete package scope.
    private fun CatalogFilters.appHistoryKey() = "app:" + client.json.encodeToString(copy(query = "", sort = ""))

    private fun CatalogFilters.discoveryWhere() = copy(query = "", packageName = "", version = "",
        bundleType = "", release = if (sourceUrl.isBlank() || release == "latest") "latest" else "all").bundleWhere()

    private fun savedGlobalIndex(): BundlesQueryData? = runCatching {
        val text = savedIndex.readText()
        // Older snapshots contain only rows. They cannot extend a generation-tagged page.
        if (text.trimStart().startsWith("[")) BundlesQueryData(client.json.decodeFromString<List<BundleNode>>(text))
        else client.json.decodeFromString<BundlesQueryData>(text)
    }.getOrNull()

    private fun offlineIndexFile(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(app.cacheDir, "registry-scope-$digest.json")
    }

    // Keep the source URL even for an empty result. A complete global refresh can
    // then replace every previously saved Latest scope without reviving a live query.
    private val latestCache = File(app.cacheDir, "registry-source-latest-v1.json")
    private val latestScopes by lazy {
        runCatching {
            client.json.decodeFromString<Map<String, BundlesQueryData?>>(latestCache.readText())
                .filterValues { it == null || !it.catalogGeneration.isNullOrBlank() }
                .toMap(linkedMapOf())
        }.getOrElse { linkedMapOf() }
    }

    private fun rememberLatest(url: String, index: BundlesQueryData) {
        latestScopes.remove(url)
        latestScopes[url] = index
        while (latestScopes.size > 32) latestScopes.remove(latestScopes.keys.first())
    }

    private fun JsonObject.exactSourceUrl() =
        get("source")?.jsonObject?.get("url")?.jsonObject?.get("_eq")?.jsonPrimitive?.content

    // Resolve the source before filtering by version or channel. An alias is only a fallback.
    private fun List<BundleNode>.forSavedSource(url: String): List<BundleNode> {
        if (url.isBlank()) return this
        return filter { it.source?.url == url }.ifEmpty {
            filter { row -> row.source?.url?.let { sourceUrlMatches(it, url) } == true }
        }
    }

    private fun saveOfflineIndex(where: JsonObject, index: BundlesQueryData) {
        val url = where.exactSourceUrl()
        if (url == null) {
            saveCompleteIndex(savedIndex, index)
            if (latestScopes.isEmpty()) return
            for (entry in latestScopes.entries) {
                entry.setValue(index.copy(bundle = index.bundle.forSavedSource(entry.key)))
            }
        } else {
            if ("is_latest" !in where) {
                // All includes historical releases without Latest flags. Only an
                // empty history also gives a definitive answer for Latest.
                saveCompleteIndex(offlineIndexFile(where.toString()), index)
                app.cacheDir.listFiles { file -> file.name.startsWith("registry-scope-") && file.name.endsWith(".json") }
                    ?.sortedByDescending { it.lastModified() }?.drop(32)?.forEach { it.delete() }
                if (index.bundle.isNotEmpty()) return
            }
            // An exact query only supersedes aliases whose saved rows came from this exact URL.
            for ((alias, saved) in latestScopes) {
                if (alias == url || saved == null) continue
                if (saved.bundle.isNotEmpty() && saved.bundle.all { it.source?.url == url }) {
                    latestScopes[alias] = index
                }
            }
            rememberLatest(url, index)
        }
        saveCompleteIndex(latestCache, latestScopes)
    }

    // A picker refresh invalidates live reads but says nothing about a source's releases.
    private fun savedScope(filters: CatalogFilters): BundlesQueryData? {
        if (filters.isAppHistory()) {
            val cached = discoveryIndexes[filters.appHistoryKey()]?.second ?: return null
            val generation = appCacheGeneration()
            return cached.takeIf { generation == null || it.catalogGeneration == generation }
        }
        val key = filters.discoveryWhere().toString()
        discoveryIndexes[key]?.let { return it.second }
        if (filters.sourceUrl.isBlank()) return savedGlobalIndex()?.takeIf { !it.catalogGeneration.isNullOrBlank() }
        if (filters.release == "latest") return latestScopes[filters.sourceUrl]
        val index = runCatching {
            client.json.decodeFromString<BundlesQueryData>(offlineIndexFile(key).readText())
        }.getOrNull()
        return index?.takeIf { !it.catalogGeneration.isNullOrBlank() }
    }

    // An exact page is one ordering of this index. A complete scoped refresh supersedes
    // every ordering, including when the last release was withdrawn.
    internal suspend fun savedScopedPage(filters: CatalogFilters): ExternalBundlesPage? = withContext(Dispatchers.IO) {
        val index = discoveryMutex.withLock { savedScope(filters) }
            ?: return@withContext null
        val rows = index.bundle.forSavedSource(filters.sourceUrl).filter(filters::matchesBundle)
        // Without the compatibility index a package filter can only prove an empty scope.
        if (filters.packageName.isNotBlank() && !filters.isAppHistory() && rows.isNotEmpty()) return@withContext null
        ExternalBundlesPage(orderedBundles(rows, filters).map { it.toSnapshot() },
            ExternalBundlesEndpoints.REGISTRY_HOST, null, index.catalogGeneration)
    }

    // Only the browser may use stale results. Extend a saved page only from its own complete index.
    internal suspend fun savedBundles(filters: CatalogFilters, generation: String? = null): List<ExternalBundleSnapshot>? =
        withContext(Dispatchers.IO) {
            val rows = discoveryMutex.withLock {
                val scoped = savedScope(filters)
                val index = scoped ?: when {
                    filters.isAppHistory() -> null
                    filters.sourceUrl.isBlank() -> savedGlobalIndex()
                    // An empty cache after invalidation cannot establish the global snapshot's generation.
                    generation == null && filters.release == "latest" && discoveryIndexes.isNotEmpty() -> savedGlobalIndex()?.takeIf { global ->
                        discoveryIndexes.values.all { it.second.catalogGeneration == global.catalogGeneration }
                    }
                    else -> null
                }
                index?.takeIf { generation == null || it.catalogGeneration == generation }?.bundle
            } ?: return@withContext null
            val matching = rows.forSavedSource(filters.sourceUrl).filter(filters::matchesBundle)
            if (filters.packageName.isNotBlank() && !filters.isAppHistory() && matching.isNotEmpty()) return@withContext null
            orderedBundles(matching, filters).map { it.toSnapshot() }
        }

    private inline fun <reified T> saveCompleteIndex(target: File, data: T) {
        // Never let a partial refresh replace the last complete catalog.
        runCatching {
            val temp = File.createTempFile("registry-", ".tmp", app.cacheDir)
            try {
                temp.writeText(client.json.encodeToString(data))
                Files.move(temp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        }.onFailure {
            // An older index must not look current after a restart. Keep the explicit offline fallback.
            if (target != savedIndex) target.delete()
        }
    }

    private val sourceCache = File(app.cacheDir, "registry-sources-v1.json")

    private fun savedSources() = runCatching {
        client.json.decodeFromString<SourcesQueryData>(sourceCache.readText())
    }.getOrNull()

    // A first page has no cursor to bind it to a generation. Keep it with the
    // discovery indexes, not in the independent raw response cache.
    private val historyCache = File(app.cacheDir, "registry-history-v1.json")
    private fun HistoricalReleasePage.validPage(): Boolean {
        val ids = mutableSetOf<String>()
        return generation.isNotBlank() && data.all { it.id.isNotBlank() && ids.add(it.id) }
    }

    private val historyPages by lazy {
        runCatching {
            client.json.decodeFromString<Map<String, Pair<Long, HistoricalReleasePage>>>(historyCache.readText())
                .filterValues { it.second.validPage() }
                .toMap(linkedMapOf())
        }.getOrElse { linkedMapOf() }
    }

    // Keep the first-page generation across restarts without evicting complete offline scopes.
    // Access only under discoveryMutex, including publication by a later bundle lookup.
    private val appGenerationFile = File(app.cacheDir, "registry-app-generation-v1.json")
    private var appGeneration: String? = null

    private fun appCacheGeneration(): String? = appGeneration ?: runCatching {
        Json.decodeFromString<String>(appGenerationFile.readText()).takeIf { it.isNotBlank() }
    }.getOrNull()?.also { appGeneration = it } ?: discoveryIndexes.values.firstOrNull()?.second?.catalogGeneration

    private fun rememberAppGeneration(generation: String?) {
        if (generation.isNullOrBlank() || generation == appGeneration) return
        appGeneration = generation
        saveCompleteIndex(appGenerationFile, generation)
    }

    // Called under discoveryMutex after a complete list or a fresh registry lookup.
    private fun invalidateOtherGenerations(generation: String?, publishingIndex: Boolean = false) {
        rememberAppGeneration(generation)
        // Expire live reads without discarding the last complete offline page.
        var historyChanged = false
        for (entry in historyPages.entries) {
            val (savedAt, page) = entry.value
            if (savedAt != 0L && page.generation != generation) {
                entry.setValue(0L to page)
                historyChanged = true
            }
        }
        if (historyChanged) saveCompleteIndex(historyCache, historyPages)
        if (sourceCache.lastModified() > 0L && savedSources()?.catalogGeneration != generation) {
            sourceCache.setLastModified(0L)
        }
        val removed = discoveryIndexes.values.removeAll { it.second.catalogGeneration != generation }
        if (removed && !publishingIndex) saveCompleteIndex(indexCache, discoveryIndexes)
    }

    // The source lookup accepts aliases, but Discovery keys each exact URL separately.
    // Update previously saved scopes too, even when the picker already evicted them.
    private fun saveLatestLookup(urls: JsonObject, sourceUrl: String, prerelease: Boolean?, data: BundlesQueryData) {
        var changed = false
        val aliases = urls.getValue("_in").jsonArray.mapTo(linkedSetOf()) { it.jsonPrimitive.content }
        // A reply or a previously saved scope can use a different spelling of the host.
        latestScopes.keys.filterTo(aliases) { it.canonicalSourceOrigin() in aliases }
        data.bundle.mapNotNullTo(aliases) { it.source?.url }
        for (url in aliases) {
            if (latestScopes[url]?.catalogGeneration == data.catalogGeneration) continue
            if (prerelease == null) {
                if (url in latestScopes || url == sourceUrl || data.bundle.any { it.source?.url == url }) {
                    rememberLatest(url, data.copy(bundle = data.bundle.forSavedSource(url)))
                    changed = true
                }
            } else {
                // A partial check cannot replace a complete Latest snapshot. Retire only the
                // re-checked channel's saved rows; an empty remainder clears the snapshot.
                val saved = latestScopes[url] ?: continue
                if (saved.bundle.isEmpty()) continue
                val kept = saved.bundle.filterNot { it.isPrerelease == prerelease }
                if (kept.size != saved.bundle.size) {
                    latestScopes[url] = if (kept.isEmpty()) null else saved.copy(bundle = kept)
                    changed = true
                }
            }
        }
        if (changed) saveCompleteIndex(latestCache, latestScopes)
    }

    private suspend fun lookupBundles(
        where: JsonObject, limit: Int, forceRefresh: Boolean, host: String = ExternalBundlesEndpoints.REGISTRY_HOST,
        cacheSource: (List<BundleNode>) -> Boolean = { true },
        onRefresh: (BundlesQueryData) -> Unit = {},
        accepts: (List<BundleNode>) -> Boolean
    ): APIResponse<BundlesQueryData> {
        suspend fun lookup() = queryBundles(where, limit, host = host, forceRefresh = forceRefresh, cacheSource = cacheSource) { rows ->
            accepts(rows) && (!host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) ||
                rows.all { !it.version.isNullOrBlank() && it.hasArtifactUrl() })
        }
        if (!forceRefresh || !host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true)) {
            return lookup()
        }
        // Use the same lock order as Discovery. Publication must not overtake an earlier lookup.
        return withContext(Dispatchers.IO) {
            discoveryMutex.withLock {
                lookup().also { result ->
                    result.getOrNull()?.takeIf { cacheSource(it.bundle) }?.let {
                        invalidateOtherGenerations(it.catalogGeneration)
                        onRefresh(it)
                    }
                }
            }
        }
    }

    private fun BundleNode.hasArtifactUrl(): Boolean {
        val raw = downloadUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val url = runCatching { Url(raw) }.getOrNull() ?: return false
        return !ExternalBundlesEndpoints.isExternalBundlesHost(url.host.lowercase()) ||
            !ExternalBundlesEndpoints.isBundleApiPath(url.encodedPath)
    }

    private class BrowseRead(
        val onRetry: (suspend (Int) -> Unit)?, val budget: CatalogRequestBudget = CatalogRequestBudget()
    ) {
        var preview: (suspend (List<BundleNode>, String?) -> Unit)? = null
        var stale = false
    }

    // Wait outside the transport lock. Keep the completed prefix and retry only this offset.
    private suspend fun <T> BrowseRead?.retryPage(read: suspend () -> APIResponse<T>): APIResponse<T> {
        var ordinaryRetries = 0
        var probes = 0
        var cooldowns = 0
        while (true) {
            val result = read()
            val retry = (result as? APIResponse.Failure)?.error?.cause as? RetryPage ?: return result
            if (this == null || budget.remaining <= 0) return result
            val remaining = (retry.until - app.retryNow()).coerceAtLeast(0L)
            val hint = retry.d1Millis
            // A cooldown can be followed by another reader's 30s probe. Count the
            // original short hints separately, not the time left on a shared deadline.
            val requested = when {
                hint == null -> {
                    if (ordinaryRetries >= 2) return result
                    ordinaryRetries++
                    remaining
                }
                hint < 3_000L -> {
                    if (probes >= 4) return result
                    val backoff = hint shl probes
                    probes++
                    maxOf(remaining, backoff)
                }
                else -> {
                    if (cooldowns >= 4 || hint > 30_000L) return result
                    cooldowns++
                    maxOf(remaining, hint)
                }
            }
            // 11s + 2/4/8/16s leaves 1s of the shared 42s for five jitters.
            // The first wait may be an origin cooldown inherited from a strict lookup.
            val wait = requested + app.retryJitter(200L)
            if (wait > budget.remainingWait) return result
            budget.remainingWait -= wait
            onRetry?.invoke(((requested + 999) / 1000).toInt().coerceAtLeast(1))
            app.waitForRetry(wait)
        }
    }

    private class RetryPage(val until: Long, message: String, val d1Millis: Long? = null) : IOException(message)

    private suspend fun appHistoryIndex(filters: CatalogFilters, force: Boolean, browse: BrowseRead): BundlesQueryData {
        val key = filters.appHistoryKey()
        val generation = appCacheGeneration()
        discoveryIndexes[key]?.takeIf {
            !force && it.second.catalogGeneration == generation &&
                System.currentTimeMillis() - it.first in 0 until CACHE_TTL_MS
        }?.let { return it.second }
        val selection = appsIndex.exactAppBundles(filters.copy(query = ""), force, browse.budget,
            cacheGeneration = generation)
        val scope = filters.appBundleScope()
        val seen = mutableSetOf<Int>()
        val rows = mutableListOf<BundleNode>()
        // Use the same bounded ID groups as Apps qualification, never a global history scan.
        for (ids in selection.ids.chunked(70)) {
            val where = buildJsonObject {
                scope.forEach { (key, value) -> put(key, value) }
                put("catalog_id", buildJsonObject { put("_in", JsonArray(ids.map(::JsonPrimitive))) })
            }
            val batch = readBundleIndex(where, force, browse = browse, expectedGeneration = selection.generation)
            val remaining = ids.toMutableSet()
            check(batch.bundle.all { remaining.remove(it.catalogId) && seen.add(it.id) }) {
                "Catalog returned invalid pages"
            }
            rows += batch.bundle.filter { it.hasCurrentPatchMetadata() }
        }
        // Only the complete package index is reusable. It cannot replace the global Latest snapshot.
        return rememberDiscoveryIndex(key, BundlesQueryData(rows, catalogGeneration = selection.generation))
    }

    private suspend fun discoveryIndex(
        where: JsonObject, force: Boolean, browse: BrowseRead? = null
    ): BundlesQueryData {
        val key = where.toString()
        discoveryIndexes[key]?.takeIf {
            !force && System.currentTimeMillis() - it.first in 0 until CACHE_TTL_MS
        }?.let { return it.second }
        val index = readBundleIndex(where, force, browse = browse)
        if ("is_latest" in where) {
            val channels = mutableSetOf<Pair<String, Boolean>>()
            check(index.bundle.all { row ->
                val source = row.source?.url
                check(!source.isNullOrBlank()) { "Catalog returned a latest release without a source" }
                channels.add(source to row.isPrerelease)
            }) { "Catalog returned multiple latest releases for one channel" }
        }
        // Save complete offline results at publication, not when an unrelated
        // refresh or the live cache size limit evicts them.
        saveOfflineIndex(where, index)
        return rememberDiscoveryIndex(key, index)
    }

    private fun rememberDiscoveryIndex(key: String, index: BundlesQueryData): BundlesQueryData {
        invalidateOtherGenerations(index.catalogGeneration, publishingIndex = true)
        discoveryIndexes.remove(key)
        discoveryIndexes[key] = System.currentTimeMillis() to index
        while (discoveryIndexes.size > 8) discoveryIndexes.remove(discoveryIndexes.keys.first())
        saveCompleteIndex(indexCache, discoveryIndexes)
        return index
    }

    private suspend fun readBundleIndex(
        where: JsonObject, force: Boolean, newestFirst: Boolean = false, browse: BrowseRead? = null,
        limit: Int? = null, includeFallback: Boolean = true, validate: Boolean = true,
        expectedGeneration: String? = null
    ): BundlesQueryData {
        val rows = mutableListOf<BundleNode>()
        val exactSource = where.exactSourceUrl()
        val seenIds = mutableSetOf<Int>()
        var pageSize = 100
        var generation = expectedGeneration
        var stoppedEarly = false
        while (true) {
            val page = try {
                browse.retryPage {
                    queryBundles(where, pageSize, rows.size, forceRefresh = force,
                        includeReleaseNotes = false, cacheResponse = false, newestFirst = newestFirst,
                        browse = browse, historyGeneration = expectedGeneration)
                }.getOrThrow().let { data ->
                    check(generation == null || generation == data.catalogGeneration) {
                        "Catalog changed; refresh the catalog"
                    }
                    generation = data.catalogGeneration
                    data.bundle
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (error.cause !is SmallerPage || pageSize <= 1) throw error
                pageSize = (pageSize + 1) / 2
                continue
            }
            check(page.size <= pageSize) { "Catalog returned invalid pages" }
            check(page.all { seenIds.add(it.id) }) { "Catalog returned invalid pages" }
            rows += page
            if (browse != null && (page.size == pageSize || browse.stale)) {
                browse.preview?.invoke(rows, generation)
            }
            // A stale Worker page can help a cold browser, but never publish it as a fresh index.
            if (browse?.stale == true) throw IOException(app.getString(R.string.catalog_unavailable))
            if (page.size < pageSize) break
            if (limit != null && rows.size >= limit) {
                stoppedEarly = true
                break
            }
        }
        // Null created_at rows sort last on the server but releaseTime() falls back to
        // repo_pushed_at. Pull only that sparse fallback stream when the main page stopped
        // early, then rank the combined candidates client-side.
        val candidates = if (stoppedEarly && includeFallback) {
            val nullableWhere = buildJsonObject {
                put("_and", buildJsonArray {
                    add(where)
                    add(buildJsonObject {
                        put("_or", buildJsonArray {
                            add(buildJsonObject { put("created_at", buildJsonObject { put("_is_null", true) }) })
                            add(buildJsonObject { put("created_at", buildJsonObject { put("_eq", "") }) })
                        })
                    })
                })
            }
            val fallback = readBundleIndex(nullableWhere, force, newestFirst = true,
                includeFallback = false, validate = false)
            check(generation == fallback.catalogGeneration) { "Catalog changed; refresh the catalog" }
            (rows + fallback.bundle).distinctBy { it.id }
        } else rows
        val selected = if (limit == null) candidates else candidates.newestReleases().take(limit)
        if (validate) {
            check(selected.all { !it.version.isNullOrBlank() }) { "Catalog returned a release without a version" }
            check(exactSource == null || selected.all { it.source?.url == exactSource }) {
                "Catalog returned a different source"
            }
        }
        return BundlesQueryData(selected, catalogGeneration = generation)
    }

    private suspend fun matchingPackages(filters: CatalogFilters, force: Boolean): List<String> {
        if (filters.exactPackage) return listOf(filters.packageName.substringBefore('@'))
        val names = mutableListOf<String>()
        val lookup = filters.copy(query = "", packageName = filters.packageName.substringBefore('@'),
            sourceUrl = "", version = "", bundleType = "", release = "all")
        var offset = 0
        while (true) {
            val page = readAppsPage(lookup, offset, force).getOrThrow().apps
            names += page.mapNotNull { it.name }
            if (page.size < 30) break
            offset += page.size
        }
        return names.distinct()
    }

    private suspend fun compatibleBundleIds(
        names: List<String>, appVersion: String?, candidates: List<BundleNode>, force: Boolean,
        budget: CatalogRequestBudget
    ): Set<Int> {
        if (names.isEmpty() || candidates.isEmpty()) return emptySet()
        val identity = candidates.joinToString("|") { "${it.id}:${it.fileHash}:${it.downloadUrl}:${it.hasCurrentPatchMetadata()}:${it.patchCount}" }
        val key = MessageDigest.getInstance("SHA-256").digest(
            "${names.joinToString("|")}|$appVersion|$identity".toByteArray())
            .joinToString("") { "%02x".format(it) }
        compatibilityCache[key]?.takeIf {
            !force && System.currentTimeMillis() - it.first in 0 until CACHE_TTL_MS
        }?.let { return it.second }
        suspend fun scan(ids: List<Int>): Set<Int> {
            if (ids.isEmpty()) return emptySet()
            val found = mutableSetOf<Int>()
            var offset = 0
            try {
                while (true) {
                    val rows = graphql<BundleIdsQueryData>(BUNDLE_IDS_QUERY, buildJsonObject {
                        put("where", scopedPackagePatchWhere(ids, names, appVersion))
                        put("package", names.singleOrNull()?.let(::JsonPrimitive) ?: JsonNull)
                        put("offset", offset)
                    }, forceRefresh = force, requestBudget = budget).getOrThrow().patch
                    found += rows.map { it.bundleId }
                    if (rows.size < 100) return found
                    offset += rows.size
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val budgetExceeded = error.message.orEmpty().let {
                    it.contains("too many shards", true) || it.contains("catalog budget", true) ||
                        it.contains("too many catalog files", true) || it.contains("Cloudflare 1102", true)
                }
                if ((!budgetExceeded && error.cause !is SmallerPage) || ids.size <= 1) throw error
                // Split only when necessary; never fall back to an unscoped full-catalog scan.
                val middle = ids.size / 2
                return scan(ids.take(middle)) + scan(ids.drop(middle))
            }
        }
        val result = scan(candidates.filter { it.hasCurrentPatchMetadata() }.map { it.id })
        compatibilityCache[key] = System.currentTimeMillis() to result
        while (compatibilityCache.size > 128) compatibilityCache.remove(compatibilityCache.keys.first())
        return result
    }

    suspend fun getBundleById(
        bundleId: Int,
        apiHost: String = ExternalBundlesEndpoints.REGISTRY_HOST,
        forceRefresh: Boolean = false,
        cacheRelease: (ExternalBundleSnapshot) -> Boolean = { true }
    ): APIResponse<ExternalBundleSnapshot?> {
        // Numeric identities from older catalogs must never be looked up in the new registry.
        val host = apiHost.takeIf(ExternalBundlesEndpoints::isExternalBundlesHost)
            ?: ExternalBundlesEndpoints.REGISTRY_HOST
        return lookupBundles(buildJsonObject { put("id", buildJsonObject { put("_eq", bundleId) }) },
            1, forceRefresh, host, cacheSource = { rows ->
                rows.isEmpty() || rows.singleOrNull()?.toSnapshot(host)?.let(cacheRelease) == true
            }) { rows ->
            rows.isEmpty() || rows.singleOrNull()?.id == bundleId
        }.transform { it.bundle.singleOrNull()?.toSnapshot(host) }
    }

    suspend fun getLatestBundle(owner: String, repo: String, prerelease: Boolean) =
        latest(owner, repo, prerelease)

    suspend fun getLatestBundleAny(owner: String, repo: String) = latest(owner, repo, null)

    suspend fun getLatestBundleForSource(sourceUrl: String, prerelease: Boolean?, forceRefresh: Boolean = false) =
        getBundleForSource(sourceUrl, prerelease, forceRefresh = forceRefresh)

    suspend fun getBundleForSource(
        sourceUrl: String, prerelease: Boolean?, version: String = "latest", forceRefresh: Boolean = false,
        cacheRelease: (ExternalBundleSnapshot) -> Boolean = { true }
    ): APIResponse<ExternalBundleSnapshot?> {
        val urls = sourceUrlComparison(sourceUrl)
        val latest = version.equals("latest", true)
        return lookupBundles(buildJsonObject {
            put("source", buildJsonObject { put("url", urls) })
            if (latest) put("is_latest", comparison(true)) else put("version", comparison(version))
            prerelease?.let { put("is_prerelease", comparison(it)) }
        }, 3, forceRefresh = forceRefresh, cacheSource = { rows ->
            rows.isEmpty() || rows.selectRelease()?.toSnapshot()?.let(cacheRelease) == true
        }, onRefresh = { data ->
            if (latest) saveLatestLookup(urls, sourceUrl, prerelease, data)
        }) { rows ->
            // An empty channel is authoritative. A foreign or ambiguous result is not.
            rows.isEmpty() || (rows.all { row ->
                urls.acceptsSource(row.source?.url) &&
                    (prerelease == null || row.isPrerelease == prerelease) && (latest || row.version == version)
            } && rows.distinctBy { it.id }.size == rows.size && rows.selectRelease() != null)
        }.transform { it.bundle.selectRelease()?.toSnapshot() }
    }

    private suspend fun latest(owner: String, repo: String, prerelease: Boolean?) =
        queryBundles(buildJsonObject {
            put("source", sourceIdentity(owner, repo))
            put("is_latest", comparison(true))
            prerelease?.let { put("is_prerelease", comparison(it)) }
        }, 3).transform { data ->
            data.bundle.selectRelease()?.takeIf { prerelease == null || it.isPrerelease == prerelease }?.toSnapshot()
        }

    private fun BundleNode.releaseTime() = (createdAt?.takeIf { it.isNotBlank() } ?: source?.sourceMetadata?.repoPushedAt)
        ?.let { runCatching { parseReleaseTimestamp(it.trim()) }.getOrNull() }

    // The registry marks one release per channel as latest. A third row or a duplicate
    // channel makes the choice ambiguous. A numeric ID says nothing about release time.
    private fun List<BundleNode>.selectRelease(): BundleNode? {
        if (size != 2) return singleOrNull()
        val stable = singleOrNull { !it.isPrerelease } ?: return null
        val preview = singleOrNull { it.isPrerelease } ?: return null
        val stableTime = stable.releaseTime() ?: return preview
        val previewTime = preview.releaseTime() ?: return stable
        return if (previewTime > stableTime) preview else stable
    }

    suspend fun getBundleHistory(
        owner: String, repo: String, prerelease: Boolean? = null, limit: Int = 30,
        sourceUrl: String? = null,
        includeReleaseNotes: Boolean = true,
        forceRefresh: Boolean = false
    ): APIResponse<List<ExternalBundleSnapshot>> = catalogResult {
        if (limit <= 0) return@catalogResult emptyList()
        // Discovery selects an exact catalog URL. Share its All index with the version
        // picker. Installed sources can still need aliases.
        val discoverySource = !sourceUrl.isNullOrBlank() && owner.isBlank() && repo.isBlank() && prerelease == null
        val aliases = sourceUrl?.takeUnless { discoverySource || it.isBlank() }?.let(::sourceUrlComparison)
        val where = if (discoverySource) {
            CatalogFilters(sourceUrl = sourceUrl.orEmpty(), release = "all").bundleWhere()
        } else buildJsonObject {
            put("source", if (aliases == null) sourceIdentity(owner, repo)
                else buildJsonObject { put("url", aliases) })
            prerelease?.let { put("is_prerelease", comparison(it)) }
        }
        // A matching URL does not authorize contradictory names on either the index
        // or the cached detail reply. Missing names can still use the requested URL.
        val publisher = DiscoveryChangelogOrigin(owner, repo, prerelease,
            if (sourceUrl?.startsWith("https://github.com/", true) == true ||
                sourceUrl?.startsWith("http://github.com/", true) == true) "github.com" else null)
        fun BundleNode.matchesPublisher(): Boolean {
            if (discoverySource) return true
            val names = source?.sourceMetadata ?: return true
            return publisher.matches(publisher.copy(
                owner = names.ownerName.orEmpty().trim(), repo = names.repoName.orEmpty().trim()
            ))
        }
        // Restart once if the notes belong to a different generation. Never mix releases.
        suspend fun history(force: Boolean): List<ExternalBundleSnapshot>? {
            // Installed changelogs need only the requested newest rows. A partial
            // result cannot populate the browser's complete version index.
            val index = if (discoverySource) discoveryMutex.withLock { discoveryIndex(where, force) }
                else readBundleIndex(where, force, newestFirst = true, limit = limit)
            if (!discoverySource) {
                check(index.bundle.all { row ->
                    if (prerelease != null && row.isPrerelease != prerelease) return@all false
                    val source = row.source ?: return@all false
                    val metadata = source.sourceMetadata
                    when {
                        aliases != null -> aliases.acceptsSource(source.url) && row.matchesPublisher()
                        metadata != null -> metadata.ownerName == owner && metadata.repoName == repo
                        else -> source.url == "https://github.com/$owner/$repo"
                    }
                }) { "Catalog returned history for a different source or channel" }
            }
            val newest = index.bundle.newestReleases().take(limit)
            if (!includeReleaseNotes) return newest.map { it.toSnapshot() }

            // Each description opens a catalog file. Fetch notes only for the selected releases.
            return newest.chunked(30).flatMap { rows ->
                val ids = JsonArray(rows.map { JsonPrimitive(it.id) })
                val selected = rows.associateBy { it.id }
                val details = queryBundles(buildJsonObject {
                    put("id", buildJsonObject { put("_in", ids) })
                }, rows.size, forceRefresh = force, historyGeneration = index.catalogGeneration) { replies ->
                    val seen = mutableSetOf<Int>()
                    replies.size == rows.size && replies.all { reply ->
                        val original = selected[reply.id] ?: return@all false
                        seen.add(reply.id) && reply.catalogId == original.catalogId &&
                            reply.matchesPublisher() && reply.matchesSnapshotIdentity(original.toSnapshot(), aliases) == true
                    }
                }.getOrThrow()
                if (details.catalogGeneration != index.catalogGeneration) return null
                val byId = details.bundle.associateBy { it.id }
                rows.map { row -> row.toSnapshot().copy(description = byId.getValue(row.id).description) }
            }
        }
        history(forceRefresh) ?: history(true) ?: error("Catalog changed; refresh release history")
    }

    private fun matchingSourceOptions() = savedSources()?.takeIf { saved ->
        saved.catalogGeneration.isNotBlank() && discoveryIndexes.values.all {
            it.second.catalogGeneration == saved.catalogGeneration
        }
    }?.source

    internal suspend fun savedSourceOptions(): List<SourceNode>? = withContext(Dispatchers.IO) {
        discoveryMutex.withLock { savedSources()?.takeIf { it.catalogGeneration.isNotBlank() }?.source }
    }

    suspend fun getSources(forceRefresh: Boolean = false): APIResponse<List<SourceNode>> = catalogResult {
        discoveryMutex.withLock {
            // Never cache page zero independently of the remainder of the source list.
            if (!forceRefresh && System.currentTimeMillis() - sourceCache.lastModified() in 0 until CACHE_TTL_MS) {
                matchingSourceOptions()?.let { return@withLock it }
            }
            val browse = BrowseRead(null)
            val sources = mutableListOf<SourceNode>()
            val urls = mutableSetOf<String>()
            var generation: String? = null
            do {
                val page = browse.retryPage {
                    graphql<SourcesQueryData>(SOURCES_QUERY, buildJsonObject {
                        put("offset", sources.size)
                    }, forceRefresh = forceRefresh, cacheResponse = false, browse = browse)
                }.getOrThrow()
                check(generation == null || generation == page.catalogGeneration) { "Catalog changed; refresh sources" }
                check(page.source.size <= 100 && page.source.all { !it.url.isNullOrBlank() && urls.add(it.url) }) {
                    "Invalid catalog source list"
                }
                generation = page.catalogGeneration
                sources += page.source
            } while (page.source.size == 100)
            val complete = SourcesQueryData(sources, checkNotNull(generation))
            invalidateOtherGenerations(complete.catalogGeneration)
            saveCompleteIndex(sourceCache, complete)
            sources
        }
    }

    suspend fun getApps(filters: CatalogFilters, offset: Int = 0, forceRefresh: Boolean = false):
        APIResponse<List<PackageNode>> = getAppsPage(filters, offset, forceRefresh).transform { it.apps }

    suspend fun getAppsPage(filters: CatalogFilters, offset: Int = 0, forceRefresh: Boolean = false):
        APIResponse<ExternalAppsPage> {
        if (offset != 0) return readAppsPage(filters, offset, forceRefresh)
        // Serialize first pages with bundle refreshes in the same lock order as readBundles.
        return withContext(Dispatchers.IO) {
            discoveryMutex.withLock {
                readAppsPage(filters, offset, forceRefresh, if (forceRefresh) null else appCacheGeneration())
                    .also { rememberAppGeneration(it.getOrNull()?.catalogGeneration) }
            }
        }
    }

    private suspend fun readAppsPage(filters: CatalogFilters, offset: Int, forceRefresh: Boolean,
        cacheGeneration: String? = null): APIResponse<ExternalAppsPage> {
        if (filters.release != "all" || filters.sourceUrl.isNotBlank() ||
            filters.bundleType.isNotBlank() || filters.version.isNotBlank() ||
            filters.packageName.substringAfter('@', "").isNotBlank()) {
            return appsIndex.getAppsPage(filters, offset, forceRefresh && offset == 0, cacheGeneration)
                .transform { ExternalAppsPage(it.apps, it.catalogGeneration) }
        }
        val where = buildJsonObject {
            val q = filters.query.trim()
            if (q.isNotBlank()) put("_or", buildJsonArray {
                add(buildJsonObject { put("name", comparison(q, "_ilike", true)) })
                add(buildJsonObject { put("app_name", comparison(q, "_ilike", true)) })
            })
            if (filters.packageName.isNotBlank()) {
                val parts = filters.packageName.split('@', limit = 2)
                put("name", if (filters.exactPackage) comparison(parts[0])
                    else comparison(parts[0], "_ilike", true))
                parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { version ->
                    put("_and", buildJsonArray {
                        add(buildJsonObject { put("_or", buildJsonArray {
                            add(buildJsonObject { put("version", comparison(version)) })
                            add(buildJsonObject { put("version", buildJsonObject { put("_is_null", true) }) })
                        }) })
                    })
                }
            }
        }
        val browse = BrowseRead(null)
        return browse.retryPage {
            graphql<AppsQueryData>(APPS_QUERY, buildJsonObject {
                put("where", where); put("offset", offset)
            }, forceRefresh = forceRefresh, browse = browse,
                cacheMatches = { cacheGeneration == null || it.catalogGeneration == cacheGeneration })
        }.transform { ExternalAppsPage(it.packages, it.catalogGeneration) }
    }

    suspend fun getAppMetadata(names: List<String>): APIResponse<List<PackageNode>> {
        val result = mutableListOf<PackageNode>()
        for (chunk in names.distinct().sorted().chunked(100)) {
            when (val response = graphql<AppMetadataQueryData>(APP_METADATA_QUERY, buildJsonObject {
                put("names", JsonArray(chunk.map(::JsonPrimitive)))
            })) {
                is APIResponse.Success -> result += response.data.packages
                is APIResponse.Error -> return APIResponse.Error(response.error)
                is APIResponse.Failure -> return APIResponse.Failure(response.error)
            }
        }
        return APIResponse.Success(result)
    }

    suspend fun getBundleReleasePage(sourceUrl: String, version: String, artifactUrl: String? = null): APIResponse<String?> {
        // An archived artifact may have a different tag from its manifest version.
        val catalogId = artifactUrl?.takeIf(String::isNotBlank)?.let { url ->
            graphql<HistoricalBundlesData>("""
                query ReleaseArtifact(${"$"}where: bundle_bool_exp!) {
                  catalog_generation
                  historical_bundles(where: ${"$"}where, limit: 1) { id catalog_id }
                }
            """, buildJsonObject {
                put("where", buildJsonObject { put("download_url", comparison(url)) })
            }).getOrNull()?.bundles?.firstOrNull()?.catalogId
        }
        if (catalogId == null && version.isBlank()) return APIResponse.Success(null)
        return graphql<HistoricalReleasesData>("""
            query BundleReleasePage(${"$"}source: String!, ${"$"}version: String, ${"$"}bundle: String) {
              historical_releases(source: ${"$"}source, version: ${"$"}version, bundle_id: ${"$"}bundle, limit: 1) {
                generation
                data { id release_url }
              }
            }
        """, buildJsonObject {
            put("source", sourceUrl)
            put("version", if (catalogId != null) JsonNull else JsonPrimitive(version))
            put("bundle", catalogId?.let(::JsonPrimitive) ?: JsonNull)
        }).transform { it.releases.data.firstOrNull()?.releaseUrl }
    }

    suspend fun getReleaseHistory(sourceUrl: String, after: String? = null,
        forceRefresh: Boolean = false): APIResponse<HistoricalReleasePage> = catalogResult {
        suspend fun fetchPage() = graphql<HistoricalReleasesData>(CatalogHistoryQueries.RELEASES, buildJsonObject {
            put("source", sourceUrl); put("after", after?.let(::JsonPrimitive) ?: JsonNull)
            put("limit", 20)
        }, forceRefresh = forceRefresh, cacheResponse = after != null).getOrThrow().releases
        if (after != null) return@catalogResult fetchPage()
        discoveryMutex.withLock {
            historyPages[sourceUrl]?.takeIf {
                !forceRefresh && System.currentTimeMillis() - it.first in 0 until CACHE_TTL_MS
            }?.let { return@withLock it.second }
            val page = try {
                fetchPage()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                // An explicit refresh must still report failure. Only a first-page read may use stale history.
                if (!forceRefresh) historyPages[sourceUrl]?.let { return@withLock it.second }
                throw failure
            }
            invalidateOtherGenerations(page.generation)
            historyPages[sourceUrl] = System.currentTimeMillis() to page
            while (historyPages.size > 8) historyPages.remove(historyPages.keys.first())
            saveCompleteIndex(historyCache, historyPages)
            page
        }
    }

    suspend fun getHistoricalRelease(id: String, generation: String): APIResponse<HistoricalRelease> =
        catalogResult {
            val response = graphql<HistoricalReleaseData>(CatalogHistoryQueries.RELEASE,
                buildJsonObject { put("id", id) }, cacheIdentity = generation,
                cacheMatches = { it.generation == generation && it.release?.id == id }).getOrThrow()
            requireHistoryGeneration(response.generation, generation)
            val release = response.release ?: error(app.getString(R.string.catalog_release_metadata_unavailable))
            require(release.id == id) { "Release metadata did not match the selected release" }
            if (release.metadataDocumentUrl == null) return@catalogResult release
            val original = historicalDocument(id, generation)
            fun text(key: String) = (original[key] as? JsonPrimitive)?.contentOrNull
            val upstream = original["raw_metadata"] as? JsonObject
            release.copy(changelog = text("changelog") ?: text("body") ?: text("description")
                ?: (upstream?.get("body") as? JsonPrimitive)?.contentOrNull
                ?: (upstream?.get("description") as? JsonPrimitive)?.contentOrNull ?: release.changelog,
                releaseNotes = text("release_notes") ?: release.releaseNotes)
        }

    suspend fun getHistoricalBundles(
        release: HistoricalRelease, generation: String, pickerSourceUrl: String? = null,
    ): APIResponse<List<ExternalBundleSnapshot>> = catalogResult {
        val result = mutableListOf<ExternalBundleSnapshot>()
        for (ids in release.bundleIds.distinct().chunked(70)) {
            val data = queryHistoricalBundles(buildJsonObject {
                put("catalog_id", buildJsonObject { put("_in", JsonArray(ids.map(::JsonPrimitive))) })
            }, generation) { page ->
                val seen = mutableSetOf<String>()
                page.bundles.all { row ->
                    val id = row.catalogId
                    !id.isNullOrBlank() && id in ids && seen.add(id) &&
                        (pickerSourceUrl == null || row.toSnapshot().matchesPickerRelease(release, pickerSourceUrl))
                }
            }.getOrThrow()
            requireHistoryGeneration(data.generation, generation)
            result += data.bundles.map { it.toSnapshot().copy(historicalGeneration = generation) }
        }
        result
    }

    private suspend fun queryHistoricalBundles(
        where: JsonObject,
        generation: String,
        matches: (HistoricalBundlesData) -> Boolean = { true },
    ) = graphql<HistoricalBundlesData>(CatalogHistoryQueries.BUNDLES, buildJsonObject {
        put("where", where); put("generation", generation)
    }, cacheIdentity = generation, cacheMatches = { it.generation == generation }, accepts = matches)

    private fun BundleNode.matchesHistoricalSnapshot(bundle: ExternalBundleSnapshot): Boolean {
        val nodeSource = source?.url?.trimEnd('/')
        val nodeType = bundleType.orEmpty()
        return nodeSource == bundle.sourceUrl.trimEnd('/') &&
            version == bundle.version &&
            (bundle.bundleType.isBlank() || nodeType == bundle.bundleType) &&
            isPrerelease == bundle.isPrerelease &&
            (bundle.downloadUrl.isNullOrBlank() || downloadUrl == bundle.downloadUrl) &&
            (bundle.fileHash.isNullOrBlank() || fileHash == bundle.fileHash)
    }

    private fun requireHistoryGeneration(actual: String, expected: String) {
        require(actual == expected) { "Catalog changed; refresh release history" }
    }

    private suspend fun historicalDocument(id: String, generation: String): JsonObject {
        // A chunk can be valid Base64 but part of an invalid document. Cache only the complete object.
        val identity = buildJsonObject { put("id", id); put("generation", generation) }.toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = File(cacheDir, "document-$digest.json")
        if (System.currentTimeMillis() - file.lastModified() in 0 until CACHE_TTL_MS) {
            runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()?.let { return it }
        }
        val bytes = java.io.ByteArrayOutputStream()
        var total: Int? = null
        var offset = 0
        while (true) {
            val pageOffset = offset
            val page = graphql<HistoricalDocumentData>(CatalogHistoryQueries.DOCUMENT,
                buildJsonObject { put("id", id); put("offset", pageOffset) },
                cacheIdentity = generation, cacheResponse = false).getOrThrow()
            requireHistoryGeneration(page.generation, generation)
            val document = page.release?.document ?: error(app.getString(R.string.catalog_release_document_unavailable))
            require(document.encoding == "base64" && document.totalBytes in 0..8 * 1024 * 1024) {
                "Release document is too large to display"
            }
            require(total == null || total == document.totalBytes) { "Release document changed" }
            total = document.totalBytes
            val chunk = java.util.Base64.getDecoder().decode(document.data)
            require(bytes.size() + chunk.size <= document.totalBytes) { "Invalid release document" }
            bytes.write(chunk)
            val next = document.nextOffset
            if (next == null) {
                require(bytes.size() == document.totalBytes) { "Incomplete release document" }
                break
            }
            require(next == bytes.size() && next > offset) { "Invalid release document cursor" }
            offset = next
        }
        val original = Json.parseToJsonElement(bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)).jsonObject
        saveCompleteIndex(file, original)
        return original
    }

    private suspend fun <T> catalogResult(block: suspend () -> T): APIResponse<T> =
        withContext(Dispatchers.IO) {
            try {
                APIResponse.Success(block())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failure(app.networkWarningMessage(error) ?: error.message ?: app.getString(R.string.catalog_request_failed))
            }
        }

    suspend fun getBundlePatches(bundle: ExternalBundleSnapshot): APIResponse<List<ExternalBundlePatch>> {
        val host = bundle.apiHost.ifBlank { ExternalBundlesEndpoints.REGISTRY_HOST }
        val identity = buildJsonObject { put("id", buildJsonObject { put("_eq", bundle.bundleId) }) }
        val generation = bundle.historicalGeneration
        val current = if (generation != null) {
            val response = queryHistoricalBundles(identity, generation) { data ->
                data.bundles.singleOrNull()?.let { it.id == bundle.bundleId && it.matchesHistoricalSnapshot(bundle) } == true
            }
            when (response) {
                is APIResponse.Success -> {
                    if (response.data.generation != generation) {
                        return failure("Catalog changed; refresh release history")
                    }
                    response.data.bundles.firstOrNull()
                }
                is APIResponse.Error -> return APIResponse.Error(response.error)
                is APIResponse.Failure -> return APIResponse.Failure(response.error)
            }
        } else queryBundles(identity, 1, host = host, forceRefresh = true,
            includeReleaseNotes = false)
            .getOrNull()?.bundle?.firstOrNull()
        if (current == null) return failure(app.getString(R.string.catalog_bundle_metadata_unavailable))
        // A zero count can mean stale metadata, not an empty bundle. Check freshness
        // before discarding those flags when converting the catalog row to a snapshot.
        if (!current.hasCurrentPatchMetadata()) {
            return failure(app.getString(R.string.catalog_patch_metadata_unavailable))
        }
        val node = current.toSnapshot(host)
        if (node.sourceUrl.trimEnd('/') != bundle.sourceUrl.trimEnd('/') ||
            node.version != bundle.version ||
            (bundle.bundleType.isNotBlank() && node.bundleType != bundle.bundleType) ||
            node.isPrerelease != bundle.isPrerelease ||
            (!bundle.downloadUrl.isNullOrBlank() && node.downloadUrl != bundle.downloadUrl) ||
            (!bundle.fileHash.isNullOrBlank() && node.fileHash != bundle.fileHash)) {
            return failure(if (generation == null)
                app.getString(R.string.catalog_bundle_changed_discovery)
                else app.getString(R.string.catalog_bundle_changed_history))
        }
        val artifactIdentity = listOf(bundle.fileHash, bundle.downloadUrl, bundle.version,
            bundle.bundleType, bundle.patchCount).joinToString("|")
        val result = mutableListOf<ExternalBundlePatch>()
        var offset = 0
        val pageSize = if (host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true)) 30 else 20
        while (true) {
            val page = graphql<PatchesQueryData>(when {
                generation != null -> CatalogHistoryQueries.PATCHES
                host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) -> PATCHES_QUERY
                else -> LEGACY_PATCHES_QUERY
            }, buildJsonObject {
                put("id", bundle.bundleId); put("offset", offset); put("limit", pageSize)
                generation?.let { put("generation", it) }
            }, host, cacheIdentity = "$artifactIdentity|$generation")
            when (page) {
                is APIResponse.Success -> {
                    for (patch in page.data.patch) {
                        val links = patch.patchPackages.toMutableList()
                        var linkOffset = links.size
                        while (linkOffset > 0 && linkOffset % 100 == 0) {
                            when (val extra = graphql<PatchLinksQueryData>(when {
                                generation != null -> CatalogHistoryQueries.LINKS
                                host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) -> PATCH_LINKS_QUERY
                                else -> LEGACY_PATCH_LINKS_QUERY
                            }, buildJsonObject {
                                put("id", patch.id); put("offset", linkOffset)
                                generation?.let { put("generation", it) }
                            }, host, cacheIdentity = "$artifactIdentity|$generation")) {
                                is APIResponse.Success -> {
                                    links += extra.data.links
                                    if (extra.data.links.size < 100) break
                                    linkOffset += extra.data.links.size
                                }
                                is APIResponse.Error -> return APIResponse.Error(extra.error)
                                is APIResponse.Failure -> return APIResponse.Failure(extra.error)
                            }
                        }
                        result += patch.copy(patchPackages = links).toPatch()
                    }
                    if (page.data.patch.size < pageSize) break
                    offset += page.data.patch.size
                }
                is APIResponse.Error -> return APIResponse.Error(page.error)
                is APIResponse.Failure -> return APIResponse.Failure(page.error)
            }
        }
        if (result.size < bundle.patchCount) return failure(app.getString(R.string.catalog_patch_metadata_unavailable))
        return APIResponse.Success(result)
    }

    private fun sourceIdentity(owner: String, repo: String) = buildJsonObject {
        put("source_metadatum", buildJsonObject {
            put("owner_name", comparison(owner)); put("repo_name", comparison(repo))
        })
    }

    private suspend fun queryBundles(
        where: JsonObject, limit: Int, offset: Int = 0,
        host: String = ExternalBundlesEndpoints.REGISTRY_HOST,
        forceRefresh: Boolean = false, includeReleaseNotes: Boolean = true,
        historyGeneration: String? = null,
        cacheResponse: Boolean = true,
        newestFirst: Boolean = false,
        browse: BrowseRead? = null,
        cacheSource: (List<BundleNode>) -> Boolean = { true },
        accepts: (List<BundleNode>) -> Boolean = { true }
    ): APIResponse<BundlesQueryData> {
        val registry = host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true)
        // D1 handles date windows on the scoped bundle root. For ID-ordered indexes
        // it can instead look up the source first and page by foreign key.
        val source = where["source"]?.takeIf { registry && !newestFirst }
        val aliases = ((source as? JsonObject)?.get("url") as? JsonObject)?.get("_in") as? JsonArray
        val sourceLimit = (aliases?.size ?: 1) + 1
        val variables = buildJsonObject {
            if (source != null) {
                put("source", source)
                put("sourceLimit", sourceLimit)
            }
            put("where", if (source == null) where else JsonObject(where - "source"))
            put("limit", limit.coerceIn(1, 100))
            put("offset", offset)
            put("includeReleaseNotes", includeReleaseNotes)
            put("order", buildJsonArray {
                if (newestFirst) add(buildJsonObject { put("created_at", "desc") })
                add(buildJsonObject { put("id", "asc") })
            })
        }
        // Only the public global browse query may use the Worker's stale fallback. A generation
        // field opts out of that path; the response header carries the same snapshot identity.
        val query = when {
            !registry -> LEGACY_BUNDLES_QUERY
            browse != null && historyGeneration == null -> BROWSE_QUERY
            else -> BUNDLES_QUERY
        }
        if (source == null) return graphql<BundlesQueryData>(query,
            variables, host, forceRefresh, browse = browse, cacheIdentity = historyGeneration?.let { "history:$it" }.orEmpty(),
            requestBudget = if (historyGeneration != null) browse?.budget else null,
            cacheResponse = cacheResponse, cacheable = { cacheSource(it.bundle) },
            // A different generation triggers a restart, not an identity error or a cache write.
            cacheMatches = { historyGeneration == null || it.catalogGeneration == historyGeneration }
        ) { accepts(it.bundle) }
        return graphql<SourceBundlesQueryData>(SOURCE_BUNDLES_QUERY, variables, host, forceRefresh,
            browse = browse, cacheResponse = cacheResponse,
            cacheable = { data -> cacheSource(data.source.flatMap { it.bundles }) }) { data ->
            // Alias parents with no qualifying release do not make a unique lookup ambiguous.
            // Exact paged reads still require the same single parent after the first page.
            data.source.size < sourceLimit && (offset == 0 || data.source.size == 1) &&
                data.source.count { it.bundles.isNotEmpty() } <= 1 && accepts(data.source.flatMap { it.bundles })
        }.transform { data ->
            BundlesQueryData(data.source.flatMap { it.bundles }, catalogGeneration = data.catalogGeneration)
        }
    }

    private fun generationFieldsHaveStringValues(text: String): Boolean {
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return false
        val data = root["data"] ?: return true
        // The lenient DTO decoder would coerce numeric catalog IDs to strings.
        fun validId(value: JsonElement?) = value is JsonPrimitive && value.isString && value.content.isNotBlank()
        fun validRelease(value: JsonElement): Boolean {
            val row = value as? JsonObject ?: return false
            if (!validId(row["id"])) return false
            val ids = row["bundle_ids"] ?: return true
            return ids is JsonArray && ids.all(::validId) && ids.distinct().size == ids.size
        }
        val releases = (data as? JsonObject)?.get("historical_releases") as? JsonObject
        val rows = releases?.get("data") as? JsonArray
        if (rows != null && !rows.all(::validRelease)) return false
        // Document chunks select only document, not the release identity.
        val detail = (data as? JsonObject)?.get("historical_release") as? JsonObject
        if (detail != null && ("id" in detail || "bundle_ids" in detail) && !validRelease(detail)) return false
        val bundles = (data as? JsonObject)?.get("bundle") as? JsonArray
        if (bundles != null && bundles.any { row ->
                val id = (row as? JsonObject)?.get("catalog_id")
                id != null && id !is JsonNull && !validId(id)
            }) return false
        val history = (data as? JsonObject)?.get("historical_bundles") as? JsonArray
        if (history != null && history.any { row ->
                val id = (row as? JsonObject)?.get("catalog_id") as? JsonPrimitive
                id == null || !id.isString || id.content.isBlank()
            }) return false
        fun valid(element: JsonElement): Boolean = when (element) {
            is JsonObject -> element.all { (key, value) ->
                if (key == "catalog_generation" || key == "generation") {
                    value is JsonPrimitive && value.isString && value.content.isNotBlank()
                } else valid(value)
            }
            is JsonArray -> element.all(::valid)
            else -> true
        }
        return valid(data)
    }

    private fun validGeneration(host: String, data: Any?): Boolean {
        if (!host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true)) return true
        return when (data) {
            is BundlesQueryData -> !data.catalogGeneration.isNullOrBlank()
            is AppsQueryData -> data.catalogGeneration.isNotBlank()
            is SourceBundlesQueryData -> data.catalogGeneration.isNotBlank()
            is SourcesQueryData -> data.catalogGeneration.isNotBlank()
            is HistoricalReleasesData -> data.releases.validPage()
            is HistoricalReleaseData -> data.generation.isNotBlank()
            is HistoricalBundlesData -> data.generation.isNotBlank()
            is HistoricalDocumentData -> data.generation.isNotBlank()
            else -> true
        }
    }

    private suspend inline fun <reified T> graphql(
        query: String, variables: JsonObject, host: String = ExternalBundlesEndpoints.REGISTRY_HOST,
        forceRefresh: Boolean = false,
        cacheIdentity: String = "",
        requestBudget: CatalogRequestBudget? = null,
        browse: BrowseRead? = null,
        cacheResponse: Boolean = true,
        crossinline responseValid: (T) -> Boolean = { true },
        crossinline cacheMatches: (T) -> Boolean = { true },
        crossinline cacheable: (T) -> Boolean = { true },
        crossinline accepts: (T) -> Boolean = { true }
    ): APIResponse<T> = withContext(Dispatchers.IO) {
        requestMutex.withLock {
            val payload = client.json.encodeToString(GraphqlRequest(query, variables))
            val cacheKey = { identity: String ->
                MessageDigest.getInstance("SHA-256").digest(("v2|$host|$identity|$payload").toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }
            val key = cacheKey(cacheIdentity)
            val file = File(cacheDir, "$key.json")
            val now = System.currentTimeMillis()
            if (cacheResponse && !forceRefresh) {
                // The initial index read learns its generation from the reply. Reuse it only
                // when the same payload also passes the caller's generation and shape checks.
                val candidates = if (cacheIdentity.isNotEmpty() && "CatalogAppIndex" in query &&
                    variables["offset"] == JsonPrimitive(0)) listOf(file, File(cacheDir, "${cacheKey("")}.json"))
                else listOf(file)
                for (candidate in candidates) {
                    if (!candidate.exists() || now - candidate.lastModified() !in 0 until CACHE_TTL_MS) continue
                    val cached = runCatching {
                        val raw = candidate.readText()
                        if (host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) &&
                            !generationFieldsHaveStringValues(raw)) return@runCatching null
                        client.json.decodeFromString<GraphqlResponse<T>>(raw).takeIf { it.errors.isNullOrEmpty() }?.data
                    }.getOrNull()
                    if (cached != null && validGeneration(host, cached) && responseValid(cached) &&
                        cacheMatches(cached) && accepts(cached) && cacheable(cached)) return@withLock APIResponse.Success(cached)
                }
            }
            val origin = host.lowercase()
            val coolingDown = app.retryNow() < (retryAt[origin] ?: 0L)
            if (coolingDown || (!forceRefresh && now < (failedRequests[key]?.first ?: 0L))) {
                if (coolingDown && browse != null) return@withLock APIResponse.Failure(
                    APIFailure(RetryPage(retryAt.getValue(origin), app.getString(R.string.catalog_unavailable)), null))
                return@withLock failure(if (coolingDown) app.getString(R.string.catalog_unavailable)
                    else failedRequests[key]?.second ?: app.getString(R.string.catalog_unavailable))
            }
            try {
                // Retry only the affected read, not the entire paginated query.
                for (attempt in 0..1) {
                    if (requestBudget != null && --requestBudget.remaining < 0) {
                        return@withLock failure(app.getString(R.string.catalog_search_budget_exceeded))
                    }
                    if (attempt != 0) {
                        val base = kotlin.random.Random.nextLong(750L, 1_001L)
                        val remaining = retryAt[origin]?.let { it - app.retryNow() } ?: 0L
                        delay(maxOf(base, remaining.coerceAtLeast(0L)))
                    }
                    // Check after waiting for the request lock or retry delay. A local denial is not a server failure.
                    val policy = coroutineContext[CatalogRequestPolicy]
                    policy?.blockReason?.invoke()?.let { return@withLock failure(it) }
                    val transport = if (policy != null) client.guarded.http else client.http
                    val read = try {
                        withTimeoutOrNull(ExternalBundlesEndpoints.HOST_QUERY_TIMEOUT_MS) {
                            transport.request {
                                method = HttpMethod.Post
                                url(if (host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true))
                                    ExternalBundlesEndpoints.GRAPHQL_URL else "https://$host/hasura/v1/graphql")
                                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                setBody(payload)
                            }.let { it to it.bodyAsText() }
                        }
                    } catch (_: SocketTimeoutException) {
                        null
                    } catch (_: HttpRequestTimeoutException) {
                        null
                    }
                    if (read == null) {
                        if (attempt == 0) continue
                        val message = app.getString(R.string.catalog_request_timeout)
                        recordFailure(key, message)
                        return@withLock failure(message)
                    }
                    val (response, body) = read
                    if (!response.status.isSuccess()) {
                        val failedAt = app.retryNow()
                        val retry = response.headers[HttpHeaders.RetryAfter]
                        val retryMillis = parseRetryAfterMillis(retry, failedAt)
                        val cpuLimit = body.trim() == "error code: 1102"
                        val status = response.status.value
                        val details = if (body.length > 4096) null else runCatching {
                            Json.parseToJsonElement(body) as? JsonObject
                        }.getOrNull()
                        val code = (details?.get("code") as? JsonPrimitive)?.contentOrNull
                        val reason = (details?.get("error") as? JsonPrimitive)?.contentOrNull
                        logCatalogFailure(status, code, response.headers["CF-Ray"], variables, attempt + 1)
                        if (cpuLimit || (status == 422 && (code == "response_too_large" || pageBudgetExceeded(reason)))) {
                            val detail = if (cpuLimit) " (Cloudflare 1102)" else " (response limit)"
                            val message = app.getString(R.string.catalog_request_http_error, status, detail)
                            return@withLock APIResponse.Failure(APIFailure(SmallerPage(message), null))
                        }
                        val retryable = status in setOf(500, 502, 503, 504)
                        if (status == 429 || retryMillis != null) {
                            retryAt[origin] = failedAt + (retryMillis ?: FAILURE_TTL_MS).coerceAtLeast(1000L)
                        } else if (retryable && attempt > 0) {
                            retryAt[origin] = failedAt + OVERLOAD_TTL_MS
                        }
                        val message = app.getString(R.string.catalog_request_http_error, status, "")
                        if (browse != null && retryMillis != null && status in setOf(429, 500, 502, 503, 504)) {
                            val d1Millis = retryMillis.takeIf {
                                it > 0 && status == 503 && host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) &&
                                    code in setOf("D1_OVERLOADED", "D1_TIMEOUT", "D1_UNAVAILABLE")
                            }
                            val retryPage = RetryPage(retryAt.getValue(origin), message, d1Millis)
                            return@withLock APIResponse.Failure(APIFailure(retryPage, null))
                        }
                        // Headerless transient failures already retry once. Keep that behavior when
                        // the same response carries a short Retry-After, unless the caller owns waits.
                        if (retryable && attempt == 0 &&
                            (retryMillis == null || retryMillis <= INLINE_RETRY_WAIT_LIMIT_MS)) continue
                        if (status !in setOf(429, 500, 502, 503, 504)) recordFailure(key, message)
                        return@withLock failure(message)
                    }
                    val stale = response.headers["X-Catalog-Stale"] == "1"
                    if (stale && (query != BROWSE_QUERY || browse == null)) {
                        return@withLock failure(app.getString(R.string.catalog_unavailable))
                    }
                    val text = if (query == BROWSE_QUERY) {
                        browse?.stale = stale
                        try {
                            withBrowseGeneration(body, response.headers["X-Catalog-Generation"])
                        } catch (_: IllegalArgumentException) {
                            return@withLock failure(app.getString(R.string.catalog_response_missing_data))
                        }
                    } else body
                    if (host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) &&
                        !generationFieldsHaveStringValues(text)) {
                        return@withLock failure(app.getString(R.string.catalog_response_missing_data))
                    }
                    val decoded = try {
                        client.json.decodeFromString<GraphqlResponse<T>>(text)
                    } catch (_: kotlinx.serialization.SerializationException) {
                        return@withLock failure(app.getString(R.string.catalog_response_missing_data))
                    }
                    if (!decoded.errors.isNullOrEmpty()) {
                        val message = decoded.errors.joinToString { it.message.orEmpty() }
                        if (decoded.errors.singleOrNull()?.message?.let(::pageBudgetExceeded) == true) {
                            return@withLock APIResponse.Failure(APIFailure(SmallerPage(message), null))
                        }
                        if (message.contains("D1 DB is overloaded", ignoreCase = true)) {
                            if (attempt == 0) continue
                            retryAt[origin] = app.retryNow() + OVERLOAD_TTL_MS
                        }
                        recordFailure(key, message)
                        return@withLock failure(message)
                    }
                    retryAt.remove(origin)
                    if (decoded.data == null || !validGeneration(host, decoded.data) || !responseValid(decoded.data)) {
                        return@withLock failure(app.getString(R.string.catalog_response_missing_data))
                    }
                    if (!cacheMatches(decoded.data)) return@withLock APIResponse.Success(decoded.data)
                    // Check identity before overwriting either the raw reply or a complete snapshot.
                    if (!accepts(decoded.data)) return@withLock failure(app.getString(R.string.catalog_bundle_metadata_unavailable))
                    // Paginated indexes are cached only after every page passes the generation check.
                    // A valid reply can still contradict the caller's publisher. Let the caller
                    // report the conflict without caching it or replacing a previous good reply.
                    if (cacheResponse && cacheable(decoded.data)) runCatching {
                        file.writeText(body)
                        cacheDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(128)
                            ?.forEach { it.delete() }
                    }
                    failedRequests.remove(key)
                    return@withLock APIResponse.Success(decoded.data)
                }
                failure(app.getString(R.string.catalog_unavailable))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val message = app.networkWarningMessage(error) ?: error.message ?: app.getString(R.string.catalog_request_failed)
                recordFailure(key, message)
                failure(message)
            }
        }
    }

    private fun withBrowseGeneration(body: String, header: String?): String {
        if (header == null) return body
        val root = Json.parseToJsonElement(body) as? JsonObject ?: return body
        val data = root["data"] as? JsonObject ?: return body
        val generation = JsonPrimitive(header)
        require(header.isNotBlank() && ("catalog_generation" !in data || data["catalog_generation"] == generation)) {
            app.getString(R.string.catalog_response_missing_data)
        }
        return JsonObject(root + ("data" to JsonObject(data + ("catalog_generation" to generation)))).toString()
    }

    private fun pageBudgetExceeded(message: String?) = message == "Query exceeds database budget" ||
        message == "Query exceeds catalog budget; narrow the source or package filter" ||
        message == "Response too large; reduce the query limit"

    private fun logCatalogFailure(status: Int, code: String?, ray: String?, variables: JsonObject, attempt: Int) {
        val reason = code?.takeIf { it in setOf("D1_OVERLOADED", "D1_TIMEOUT", "D1_UNAVAILABLE", "response_too_large") }
        val requestId = ray?.takeIf { it.matches(Regex("[a-fA-F0-9]{8,32}-[A-Z]{3}")) }
        val limit = (variables["limit"] as? JsonPrimitive)?.intOrNull
        val offset = (variables["offset"] as? JsonPrimitive)?.intOrNull
        java.util.logging.Logger.getLogger("Catalog").warning(
            "HTTP $status code=$reason offset=$offset limit=$limit attempt=$attempt ray=$requestId")
    }

    private fun recordFailure(key: String, message: String) {
        failedRequests[key] = (System.currentTimeMillis() + FAILURE_TTL_MS) to message
        while (failedRequests.size > 128) failedRequests.remove(failedRequests.keys.first())
    }

    private fun <T> failure(message: String): APIResponse.Failure<T> =
        APIResponse.Failure(APIFailure(IOException(message), null))

    private fun BundleNode.toSnapshot(host: String = ExternalBundlesEndpoints.REGISTRY_HOST): ExternalBundleSnapshot {
        val metadata = source?.sourceMetadata
        val current = hasCurrentPatchMetadata()
        return ExternalBundleSnapshot(
            apiHost = host, ownerName = metadata?.ownerName.orEmpty(),
            ownerAvatarUrl = ownerAvatarUrl ?: metadata?.ownerAvatarUrl,
            iconUrl = iconUrl ?: metadata?.bundleIconUrl,
            repoName = metadata?.repoName.orEmpty(), repoDescription = metadata?.repoDescription,
            sourceUrl = source?.url.orEmpty(), repoStars = metadata?.repoStars ?: 0,
            repoPushedAt = metadata?.repoPushedAt, isRepoArchived = metadata?.isRepoArchived ?: false,
            bundleId = id, bundleType = bundleType.orEmpty(), createdAt = createdAt.orEmpty(),
            description = description, version = version.orEmpty(), downloadUrl = downloadUrl,
            signatureDownloadUrl = signatureDownloadUrl, fileHash = fileHash,
            isPrerelease = isPrerelease, isBundleV3 = bundleType?.contains("v3", true) == true,
            patchCount = if (current) patchCount ?: patchesAggregate?.aggregate?.count ?: 0 else 0
        )
    }

    private fun PatchNode.toPatch() = ExternalBundlePatch(name, description,
        patchPackages.mapNotNull { it.pkg }.filter { !it.name.isNullOrBlank() }
            .groupBy { it.name!! }.map { (name, rows) ->
                ExternalBundlePackage(name = name, versions = rows.map { it.version }.distinct(),
                    appName = rows.firstNotNullOfOrNull { it.appName?.takeIf(String::isNotBlank) },
                    iconUrl = rows.firstNotNullOfOrNull { it.iconUrl?.takeIf(String::isNotBlank) })
            })

    companion object {
        private const val CACHE_TTL_MS = 15 * 60 * 1000L
        private const val FAILURE_TTL_MS = 60 * 1000L
        private const val OVERLOAD_TTL_MS = 10_000L
        private const val BUNDLE_FIELDS = """
                id catalog_id bundle_type created_at description @include(if: ${"$"}includeReleaseNotes)
                download_url signature_download_url
                file_hash need_patches_update patcher_failure_fingerprint metadata_status
                is_prerelease version icon_url owner_avatar_url patch_count
                source { url source_metadatum { owner_name owner_avatar_url bundle_icon_url
                  repo_name repo_description repo_stars repo_pushed_at is_repo_archived } }
        """
        internal const val BUNDLES_QUERY = """
            query RegistryBundles(${"$"}where: bundle_bool_exp, ${"$"}limit: Int, ${"$"}offset: Int,
                                  ${"$"}order: [bundle_order_by!], ${"$"}includeReleaseNotes: Boolean! = true) {
              catalog_generation
              bundle(where: ${"$"}where, limit: ${"$"}limit, offset: ${"$"}offset, order_by: ${"$"}order) {
                $BUNDLE_FIELDS
              }
            }
        """
        private val BROWSE_QUERY = BUNDLES_QUERY.replace("catalog_generation", "")
        private const val SOURCE_BUNDLES_QUERY = """
            query RegistrySourceBundles(${"$"}source: source_bool_exp!, ${"$"}sourceLimit: Int!, ${"$"}where: bundle_bool_exp,
                    ${"$"}limit: Int, ${"$"}offset: Int, ${"$"}order: [bundle_order_by!], ${"$"}includeReleaseNotes: Boolean!) {
              catalog_generation
              source(where: ${"$"}source, limit: ${"$"}sourceLimit) {
                bundles(where: ${"$"}where, limit: ${"$"}limit, offset: ${"$"}offset, order_by: ${"$"}order) {
                  $BUNDLE_FIELDS
                }
              }
            }
        """
        // Existing imports retain their original catalog IDs and Hasura schema.
        internal const val LEGACY_BUNDLES_QUERY = """
            query LegacyBundles(${"$"}where: bundle_bool_exp, ${"$"}limit: Int, ${"$"}offset: Int,
                                ${"$"}order: [bundle_order_by!], ${"$"}includeReleaseNotes: Boolean! = true) {
              bundle(where: ${"$"}where, limit: ${"$"}limit, offset: ${"$"}offset, order_by: ${"$"}order) {
                id bundle_type created_at description @include(if: ${"$"}includeReleaseNotes)
                download_url signature_download_url file_hash
                need_patches_update patcher_failure_fingerprint is_prerelease version
                source { url source_metadatum { owner_name owner_avatar_url repo_name
                  repo_description repo_stars repo_pushed_at is_repo_archived } }
                patches_aggregate { aggregate { count } }
              }
            }
        """
        internal const val PATCH_BUNDLES_QUERY = """
            query RegistryAppBundles(${"$"}where: patch_bool_exp, ${"$"}limit: Int, ${"$"}offset: Int,
                                     ${"$"}order: [patch_order_by!]) {
              patches: patch(where: ${"$"}where, limit: ${"$"}limit, offset: ${"$"}offset,
                             distinct_on: [bundle_fk], order_by: ${"$"}order) {
                bundle {
                  id bundle_type created_at download_url signature_download_url
                  file_hash need_patches_update patcher_failure_fingerprint metadata_status
                  is_prerelease version icon_url owner_avatar_url patch_count
                  source { url source_metadatum { owner_name owner_avatar_url bundle_icon_url
                    repo_name repo_description repo_stars repo_pushed_at is_repo_archived } }
                }
              }
            }
        """
        private const val BUNDLE_IDS_QUERY = """
            query RegistryCompatibleBundles(${"$"}where: patch_bool_exp!, ${"$"}package: String, ${"$"}offset: Int) {
              patch(package_name: ${"$"}package, where: ${"$"}where, limit: 100, offset: ${"$"}offset,
                    distinct_on: [bundle_fk], order_by: {bundle_fk: asc}) {
                bundle_fk
              }
            }
        """
        internal const val APPS_QUERY = """
            query RegistryApps(${"$"}where: package_bool_exp, ${"$"}offset: Int) {
              catalog_generation
              packages: package(where: ${"$"}where, limit: 30, offset: ${"$"}offset,
                                distinct_on: [name], order_by: {name: asc}) {
                name app_name icon_url
              }
            }
        """
        private const val APP_METADATA_QUERY = """
            query RegistryAppMetadata(${"$"}names: [String!]!) {
              packages: package(where: {name: {_in: ${"$"}names}}, limit: 100,
                                distinct_on: [name], order_by: {name: asc}) {
                name app_name icon_url
              }
            }
        """
        internal const val SOURCES_QUERY = """
            query RegistrySources(${"$"}offset: Int) {
              catalog_generation
              source(where: {enabled: {_eq: true}}, limit: 100, offset: ${"$"}offset,
                     order_by: {id: asc}) {
                url source_metadatum { owner_name repo_name }
              }
            }
        """
        internal const val PATCHES_QUERY = """
            query RegistryPatches(${"$"}id: Int!, ${"$"}offset: Int, ${"$"}limit: Int!) {
              patch(where: {bundle_fk: {_eq: ${"$"}id}, metadata_status: {_eq: "verified"}},
                    limit: ${"$"}limit, offset: ${"$"}offset, order_by: {id: asc}) {
                id name description
                patch_packages(limit: 100) {
                  package { name version app_name icon_url }
                }
              }
            }
        """
        internal const val LEGACY_PATCHES_QUERY = """
            query LegacyPatches(${"$"}id: Int!, ${"$"}offset: Int) {
              patch(where: {bundle_fk: {_eq: ${"$"}id}},
                    limit: 20, offset: ${"$"}offset, order_by: {id: asc}) {
                id name description
                patch_packages(limit: 100, order_by: {package_fk: asc}) {
                  package { name version }
                }
              }
            }
        """
        internal const val LEGACY_PATCH_LINKS_QUERY = """
            query LegacyPatchLinks(${"$"}id: Int!, ${"$"}offset: Int) {
              links: patch_package(where: {patch_fk: {_eq: ${"$"}id}}, limit: 100,
                                   offset: ${"$"}offset, order_by: {package_fk: asc}) {
                package { name version }
              }
            }
        """
        private const val PATCH_LINKS_QUERY = """
            query RegistryPatchLinks(${"$"}id: Int!, ${"$"}offset: Int) {
              links: patch_package(where: {patch_fk: {_eq: ${"$"}id}}, limit: 100,
                                   offset: ${"$"}offset) {
                package { name version app_name icon_url }
              }
            }
        """
    }
}

private const val MAX_RETRY_AFTER_SECONDS = 86_400L
private const val INLINE_RETRY_WAIT_LIMIT_MS = 5_000L

internal fun parseRetryAfterMillis(retry: String?, failedAt: Long): Long? {
    if (retry.isNullOrEmpty()) return null
    if (retry.all { it in '0'..'9' }) {
        val seconds = retry.toLongOrNull() ?: MAX_RETRY_AFTER_SECONDS
        return seconds.coerceAtMost(MAX_RETRY_AFTER_SECONDS) * 1000L
    }
    return runCatching {
        ZonedDateTime.parse(retry, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli() - failedAt
    }.getOrNull()?.coerceIn(0L, MAX_RETRY_AFTER_SECONDS * 1000L)
}

internal fun BundleNode.matchesSnapshotIdentity(
    bundle: ExternalBundleSnapshot, sourceAliases: JsonObject? = null
): Boolean? {
    if (bundle.sourceUrl.isBlank() || bundle.version.isBlank()) return null
    // Only installed history has an alias allowlist. Check both rows against the same request.
    val sameSource = sourceAliases?.acceptsSource(source?.url)
        ?: (source?.url?.trim()?.trimEnd('/') == bundle.sourceUrl.trim().trimEnd('/'))
    if (!sameSource || version?.trim() != bundle.version.trim() || isPrerelease != bundle.isPrerelease) return false
    if (!bundle.fileHash.isNullOrBlank()) {
        if (fileHash.isNullOrBlank()) return null
        if (fileHash != bundle.fileHash) return false
    }
    if (!bundle.downloadUrl.isNullOrBlank()) {
        if (downloadUrl.isNullOrBlank()) return null
        if (downloadUrl != bundle.downloadUrl) return false
    }
    if (bundle.bundleType.isNotBlank()) {
        if (bundleType.isNullOrBlank()) return null
        if (bundleType != bundle.bundleType) return false
    }
    return true
}

internal fun BundleNode.hasCurrentPatchMetadata(): Boolean =
    patchMetadataVerified && !needPatchesUpdate && patcherFailureFingerprint.isNullOrBlank() &&
        (metadataStatus == null || metadataStatus == "verified")

internal fun List<BundleNode>.selectBestPatchIdentityCandidate(bundle: ExternalBundleSnapshot): BundleNode? {
    val candidates = filter { it.source?.url?.trim() == bundle.sourceUrl.trim() }.ifEmpty { this }
    return candidates.firstOrNull { it.matchesSnapshotIdentity(bundle) == true && it.hasCurrentPatchMetadata() }
        ?: candidates.firstOrNull { it.matchesSnapshotIdentity(bundle) == true }
        ?: candidates.firstOrNull()
}
