"""Exercise the discovery view model's refresh, cache and paging decisions offline."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
helper = Path(__file__).with_name("bundle-ui-issues-test.py")
env = {"__file__": str(helper)}
exec(helper.read_text(encoding="utf-8").split('(ROOT / "build").mkdir', 1)[0], env)
source = (ROOT / "app/src/main/java/app/universal/patch/manager/ui/viewmodel/BundleDiscoveryViewModel.kt").read_text(encoding="utf-8")


def section(start, end):
    pos = source.index(start)
    return source[pos:source.index(end, pos)]


sheet = (ROOT / "app/src/main/java/app/universal/patch/manager/ui/screen/BundleHistorySheet.kt").read_text(encoding="utf-8")
refresh_click = sheet.split("IconButton(enabled = !loading, onClick = {", 1)[1].split("}) {", 1)[0]
history_load = sheet.split("LaunchedEffect(bundle.sourceUrl, request) {", 1)[1].split("\n    }\n", 1)[0]
disk_read = section("    private fun loadDiskCache(", "    private fun persistDiskCache(")
disk_read = disk_read[disk_read.index("        return runCatching"):].replace(
    "json.decodeFromString<BundleCacheEntry>(file.readText())", "disk.getValue(key)")
methods = "\n".join([
    section("    fun configure(", "    fun loadSources("),
    section("    fun loadSources(", "    fun loadAppMetadata("),
    section("    fun clearVersions()", "    private val patchesByBundle"),
    section("    private fun refreshDebounced(", "    fun refresh(force:"),
    section("    fun refresh(force:", "    fun importBundle("),
    section("    private suspend fun loadNextPageInternal(", "    private fun patchStateKey("),
    section("    private data class BundleCacheEntry(", "    data class BundleExportProgress("),
])
# The runBlocking event loop stands in for the Android Main dispatcher.
methods = methods.replace("Dispatchers.Main.immediate", "viewModelScope.coroutineContext.minusKey(Job)")
fixture = r'''
import kotlinx.coroutines.*

data class CatalogFilters(val release: String = "latest", val sourceUrl: String = "", val sort: String = "updated_desc",
    val packageName: String = "")
data class ExternalBundleSnapshot(val bundleId: Int) { val version get() = "v$bundleId" }
data class PackageNode(val name: String)
class Page(val bundles: List<ExternalBundleSnapshot>, val catalogGeneration: String)
class AppsPage(val apps: List<PackageNode>, val catalogGeneration: String)
object R { object string {
    const val patch_bundle_discovery_error = 1; const val discovery_saved_catalog = 2; const val catalog_sources_error = 3
} }
object ExternalBundlesEndpoints { const val REGISTRY_HOST = "fixture" }
object json { fun encodeToString(value: CatalogFilters) = value.toString() }
object app {
    fun networkWarningMessage(error: Exception): String? = null
    fun catalogErrorMessage(message: String?) = message.orEmpty()
    fun getString(id: Int, vararg params: Any) = "error:$id"
}
class Api {
    var generation = 1
    var failed = false
    var pending = CompletableDeferred<Unit>()
    val sourceCalls = mutableListOf<Boolean>()
    var cachedSources: List<String>? = null
    fun savedSourceOptions() = cachedSources
    suspend fun getSources(force: Boolean): Result<List<String>> {
        sourceCalls += force
        pending.await()
        if (failed) return Result.failure(IllegalStateException("offline"))
        return Result.success(listOf("source"))
    }
    val versionCalls = mutableListOf<Boolean>()
    suspend fun getBundleHistory(owner: String, repo: String, limit: Int, sourceUrl: String,
        includeReleaseNotes: Boolean, forceRefresh: Boolean = false): Result<List<ExternalBundleSnapshot>> {
        versionCalls += forceRefresh
        if (forceRefresh && failed) return Result.failure(IllegalStateException("offline"))
        return Result.success(listOf(ExternalBundleSnapshot(generation)))
    }
    var saved: List<ExternalBundleSnapshot>? = null
    var scoped: List<ExternalBundleSnapshot>? = null
    val histories = mutableMapOf<String, List<ExternalBundleSnapshot>>()
    var gate: CompletableDeferred<Unit>? = null
    val offsets = mutableListOf<Int>()
    var simulateRetry = false
    val announced = CompletableDeferred<Unit>()
    var latePreview: (suspend (Page) -> Unit)? = null
    var lateRetry: (suspend (Int) -> Unit)? = null
    suspend fun getBundles(filters: CatalogFilters, limit: Int, forceRefresh: Boolean, offset: Int = 0,
        onPreview: (suspend (Page) -> Unit)? = null, onRetry: (suspend (Int) -> Unit)? = null): Result<Page> {
        offsets += offset
        if (simulateRetry) withContext(Dispatchers.IO) {
            latePreview = onPreview
            lateRetry = onRetry
            onPreview?.invoke(Page(listOf(ExternalBundleSnapshot(77)), "preview"))
            onRetry?.invoke(9)
            announced.complete(Unit)
        }
        gate?.await()
        if (failed) return Result.failure(IllegalStateException("offline"))
        val rows = scoped ?: (1..5).map { ExternalBundleSnapshot(generation * 10 + it) }
        return Result.success(Page(rows.drop(offset).take(limit), generation.toString()))
    }
    var complete: Pair<String, List<ExternalBundleSnapshot>>? = null
    fun savedScopedPage(filters: CatalogFilters) = scoped?.let { Page(it, generation.toString()) }
    fun savedBundles(filters: CatalogFilters, generation: String? = null) =
        if (generation != null) complete?.takeIf { it.first == generation }?.second
        else scoped ?: if (filters.release == "all" && filters.sourceUrl.isNotBlank()) histories[filters.sourceUrl] else saved
    fun getApps(filters: CatalogFilters, offset: Int = 0, forceRefresh: Boolean) =
        getAppsPage(filters, offset, forceRefresh).map { it.apps }
    var appsGeneration = 1
    var appsFailed = false
    var appRows: List<PackageNode> = emptyList()
    val appOffsets = mutableListOf<Int>()
    val appForces = mutableListOf<Boolean>()
    val appResponses = mutableMapOf<Int, AppsPage>()
    fun getAppsPage(filters: CatalogFilters, offset: Int = 0, forceRefresh: Boolean): Result<AppsPage> {
        appOffsets += offset
        appForces += forceRefresh
        if (appsFailed || failed) return Result.failure(IllegalStateException("offline"))
        if (!forceRefresh) appResponses[offset]?.let { return Result.success(it) }
        val page = AppsPage(appRows.drop(offset).take(2), appsGeneration.toString())
        appResponses[offset] = page
        return Result.success(page)
    }
}
data class Release(val id: String)
data class History(val data: List<Release>, val generation: String, val nextCursor: String?)
class Sheet {
    val listState = this; val context = app; val viewModel = this; val bundle = CatalogFilters(sourceUrl = "source")
    var loading = false; var force = false; var append = false; var request = 0; var error: String? = null
    var releases = listOf(Release("saved")); var generation: String? = "old"; var nextCursor: String? = "next"
    fun requestScrollToItem(index: Int) {}
    fun releaseHistory(source: String, cursor: String?, refresh: Boolean): History = error("offline")
    fun refresh() {
''' + refresh_click + history_load + r'''
    }
}
class Model(val viewModelScope: CoroutineScope, val api: Api) {
    val PAGE_SIZE = 2; val CACHE_TTL_MS = 900000L; val BUNDLE_CACHE_SCHEMA_VERSION = 6
    private val bundleCache = mutableMapOf<String, BundleCacheEntry>()
    private val disk = mutableMapOf<String, BundleCacheEntry>()
    private val uiThread = Thread.currentThread()
    private fun loadDiskCache(key: String): BundleCacheEntry? {
        check(Thread.currentThread() !== uiThread) { "Discovery read disk on the UI thread" }
''' + disk_read + r'''
    fun legacyPage() {
        disk["$isAppsTab|${json.encodeToString(filters)}"] = BundleCacheEntry(
            bundles = if (isAppsTab) emptyList() else listOf(ExternalBundleSnapshot(7)),
            apps = if (isAppsTab) listOf(PackageNode("old")) else emptyList(),
            loadedAt = System.currentTimeMillis(), nextOffset = 1, canLoadMore = true, schemaVersion = 5)
    }
    private fun persistDiskCache(key: String, entry: BundleCacheEntry) { disk[key] = entry }
    var isPreview = false; var retrySeconds: Int? = null
    fun hasCache() = disk.isNotEmpty() || bundleCache.isNotEmpty()
    fun forgetMemory() = bundleCache.clear()
    fun persistedSummary(): List<String> = disk.values.single().let {
        listOf(it.schemaVersion.toString(), it.catalogGeneration ?: "null", it.nextOffset.toString(), it.canLoadMore.toString())
    }
    var bundles: List<ExternalBundleSnapshot>? = null; var apps: List<PackageNode>? = null
    var errorMessage: String? = null; var currentApiHost: String? = null
    var currentQueryKey = ""; var nextOffset = 0; var refreshToken = 0
    var isAppsTab = false; var isLoading = false; var isLoadingMore = false; var canLoadMore = false
    var isFirstPageRefreshInProgress = false; var refreshVersions = false; var refreshSources = false
    private var loadMoreAfterRefresh = false
    var filters = CatalogFilters(); var isSourcesLoading = false
    var sourcesError: String? = null; var sourceOptions = emptyList<String>()
    var refreshJob: Job? = null; var pageJob: Job? = null; var sourcesJob: Job? = null
    fun invalidatePatchState() {}
    var versionJob: Job? = null; var versionsSource = ""
    var versions = emptyList<String>()
    suspend fun settle() { while (true) { val job = pageJob; job?.join(); if (job === pageJob) return } }
    suspend fun show(release: String, force: Boolean = false) {
        filters = CatalogFilters(release); refresh(force); settle()
    }
    fun ids() = bundles.orEmpty().map { it.bundleId }
''' + methods + r'''
}
fun main() = runBlocking {
    val failures = mutableListOf<String>()
    for (saved in listOf(false, true)) {
        val model = Model(this, Api())
        if (saved) model.api.saved = listOf(ExternalBundleSnapshot(42))
        model.api.simulateRetry = true
        val gate = CompletableDeferred<Unit>()
        model.api.gate = gate
        model.refresh()
        withTimeout(3000) { model.api.announced.await() }
        val expected = if (saved) listOf(42) else listOf(77)
        check(model.ids() == expected && !model.isLoading && model.isPreview == !saved &&
            model.retrySeconds == 9 && !model.canLoadMore && !model.hasCache()) {
            "while blocked saved=$saved rows=${model.ids()} preview=${model.isPreview} retry=${model.retrySeconds}"
        }
        model.loadMore()
        model.api.failed = true
        gate.complete(Unit); model.settle()
        check(model.ids() == expected && model.errorMessage != null && model.isPreview == !saved &&
            model.retrySeconds == null && !model.canLoadMore && !model.hasCache() && model.api.offsets == listOf(0))
        model.api.failed = false
        model.refresh(true); model.settle()
        check(model.ids() == listOf(11, 12) && !model.isPreview && model.retrySeconds == null && model.canLoadMore)
        model.api.gate = CompletableDeferred()
        model.refresh(true); yield()
        check(model.ids() == listOf(11, 12) && !model.isPreview)
        model.api.failed = true; model.api.gate!!.complete(Unit); model.settle()
        check(model.ids() == listOf(11, 12) && !model.isPreview && model.errorMessage != null)
    }
    println("PASS: saved results and provisional preview during retry, offline failure and recovery")
    for (leave in listOf(false, true)) {
        val model = Model(this, Api())
        model.api.simulateRetry = true
        model.api.gate = CompletableDeferred()
        model.configure(CatalogFilters(), false)
        withTimeout(3000) { model.api.announced.await() }
        val running = checkNotNull(model.pageJob)
        val next = if (leave) CatalogFilters() else CatalogFilters(release = "all")
        if (leave) model.cancelRefresh() else model.configure(next, false)
        withTimeout(3000) { running.join() }
        check(running.isCancelled && !model.isPreview && model.retrySeconds == null && !model.hasCache())
        model.api.latePreview!!(Page(listOf(ExternalBundleSnapshot(88)), "obsolete"))
        model.api.lateRetry!!(41)
        check(model.ids().isEmpty() && !model.isPreview && model.retrySeconds == null)
        model.api.simulateRetry = false
        model.api.gate = null
        if (leave) model.configure(next, false)
        model.refreshJob?.join(); model.settle()
        check(model.ids() == listOf(11, 12) && model.api.offsets == listOf(0, 0))
    }
    println("PASS: cancel on filter changes and disposal, reject late callbacks and reload on return")
    for (apps in listOf(false, true)) {
        val old = Model(this, Api())
        old.isAppsTab = apps; old.filters = CatalogFilters(packageName = "sample")
        old.legacyPage(); old.api.failed = true
        old.refresh(); old.settle()
        if (old.canLoadMore || (if (apps) old.apps != listOf(PackageNode("old")) else old.ids() != listOf(7))) {
            failures += "schema 5 lost apps=$apps"
        }
    }
    val sheet = Sheet()
    sheet.refresh()
    if (sheet.error == null || sheet.releases != listOf(Release("saved")) || sheet.generation != "old" ||
        sheet.nextCursor != "next") failures += "failed history refresh erased visible page"
    for (disk in listOf(false, true)) {
        val view = Model(this, Api())
        view.show("latest")
        check(view.ids() == listOf(11, 12))
        view.show("release")
        view.api.generation = 2
        view.show("release", true)
        if (disk) view.forgetMemory()
        view.show("latest")
        view.loadMore(); view.settle()
        if (view.ids() != listOf(21, 22, 23, 24)) failures += "switch disk=$disk: ${view.ids()}"
    }
    val view = Model(this, Api())
    view.show("latest")
    view.api.generation = 2
    view.loadMore(); view.settle()
    if (view.ids() != listOf(21, 22)) failures += "changed during paging: ${view.ids()}"
    view.api.failed = true
    view.show("latest", true)
    check(!view.canLoadMore && view.errorMessage != null && view.ids().isNotEmpty())
    for (saved in listOf(emptyList(), listOf(ExternalBundleSnapshot(11)))) {
        view.api.saved = saved
        view.forgetMemory()
        view.show("latest", true)
        if (view.ids() != listOf(21, 22)) failures += "offline replaced exact result: ${view.ids()}"
    }
    view.show("uncached")
    check(view.ids() == listOf(11) && !view.canLoadMore)
    for (release in listOf("latest", "all")) {
        val offline = Model(this, Api())
        offline.filters = CatalogFilters(release, "source")
        offline.refresh(); offline.settle()
        offline.api.failed = true
        offline.api.complete = "1" to (11..15).map(::ExternalBundleSnapshot)
        offline.refresh(true); offline.settle()
        if (offline.ids() != (11..15).toList() || offline.canLoadMore || offline.errorMessage == null) {
            failures += "lost matching offline $release pages"
        }
        offline.api.complete = "2" to (21..25).map(::ExternalBundleSnapshot)
        offline.refresh(true); offline.settle()
        check(offline.ids().all { it < 20 } && offline.ids().isNotEmpty()) { "mixed generations" }
    }
    for (disk in listOf(false, true)) for (replacement in listOf(emptyList(), listOf(21))) {
        val scoped = Model(this, Api())
        val first = CatalogFilters(sourceUrl = "source")
        scoped.filters = first
        scoped.api.scoped = listOf(ExternalBundleSnapshot(11))
        scoped.refresh(); scoped.settle()
        check(!scoped.canLoadMore && scoped.ids() == listOf(11))
        scoped.api.generation = 2
        scoped.api.scoped = replacement.map(::ExternalBundleSnapshot)
        scoped.filters = first.copy(sort = "updated_asc")
        scoped.refresh(true); scoped.settle()
        check(scoped.ids() == replacement)
        if (disk) scoped.forgetMemory()
        scoped.api.failed = true
        scoped.filters = first
        scoped.refresh(); scoped.settle()
        if (scoped.ids() != replacement || scoped.canLoadMore) failures += "obsolete exact page disk=$disk expected=$replacement"
        scoped.api.scoped = null
        scoped.forgetMemory(); scoped.refresh(); scoped.settle()
        if (scoped.ids() != replacement) failures += "eviction revived a withdrawn release"
    }
    for (generation in listOf("1", "2")) {
        val expired = Model(this, Api())
        expired.show("latest")
        expired.forgetMemory(); expired.refresh(); expired.settle()
        check(expired.canLoadMore && expired.ids() == listOf(11, 12))
        expired.api.failed = true
        expired.api.complete = generation to (11..15).map(::ExternalBundleSnapshot)
        expired.loadMore(); expired.settle()
        val expected = if (generation == "1") (11..15).toList() else listOf(11, 12)
        if (expired.ids() != expected || expired.canLoadMore || expired.errorMessage == null) {
            failures += "offline continuation generation=$generation: ${expired.ids()}"
        }
    }
    val paging = Model(this, Api())
    paging.show("latest")
    paging.api.gate = CompletableDeferred()
    paging.refresh(); yield()
    check(!paging.isLoading && paging.canLoadMore)
    paging.loadMore(); paging.loadMore(); yield()
    check(paging.api.offsets == listOf(0, 0))
    paging.api.gate!!.complete(Unit); paging.settle()
    if (paging.ids() != listOf(11, 12, 13, 14) || paging.api.offsets != listOf(0, 0, 2)) {
        failures += "pending paging: ${paging.api.offsets}"
    }
    paging.api.gate = CompletableDeferred()
    paging.refresh(); yield(); paging.loadMore()
    paging.api.gate = null
    paging.show("other")
    check(paging.ids() == listOf(11, 12)) { "Applied an old page request to another filter" }
    for (release in listOf("all", "release", "prerelease")) {
        val model = Model(this, Api())
        model.filters = CatalogFilters(release, "source")
        model.refresh(force = true); model.settle()
        model.api.failed = true
        model.loadVersions("source"); model.versionJob?.join()
        if (model.versions != listOf("v1") || model.api.versionCalls != listOf(false)) {
            failures += "refetched cached $release history"
        }
    }
    val choices = Model(this, Api())
    choices.filters = CatalogFilters("all", "source")
    choices.refresh(); choices.settle()
    choices.loadVersions("source"); choices.versionJob?.join()
    check(choices.versions == listOf("v1"))
    choices.api.generation = 2
    choices.filters = CatalogFilters("latest", "source")
    choices.refresh(); choices.settle()
    choices.loadVersions("source"); choices.versionJob?.join()
    if (choices.versions != listOf("v2")) failures += "picker reused old generation"
    val retained = choices.versions
    choices.api.failed = true
    choices.refresh(true); choices.settle()
    if (choices.versions != retained) failures += "cleared selected version on refresh"
    choices.loadVersions("source"); choices.versionJob?.join()
    if (choices.versions != retained || choices.api.versionCalls.last() != true) failures += "lost offline choices"
    choices.loadVersions("other"); choices.versionJob?.join()
    check(choices.versions.isEmpty()) { "wrong source choices" }
    val cold = Model(this, Api())
    cold.filters = CatalogFilters("latest", "source")
    cold.api.histories["source"] = listOf(ExternalBundleSnapshot(3), ExternalBundleSnapshot(2))
    cold.api.saved = listOf(ExternalBundleSnapshot(99))
    cold.api.failed = true
    cold.refresh(true); cold.settle()
    cold.loadVersions("source"); cold.versionJob?.join()
    if (cold.versions != listOf("v3", "v2")) failures += "cold picker lost saved history"
    cold.loadVersions("other"); cold.versionJob?.join()
    check(cold.versions.isEmpty()) { "cold picker showed another source" }
    cold.api.failed = false; cold.api.generation = 4
    cold.loadVersions("source"); cold.versionJob?.join()
    check(cold.versions == listOf("v4") && cold.api.versionCalls.last()) { "offline choices suppressed fresh retry" }
    val offlinePicker = Model(this, Api())
    offlinePicker.api.pending.complete(Unit)
    offlinePicker.api.cachedSources = listOf("saved")
    offlinePicker.api.failed = true
    offlinePicker.show("latest", true)
    offlinePicker.loadSources(); offlinePicker.sourcesJob?.join()
    if (offlinePicker.sourceOptions != listOf("saved") || offlinePicker.sourcesError == null) {
        failures += "offline source choices missing"
    }
    offlinePicker.api.failed = false
    offlinePicker.loadSources(); offlinePicker.sourcesJob?.join()
    if (offlinePicker.api.sourceCalls != listOf(true, true) || offlinePicker.sourceOptions != listOf("source") ||
        offlinePicker.sourcesError != null) failures += "source picker lost refresh retry"
    val picker = Model(this, Api())
    picker.loadSources(); yield()
    picker.show("latest", true)
    picker.api.pending.complete(Unit); picker.sourcesJob?.join()
    picker.loadSources(); picker.sourcesJob?.join()
    if (picker.api.sourceCalls != listOf(false, true)) failures += "source refresh: ${picker.api.sourceCalls}"
    val appsApi = Api()
    appsApi.appRows = listOf(PackageNode("a"), PackageNode("b"), PackageNode("c"))
    val appsView = Model(this, appsApi)
    appsView.isAppsTab = true
    appsView.refresh(); appsView.settle()
    if (appsView.apps?.map { it.name } != listOf("a", "b") || !appsView.canLoadMore || appsApi.appOffsets != listOf(0)) {
        failures += "apps first page: ${appsView.apps?.map { it.name }} ${appsApi.appOffsets}"
    }
    appsApi.appsGeneration = 2
    appsApi.appRows = listOf(PackageNode("fresh"))
    appsView.loadMore(); appsView.settle()
    if (appsView.apps?.map { it.name } != listOf("fresh") || appsView.canLoadMore || appsApi.appOffsets != listOf(0, 2, 0)) {
        failures += "apps page appended across generations: ${appsView.apps?.map { it.name }} ${appsApi.appOffsets}"
    }
    if (appsApi.appForces != listOf(false, false, true)) {
        failures += "apps generation restart reused the raw response cache: ${appsApi.appForces}"
    }
    val schema5Replacement = Model(this, Api())
    schema5Replacement.legacyPage()
    schema5Replacement.api.failed = true
    schema5Replacement.api.generation = 3
    schema5Replacement.api.scoped = (33..35).map { ExternalBundleSnapshot(it) }
    schema5Replacement.refresh(); schema5Replacement.settle()
    val savedReplacement = schema5Replacement.persistedSummary()
    if (savedReplacement != listOf("6", "3", "2", "true")) {
        failures += "schema 5 replacement persisted old schema: ${savedReplacement}"
    }
    check(failures.isEmpty()) { failures.joinToString() }
    println("PASS: filter switches, catalog turnover, offline fallback and pending source refresh")
}
'''
(ROOT / "build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="discovery-refresh-", dir=ROOT / "build") as directory:
    work = Path(directory)
    main = work / "Main.kt"
    main.write_text(fixture, encoding="utf-8")
    java, cp = env["JAVA"], env["cp"]
    subprocess.run([java, "-cp", cp(env["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
                    "-no-reflect", "-jvm-target", "17", "-classpath", cp(env["deps"]), "-d", work / "classes", main],
                   check=True, timeout=120)
    for flags in ([], ["-ea"]):
        subprocess.run([java, *flags, "-cp", cp([work / "classes"] + env["deps"]), "MainKt"], check=True, timeout=30)

# The version picker keeps its field title while the closed chip can show the selected version.
screen = (ROOT / "app/src/main/java/app/universal/patch/manager/ui/screen/PatchBundleDiscoveryScreen.kt").read_text(encoding="utf-8")
menu = (ROOT / "app/src/main/java/app/universal/patch/manager/ui/screen/CatalogFilterMenu.kt").read_text(encoding="utf-8")
start = screen.rfind("CatalogFilterMenu(", 0, screen.index("selected = selectedVersion"))
version_call = screen[start:start + 700]
assert "label = stringResource(R.string.catalog_bundle_version)" in version_call, version_call
assert "chipLabel = selectedVersion.ifBlank { stringResource(R.string.catalog_bundle_version) }" in version_call, version_call
assert "?: chipLabel" in menu
assert "Text(label, style = MaterialTheme.typography.titleLarge)" in menu
print("catalog filter menu keeps field title")
