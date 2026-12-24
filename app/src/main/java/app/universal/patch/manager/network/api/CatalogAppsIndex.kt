package app.universal.patch.manager.network.api

import app.universal.patch.manager.network.dto.PackageNode
import app.universal.patch.manager.network.utils.APIFailure
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.network.utils.getOrThrow
import app.universal.patch.manager.network.utils.transform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.IOException
import java.security.MessageDigest

internal class SmallerPage(message: String) : IOException(message)

private const val CATALOG_REQUEST_LIMIT = 64
private const val CATALOG_WAIT_LIMIT = 42_000L
private const val CATALOG_INDEX_PAGE_SIZE = 100
private const val CATALOG_QUALIFIED_CACHE_SIZE = 512

internal class CatalogRequestBudget(var remaining: Int = CATALOG_REQUEST_LIMIT,
    var remainingWait: Long = CATALOG_WAIT_LIMIT) {
    var indexPageSize = CATALOG_INDEX_PAGE_SIZE

    fun reset() {
        remaining = CATALOG_REQUEST_LIMIT
        remainingWait = CATALOG_WAIT_LIMIT
        indexPageSize = CATALOG_INDEX_PAGE_SIZE
    }
}

internal data class CatalogAppsPage(val apps: List<PackageNode>, val catalogGeneration: String?)

@Serializable
internal data class CatalogApp(
    @SerialName("package_name") val packageName: String,
    @SerialName("app_name") val appName: String? = null,
    @SerialName("icon_url") val iconUrl: String? = null,
    val bundles: List<CatalogAppBundle> = emptyList(),
)

@Serializable
internal data class CatalogAppBundle(
    @SerialName("bundle_id") val bundleId: String,
    val versions: List<String> = emptyList(),
    val unrestricted: Boolean = false,
)

internal fun CatalogFilters.appBundleIds(app: CatalogApp): List<String> {
    val packageQuery = packageName.substringBefore('@').trim()
    if (packageQuery.isNotBlank() && if (exactPackage) app.packageName != packageQuery
        else !app.packageName.contains(packageQuery, true)) return emptyList()
    if (query.isNotBlank() && !app.packageName.contains(query.trim(), true) &&
        app.appName?.contains(query.trim(), true) != true) return emptyList()
    val appVersion = packageName.substringAfter('@', "").takeIf(String::isNotBlank)
    return app.bundles.filter { appVersion == null || it.unrestricted || appVersion in it.versions }
        .map { it.bundleId }.distinct().sorted()
}

internal fun CatalogFilters.appBundleScope() = buildJsonObject {
    copy(query = "", packageName = "").bundleWhere(currentOnly = false)
        .forEach { (key, value) -> put(key, value) }
    put("metadata_status", buildJsonObject { put("_eq", "verified") })
    put("need_patches_update", buildJsonObject { put("_eq", false) })
    put("patcher_failure_fingerprint", buildJsonObject { put("_is_null", true) })
}

internal data class AppBundleIds(val generation: String, val ids: List<String>)

/** Browse the precomputed compatibility index, never the global patch relationships. */
internal class CatalogAppsIndex(
    private val request: suspend (String, JsonObject, Boolean, String, CatalogRequestBudget) -> APIResponse<JsonObject>,
) {
    private val mutex = Mutex()
    private val qualified = linkedMapOf<String, Boolean>()
    private val bundleMatches = linkedMapOf<String, Boolean>()
    private val scopedBundles = linkedMapOf<String, Set<String>>()
    private val pageGenerations = linkedMapOf<CatalogFilters, String>()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun getApps(filters: CatalogFilters, offset: Int, force: Boolean): APIResponse<List<PackageNode>> =
        getAppsPage(filters, offset, force).transform { it.apps }

    suspend fun getAppsPage(filters: CatalogFilters, offset: Int, force: Boolean,
        cacheGeneration: String? = null): APIResponse<CatalogAppsPage> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    val rows = try {
                        read(filters, offset.coerceAtLeast(0), force,
                            if (offset > 0) pageGenerations[filters] else null, cacheGeneration)
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        if (offset != 0 || !failure.message.orEmpty().contains("Catalog changed", true)) throw failure
                        read(filters, 0, true, null)
                    }
                    rows.generation?.let { pageGenerations[filters] = it }
                    while (pageGenerations.size > 64) pageGenerations.remove(pageGenerations.keys.first())
                    APIResponse.Success(CatalogAppsPage(rows.apps, rows.generation))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    APIResponse.Failure(APIFailure(IOException(
                        failure.message ?: "Could not load apps"), null))
                }
            }
        }

    // The registry builds one compatibility record per package. Stop at the selected
    // record even when its version filter eliminates every bundle.
    suspend fun exactAppBundles(filters: CatalogFilters, force: Boolean, budget: CatalogRequestBudget,
        cacheGeneration: String?): AppBundleIds {
        val name = filters.packageName.substringBefore('@').trim()
        require(filters.exactPackage && name.isNotEmpty())
        var generation: String? = null
        var offset = 0
        while (true) {
            // The first page can discover a newer generation, but a cached miss from
            // before the last Discovery refresh cannot prove this app is absent.
            val page = indexPage(offset, generation ?: cacheGeneration, force, budget)
            val pageSize = budget.indexPageSize
            budget.indexPageSize = minOf(100, pageSize * 2)
            val current = page.pageGeneration()
            check(generation == null || generation == current) { "Catalog changed; refresh the catalog" }
            generation = current
            val rows = page.getValue("historical_apps").jsonArray
            check(rows.size <= pageSize) { "Catalog returned invalid pages" }
            for (row in rows) {
                val app = json.decodeFromJsonElement<CatalogApp>(row)
                if (app.packageName == name) return AppBundleIds(current, filters.appBundleIds(app))
            }
            if (rows.size < pageSize) return AppBundleIds(current, emptyList())
            offset += rows.size
        }
    }

    suspend fun matchingBundles(filters: CatalogFilters, candidates: List<app.universal.patch.manager.network.dto.BundleNode>,
        expectedGeneration: String?, force: Boolean): Set<Int> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val byCatalogId = candidates.filter { it.hasCurrentPatchMetadata() }
                .associateBy { it.catalogId }
            if (byCatalogId.isEmpty()) return@withLock emptySet()
            val found = mutableSetOf<Int>()
            val budget = CatalogRequestBudget()
            var generation = expectedGeneration
            var offset = 0
            while (true) {
                var page = indexPage(offset, generation, force, budget)
                var current = page.pageGeneration()
                if (offset == 0 && generation != null && current != generation && !force) {
                    page = indexPage(offset, generation, true, budget)
                    current = page.pageGeneration()
                }
                val pageSize = budget.indexPageSize
                budget.indexPageSize = minOf(CATALOG_INDEX_PAGE_SIZE, pageSize * 2)
                check(generation == null || current == generation) { "Catalog changed; refresh the catalog" }
                generation = current
                val rows = page.getValue("historical_apps").jsonArray
                    .map { json.decodeFromJsonElement<CatalogApp>(it) }
                rows.forEach { app ->
                    filters.appBundleIds(app).mapNotNullTo(found) { byCatalogId[it]?.id }
                }
                if (rows.size < pageSize || found.size == byCatalogId.size) break
                offset += rows.size
            }
            found
        }
    }

    private suspend fun indexPage(offset: Int, generation: String?, force: Boolean,
        budget: CatalogRequestBudget): JsonObject {
        while (true) {
            val variables = buildJsonObject {
                put("offset", offset); put("limit", budget.indexPageSize)
                put("generation", if (offset == 0) JsonNull else generation?.let(::JsonPrimitive) ?: JsonNull)
            }
            try {
                return request(INDEX_QUERY, variables, force, generation.orEmpty(), budget).getOrThrow()
            } catch (failure: APIFailure) {
                if (failure.cause !is SmallerPage || budget.indexPageSize <= 1) throw failure
                budget.indexPageSize = (budget.indexPageSize + 1) / 2
            }
        }
    }

    private data class AppPage(val generation: String?, val apps: List<PackageNode>)

    private suspend fun read(filters: CatalogFilters, offset: Int, force: Boolean,
        expectedGeneration: String?, cacheGeneration: String? = null): AppPage {
        val budget = CatalogRequestBudget()
        var generation = expectedGeneration
        var indexOffset = 0
        val result = mutableListOf<PackageNode>()
        var skipped = 0
        val scope = filters.appBundleScope()
        while (result.size < 30) {
            val page = indexPage(indexOffset, generation ?: cacheGeneration, force, budget)
            val pageSize = budget.indexPageSize
            budget.indexPageSize = minOf(CATALOG_INDEX_PAGE_SIZE, pageSize * 2)
            val current = page.pageGeneration()
            check(generation == null || current == generation) { "Catalog changed; refresh the catalog" }
            generation = current
            val rows = page.getValue("historical_apps").jsonArray
                .map { json.decodeFromJsonElement<CatalogApp>(it) }
            val candidates = rows.mapNotNull { app ->
                filters.appBundleIds(app).takeIf(List<String>::isNotEmpty)?.let { ids ->
                    Candidate(app, ids, digest("$current|$scope|${ids.joinToString(",")}"))
                }
            }
            // Latest is cheapest to qualify from candidate IDs for early pages. Once the
            // qualification cache cannot cover the requested offset, one scoped lookup
            // avoids spending the per-page request budget on every historical page.
            val useScoped = filters.sourceUrl.isNotBlank() || filters.version.isNotBlank() ||
                (filters.release == "latest" && offset >= CATALOG_QUALIFIED_CACHE_SIZE)
            if (candidates.isNotEmpty() && useScoped) {
                val ids = scopedBundleIds(scope, current, force, budget)
                candidates.forEach { qualified[it.key] = it.ids.any(ids::contains) }
            } else qualify(candidates, scope, current, force, budget)
            for (candidate in candidates) {
                if (qualified[candidate.key] != true) continue
                if (skipped++ < offset) continue
                result += PackageNode(name = candidate.app.packageName,
                    appName = candidate.app.appName, iconUrl = candidate.app.iconUrl)
                if (result.size == 30) break
            }
            while (qualified.size > CATALOG_QUALIFIED_CACHE_SIZE) qualified.remove(qualified.keys.first())
            if (rows.size < pageSize) break
            indexOffset += rows.size
        }
        return AppPage(generation, result)
    }

    private suspend fun scopedBundleIds(scope: JsonObject, generation: String,
        force: Boolean, budget: CatalogRequestBudget): Set<String> {
        val key = "$generation|$scope"
        scopedBundles[key]?.let { return it }
        val result = mutableSetOf<String>()
        var offset = 0
        while (true) {
            val page = request(SCOPE_QUERY, buildJsonObject {
                put("where", scope); put("offset", offset)
            }, force, generation, budget).getOrThrow()
            check(page.pageGeneration() == generation) {
                "Catalog changed; refresh the catalog"
            }
            val rows = page.getValue("bundle").jsonArray
            result += rows.map { it.jsonObject.requiredCatalogId() }
            if (rows.size < 100) break
            offset += rows.size
        }
        scopedBundles[key] = result
        while (scopedBundles.size > 8) scopedBundles.remove(scopedBundles.keys.first())
        return result
    }

    private suspend fun qualify(candidates: List<Candidate>, scope: JsonObject,
        generation: String, force: Boolean, budget: CatalogRequestBudget) {
        val pending = candidates.distinctBy { it.key }.filter { it.key !in qualified }
        val prefix = "$generation|$scope|"
        // Interleave apps so one long release history cannot occupy every batch.
        // A positive match is final, but a miss requires checking every remaining ID.
        val remaining = pending.associateWith { it.ids.iterator() }
        while (true) {
            val cursors = remaining.filterKeys { candidate ->
                candidate.ids.none { bundleMatches[prefix + it] == true }
            }.values
            val next = linkedSetOf<String>()
            while (next.size < 4 * 70 && cursors.any { it.hasNext() }) {
                for (cursor in cursors) {
                    if (!cursor.hasNext()) continue
                    val id = cursor.next()
                    if (prefix + id !in bundleMatches) next += id
                    if (next.size == 4 * 70) break
                }
            }
            if (next.isEmpty()) break
            // Bundle IDs are unique. Adding distinct_on disables the registry's indexed SQL path.
            val batch = next.chunked(70)
            val declarations = mutableListOf("\$scope: bundle_bool_exp!")
            val fields = mutableListOf("catalog_generation")
            val variables = buildJsonObject {
                put("scope", scope)
                batch.forEachIndexed { index, ids ->
                    declarations += "\$ids$index: [String!]!"
                    fields += "m$index: bundle(where: {_and: [\$scope, {catalog_id: {_in: \$ids$index}}]}, " +
                        "limit: 70, order_by: {id: asc}) { catalog_id }"
                    put("ids$index", JsonArray(ids.map(::JsonPrimitive)))
                }
            }
            val query = "query AppBundleMatches(${declarations.joinToString(",")}) { ${fields.joinToString(" ")} }"
            val data = request(query, variables, force, generation, budget).getOrThrow()
            check(data.pageGeneration() == generation) {
                "Catalog changed; refresh the catalog"
            }
            batch.forEachIndexed { index, ids ->
                val matches = data.getValue("m$index").jsonArray
                    .map { it.jsonObject.requiredCatalogId() }.toSet()
                ids.forEach { bundleMatches[prefix + it] = it in matches }
            }
        }
        pending.forEach { candidate ->
            qualified[candidate.key] = candidate.ids.any { bundleMatches[prefix + it] == true }
        }
        while (bundleMatches.size > 8192) bundleMatches.remove(bundleMatches.keys.first())
    }

    private fun JsonObject.requiredCatalogId(): String {
        val element = get("catalog_id")
        require(element is JsonPrimitive && element.isString && element !is JsonNull) { "Catalog bundle missing catalog ID" }
        val id = element.content
        require(id.isNotBlank()) { "Catalog bundle missing catalog ID" }
        return id
    }

    private fun JsonObject.pageGeneration(): String {
        val element = getValue("catalog_generation")
        require(element is JsonPrimitive && element.isString && element !is JsonNull) { "Catalog generation unavailable" }
        require(element.content.isNotBlank()) { "Catalog generation unavailable" }
        return element.content
    }

    private data class Candidate(val app: CatalogApp, val ids: List<String>, val key: String)
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    companion object {
        private const val SCOPE_QUERY = """
            query AppScopeBundles(${"$"}where: bundle_bool_exp!, ${"$"}offset: Int!) {
              catalog_generation
              bundle(where: ${"$"}where, limit: 100, offset: ${"$"}offset,
                     order_by: {id: asc}) { catalog_id }
            }
        """
        private const val INDEX_QUERY = """
            query CatalogAppIndex(${"$"}offset: Int!, ${"$"}limit: Int!, ${"$"}generation: String) {
              catalog_generation
              historical_apps(limit: ${"$"}limit, offset: ${"$"}offset, generation: ${"$"}generation)
            }
        """
    }
}
