"""Run the Manager settings and Everything downloader import path offline with fixture APKs."""
from pathlib import Path
import subprocess
import tempfile
import tomllib

ROOT = Path(__file__).resolve().parents[4]
BASE = ROOT / "app/src/main/java/app/universal/patch/manager"
helper = ROOT / "app/src/test/scripts/bundle-ui-issues-test.py"
env = {"__file__": str(helper)}
exec(helper.read_text(encoding="utf-8").split('(ROOT / "build").mkdir', 1)[0], env)
repo = (BASE / "domain/repository/DownloaderPluginRepository.kt").read_text(encoding="utf-8")
vm = (BASE / "ui/viewmodel/ImportExportViewModel.kt").read_text(encoding="utf-8")


def between(text, start, end):
    i = text.index(start)
    return text[i:text.index(end, i)]


for entry, snapshot in (("fun importEverything(source: Uri)", "settings"),
                        ("fun importManagerSettings(\n        source: Uri", "exportFile.settings")):
    body = between(vm, entry, "            isImportingManagerSettings = false")
    assert body.index(f"applyImportedManagerSettings({snapshot}, previousSettings) {{") < body.index(
        f"refreshImportedRepositories({snapshot}, previousSettings)")
apply_settings = between(vm, "    private suspend fun applyImportedManagerSettings(", "    private suspend fun finishManagerSettingsImport(")
apply_settings = apply_settings.split("        } ?: settings\n", 1)[1].rstrip().removesuffix("}")
refresh = between(vm, "        if (settings.acknowledgedDownloaderPlugins", "        if (settings.patcherRuntimePluginSourcesJson")
entry_body = "        suspend fun afterRestore() {\n" + refresh + "            continued++\n        }\n" + apply_settings
# Exercise both real backup builders and their serialized containers. Only unrelated sections are stubbed.
preferences = (BASE / "domain/manager/PreferencesManager.kt").read_text(encoding="utf-8")
assert "snapshot = exportDiscoverySettings(snapshot)" in preferences
export_field = between(preferences, "    private fun EditorContext.exportDiscoverySettings(", "            trustedApkDownloadHelpersJson =")
export_field = export_field[export_field.index("            downloaderPluginSourcesJson ="):]
export_types = between(vm, "@Serializable\ndata class ManagerSettingsExportFile(", "@Serializable\ndata class PatchSelectionExportFile(")
export_builders = between(vm, "internal suspend fun managerSettingsBackup(", "internal fun PatchBundleSource.canExportSelection(")
export_builders += vm[vm.index("internal suspend fun everythingBackup("):]
catalog = (BASE / "ui/viewmodel/DownloaderCatalogViewModel.kt").read_text(encoding="utf-8")
repair_call = next(
    line.strip() for line in catalog.splitlines() if "repository." in line and "existing.entry.id" in line)
legacy = (BASE / "domain/manager/LegacyManagerImport.kt").read_text(encoding="utf-8")
migration = between(legacy, "private const val CURRENT_MANAGER_REPO", "/** Historical builds")
migration += between(legacy, "internal fun migrateManagerPluginSources(", "/** Old and new package trust")
methods = "\n".join(between(repo, start, end) for start, end in [
    ("    fun catalogSource(", "    fun unwrapParceledData("),
    ("    suspend fun importSourcesFromUrl(", "    suspend fun removeSource("),
    ("    suspend fun trustSource(", "    private val updateCheckMutex"),
    ("    private val updateCheckMutex", "    suspend fun catalogAssets("),
    ("    suspend fun catalogAssets(", "    fun catalogSource("),
    ("    private suspend fun loadManagedSource(", "    private data class ResolvedPluginPackage("),
    ("    private fun verifyArchiveTrust(", "    private fun archiveSignatureHex("),
    ("    private suspend fun readTrustedApkDownloadHelpers(", "    private suspend fun writeTrustedApkDownloadHelpers("),
    ("    private fun migrateHelperTrustScope(", "    private fun managedSourceDirectory("),
    ("    private fun managedSourceDirectory(", "    private fun ensureManagedSourceIsReadOnly("),
    ("    private fun isSupportedDownloaderAsset(", "    private companion object"),
    ("        val VERSION_SUFFIX_REGEX", "        val addAssetPath"),
])
scope_migration = between(repo, "        val sourceEntries = withContext(Dispatchers.IO) {", "        val managedSources =")
helper_trust = between(repo, "        val managedHelperPackages =", "        _pluginStates.value = installedPlugins")
api = (BASE / "network/api/UpmAPI.kt").read_text(encoding="utf-8")
service = (BASE / "network/service/HttpService.kt").read_text(encoding="utf-8")
response = between(api, "fun <T> APIResponse<T>.successOrThrow(", "private const val MANAGER_REPO_URL")
lookup = between(api, "    private suspend inline fun <reified T> githubRequest(", "    private suspend fun apiUrl()")
lookup += between(api, "    suspend fun getRepositoryReleaseHistory(", "    suspend fun getContributors(")
request_policy = between(service, "internal class CatalogRequestPolicy(", "internal class BundleRequestGuard(")
request = between(service, "    @PublishedApi\n    internal suspend fun requestGuard(", "    suspend fun streamTo(")
request += between(service, "    class TooManyRequestsException(", "    @PublishedApi\n    internal fun HttpResponse.retryAfterMillis()")
assert methods.count("    private suspend fun replaceManagedApk(") == 1
# Windows denies replacing read-only destinations. Android uses POSIX directory permissions.
methods += between(repo, "    private fun ensureManagedSourceIsReadOnly(", "    private fun createArchiveContext(").replace(
    "if (!file.exists()", 'if (File.separatorChar != \'/\' || !file.exists()')
fixture = r'''
package fixture

import app.universal.patch.manager.network.downloader.*
import app.universal.patch.manager.network.downloader.DownloaderPluginSourceState.State
import app.universal.patch.manager.network.dto.*
import app.universal.patch.manager.network.runtime.*
import app.universal.patch.manager.network.api.scanRepositoryReleasePages
import app.universal.patch.manager.network.utils.*
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import java.io.IOException
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.*
import kotlinx.serialization.*
import kotlinx.serialization.json.*
import java.net.URI
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import org.junit.Test

''' + request_policy + migration + response + r'''
class Uri(val file:File) {
    companion object {
        fun encode(value:String)=value
        fun decode(value:String)=java.net.URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    }
}
class HttpRequestBuilder {
    var path=""
    fun url(value:String) { path=value }
    var authorized=false
    fun header(name:String, value:String) {
        check(name=="Authorization" && value=="Bearer synthetic")
        authorized=true
    }
}
class Reply(val status:HttpStatusCode, val body:String) {
    fun bodyAsText()=body
    fun retryAfterMillis()=0L
}
const val MAX_RETRY_ATTEMPTS=3
const val INITIAL_RETRY_DELAY_MS=1000L
const val MAX_RETRY_DELAY_MS=30000L

const val tag = "test"
val json = Json { ignoreUnknownKeys = true }
object Log {
    var leaked=false
    fun e(tag:String, message:String, error:Throwable?=null) {
        if ("fixture-private" in message) leaked=true
    }
    fun w(tag:String, message:String, error:Throwable?=null) {}
}
class Setting<T>(var value:T) {
    var failWrite=false
    var rejectedWrites=0
    fun get()=value
    fun update(v:T) {
        if (failWrite) { rejectedWrites++; throw java.io.IOException("write failed") }
        value=v
    }
}
class PreferencesManager {
    val gitHubPat=Setting("")
    @Serializable data class SettingsSnapshot(val downloaderPluginSourcesJson:String?=null,
        val patchBundleDiscoveryFiltersExpanded:Boolean?=null,
        val acknowledgedDownloaderPlugins:Set<String>?=null, val trustedApkDownloadHelpersJson:String?=null)
    val downloaderPluginSourcesJson=Setting("")
    val trustedApkDownloadHelpersJson=Setting("")
    val allowMeteredUpdates=Setting(false)
    val patchSelectionSectionOverrides=Setting(emptySet<String>())
    suspend fun exportSettings()=SettingsSnapshot(
''' + export_field + r'''
    )
    fun importSettings(settings:SettingsSnapshot, restoreRuntimes:Boolean) {
        settings.downloaderPluginSourcesJson?.let { downloaderPluginSourcesJson.value=migrateManagerPluginSources(it) }
        settings.trustedApkDownloadHelpersJson?.let { trustedApkDownloadHelpersJson.value=it }
    }
}
@Serializable class AutoBackupRetention
object AutoBackupWorker {
    fun exportFrequencies(context:Context):Map<String,String>?=null
    fun folder(context:Context):String?=null
    fun retention(context:Context):AutoBackupRetention?=null
}
@Serializable class PatchBundleExportFile
@Serializable class PatchProfileExportFile(val profiles:List<String>)
@Serializable class PatchSelectionExportFile(val version:Int=2)
object PatchBundleRepository {
    val sources=listOf(emptyList<String>())
    fun sourcesForBackup()=sources.first()
}
object PatchProfileRepository { fun exportProfiles(sources:List<String>)=emptyList<String>() }
object PatchSelectionRepository
object PatchOptionsRepository
fun sectionStatesForBackup(sources:List<String>,overrides:Set<String>)=emptyList<PatchSectionStateExport>()
fun patchBundlesBackup(repo:PatchBundleRepository,sources:List<String>)=BundleBackup()
class BundleBackup { val exportFile=PatchBundleExportFile() }
fun patchSelectionBackup(repo:PatchBundleRepository,selection:PatchSelectionRepository,options:PatchOptionsRepository)=
    PatchSelectionExportFile()
''' + export_types + export_builders + r'''
object patcherRuntimePluginRepository {
    suspend fun importSettingsWithRuntimeRestore(settings:PreferencesManager.SettingsSnapshot,
        apply:suspend (PreferencesManager.SettingsSnapshot, Boolean)->Unit) = apply(settings, false)
}
object Context { const val MODE_PRIVATE=0 }
object R { object string { const val downloader_download_title=0 } }
object app {
    val cacheDir=File(System.getProperty("fixtures"))
    val contentResolver get()=this
    fun openInputStream(uri:Uri)=uri.file.inputStream()
    fun getString(id:Int, name:String)=name
    fun getSharedPreferences(name:String, mode:Int)=this
    fun getString(key:String, fallback:String):String?=fallback
    fun edit()=this
    fun putString(key:String, value:String)=this
    fun apply() {}
}
@Serializable data class PendingDownloaderUpdate(val sourceId:String,val key:String?,val prerelease:Boolean?,
    val name:String,val version:String)
object DownloaderUpdateNotifications {
    fun showAvailable(context:app, items:List<PendingDownloaderUpdate>) {}
    fun showCompleted(context:app, items:List<PendingDownloaderUpdate>) {}
}
object downloadProgressNotifier {
    fun begin(title:String)=this
    fun update(bytes:Long,total:Long?) {}
    fun updateTitle(title:String) {}
    fun fail() {}; fun complete() {}; fun cancel() {}
}
fun String.toDownloaderMainName()=this
data class PackageInfo(val packageName:String, val signer:String, val versionName:String="test")
data class Resolved(val displayName:String, val version:String, val plugins:List<LoadedDownloaderPlugin>)
object pm { fun getArchiveLabel(file:File, info:PackageInfo):String?=null }
object ApkDownloadHelperContract { fun isHelperArchive(file:File, info:PackageInfo)=info.packageName=="helper" }
class Repository(val managedSourceRoot:File) {
    val prefs=PreferencesManager()
    val networkInfo=this
    var connected=true
    var unmetered=true
    fun isConnected()=connected
    fun isUnmetered()=unmetered
    val _sourceStates=MutableStateFlow(emptyMap<String,DownloaderPluginSourceState>())
    val sourceStates=_sourceStates
    val requests=mutableListOf<String>()
    val downloads=mutableListOf<String>()
    var assets=listOf("plugin-1.0.apk")
    var cancelled=false
    var cancelAt=0
    var afterLookup:()->Unit={}
    var afterDownload:()->Unit={}
    var retryMetered=false
    var reloadFailure=false
    data class Discovery(val filtersExpanded:Boolean=false)
    var state=Discovery()
    val discoveryStateStore=this
    fun update(change:(Discovery)->Discovery) { state=change(state) }
    var deferredImportedAutoPatchSettings:PreferencesManager.SettingsSnapshot?=null
    val deferred=PreferencesManager.SettingsSnapshot()
    var finalized=0
    fun finishManagerSettingsImport(previousSettings:PreferencesManager.SettingsSnapshot) { finalized++ }
    suspend fun repair(id:String) {
        val existing=sourceStates.value.getValue(id)
        val repository=this
        val onProgress:(RuntimeDownloadProgress)->Unit={}
        ''' + repair_call + r'''
    }
    val reloadMutex=Mutex()
    var downloadedPackage:String?=null
    var downloadedSigner="signer"
    val loadedPackages=mutableListOf<String>()
    fun createArchiveContext(info:PackageInfo)=info
    fun loadResolvedPluginPackage(packageInfo:PackageInfo, pluginContext:PackageInfo, sourceId:String):Resolved {
        loadedPackages+=packageInfo.packageName
        check(packageInfo.packageName!="noMetadata" && packageInfo.versionName!="broken") { "Missing downloader class metadata" }
        return Resolved(packageInfo.packageName,packageInfo.versionName,emptyList())
    }
    var continued=0
    data class Helper(val packageName:String)
    var installedHelperSignatures=emptyMap<String,String>()
    var availableHelpers=emptyList<Helper>()
    private val api = this
    private val client = this
    private class RepoConfig(val apiBase:String)
    private fun parseRepoUrl(url:String) = RepoConfig(url)
    inner class Transport {
        suspend fun request(builder:HttpRequestBuilder.()->Unit) = send(builder)
    }
    val http = Transport()
    var channel:Boolean? = false
    var metadataRetry = false
    var metadataPage = false
    var designated = "v2"
    var historyTag = "v2"
    var privateResponse:Reply?=null
    var privateRequests=0
    suspend fun send(builder:HttpRequestBuilder.()->Unit):Reply {
        val request=HttpRequestBuilder().apply(builder)
        check(request.authorized==(privateResponse!=null))
        privateResponse?.let { privateRequests++; return it }
        val path = request.path
        val byTag = "/tags/" in path
        val latest = path.endsWith("/releases/latest")
        val version = if (byTag) path.substringAfterLast('/') else if (latest) designated else historyTag
        requests += if (latest) "latest" else if (byTag) version else "channel:$channel"
        afterLookup()
        if (metadataRetry && requests.size == 1) return Reply(HttpStatusCode.TooManyRequests, "")
        val release = GitHubRelease(version, prerelease=channel==true, assets=assets.map { GitHubAsset(it,it) })
        if (latest) return Reply(HttpStatusCode.OK, json.encodeToString(release))
        val rows = if (metadataPage && requests.size == 1) (1..20).map {
            release.copy(tagName="preview$it", prerelease=true)
        } else listOf(release)
        return Reply(HttpStatusCode.OK, if (byTag) json.encodeToString(release) else json.encodeToString(rows))
    }
''' + lookup.replace('        val target = limit.coerceAtLeast(1)',
    '        channel = prerelease\n        val target = limit.coerceAtLeast(1)') + request + r'''
    val httpService=this
    val guarded get()=this
    private fun retryWarning(message:String) {}
    fun HttpRequestBuilder.guardRedirects(check:suspend ()->Unit) {} // Real redirects: GitLabBundleAccessTest.
    fun url(value:String) { downloads+=value }
    suspend fun downloadToFile(saveLocation:File, builder:suspend ()->Unit,
        beforeRequest:(suspend ()->Unit)?, onProgress:(Long,Long?)->Unit) {
        beforeRequest?.invoke(); builder()
        if (retryMetered) { unmetered=false; beforeRequest?.invoke(); builder() }
        afterDownload()
        saveLocation.writeText((downloadedPackage ?: downloads.last().substringBefore('-')) + ":$downloadedSigner")
        if (cancelled || downloads.size==cancelAt) throw CancellationException("stop")
    }
    fun readArchivePackageInfo(file:File):PackageInfo {
        val text=file.readText()
        check(':' in text)
        return PackageInfo(text.substringBefore(':'), text.substringAfter(':').substringBefore(':'),
            if (text.endsWith(":broken")) "broken" else "test")
    }
    fun archiveSignatureHex(info:PackageInfo)=info.signer
    suspend fun reload() {
        check(!reloadFailure) { "reload failed" }
''' + scope_migration + r'''
        val managedSources=sourceEntries.associate { entry ->
            entry.id to loadManagedSource(entry,emptyMap(),installedHelperSignatures)
        }
        _sourceStates.value=managedSources
        val apkDownloadHelpers=installedHelperSignatures.keys.map(::Helper)
''' + helper_trust + r'''
        availableHelpers=trustedHelpers
    }
    suspend fun seed(entry:DownloaderPluginSourceEntry, content:String="plugin:signer") {
        writeSourceEntries(listOf(entry))
        sourceFile(entry).apply { parentFile.mkdirs(); writeText(content) }
    }
    suspend fun rememberWithoutApks(vararg entries:DownloaderPluginSourceEntry) = writeSourceEntries(entries.toList())
    suspend fun saved()=readSourceEntries().single()
    suspend fun import(vararg entries:DownloaderPluginSourceEntry) = apply(
        PreferencesManager.SettingsSnapshot(json.encodeToString(entries.toList())))
    suspend fun apply(settings:PreferencesManager.SettingsSnapshot) {
        val preferencesManager=prefs
        val downloaderPluginRepository=this
        val importedSettings=settings
        val previousSettings=PreferencesManager.SettingsSnapshot()
''' + entry_body + r'''
    }
''' + methods + r'''
}
class RestoreTest {
    @org.junit.Rule @JvmField val results:org.junit.rules.TestWatcher=object:org.junit.rules.TestWatcher() {
        override fun succeeded(description:org.junit.runner.Description) {
            println("\nJUNIT_OK ${description.className}.${description.methodName}")
        }
    }
    val repo=Repository(File(System.getProperty("fixtures"),UUID.randomUUID().toString()))
    val pin=DownloaderPluginSourceEntry("remote","https://github.com/example/downloaders","plugin",
        autoUpdate=false,versionKey="v1:plugin-1.0.apk",trustedSignatureHex="signer")
    private suspend fun pendingUrlAtApprovedTag(signer:String, expected:String="other", tag:String="v1") {
        repo.rememberWithoutApks(pin)
        val wanted=pin.copy(versionKey="v2:plugin-1.1.apk",autoUpdate=true,trustedSignatureHex=expected)
        repo.connected=false; repo.import(wanted)
        val current=reopen(); current.reload()
        val before=current.saved()
        check(before.versionKey==wanted.versionKey && before.pendingRestore?.approvedFilename=="plugin-1.0.apk")
        current.assets=listOf("plugin-1.1.apk"); current.downloadedSigner=signer
        val result=runCatching { current.importSourcesFromUrl("${pin.repoUrl}/releases/download/$tag/plugin-1.1.apk") }
        check(current.requests==listOf(tag) && current.downloads==current.assets)
        if (signer!=expected) {
            check(result.exceptionOrNull() is SecurityException && current.saved()==before &&
                current.loadedPackages.isEmpty() && current.managedSourceRoot.walk().none { it.isFile }) {
                "withdrawing the approved file accepted its signer for the sibling"
            }
        } else if (tag=="v1") {
            check(result.getOrNull()==1) { "rejected sibling signed by its own signer" }
            val saved=current.saved()
            val restarted=reopen(current); restarted.reload()
            check(saved.id!=pin.id && saved.trustedSignatureHex==null && saved.versionKey=="v1:plugin-1.1.apk" &&
                restarted.sourceStates.value.getValue(saved.id).state is State.Untrusted &&
                current.loadedPackages.isEmpty() && restarted.loadedPackages.isEmpty() && !localApk().exists()) {
                "same-tag withdrawal transferred approval after restart"
            }
        } else {
            check(result.getOrNull()==1 && current.saved()==wanted.copy(versionKey="$tag:plugin-1.1.apk"))
            check(current.sourceStates.value.getValue(pin.id).state is State.Loaded)
        }
    }
    @Test fun withdrawnUrlRejectsOldSigner()=runBlocking { pendingUrlAtApprovedTag("signer") }
    @Test fun withdrawnUrlAcceptsSiblingSigner()=runBlocking { pendingUrlAtApprovedTag("other") }
    @Test fun withdrawnUrlNeverTransfersSharedApproval()=runBlocking { pendingUrlAtApprovedTag("signer","signer") }
    @Test fun uniqueNewTagUrlRetainsApproval()=runBlocking { pendingUrlAtApprovedTag("signer","signer","v3") }

    private suspend fun interruptedHelperPin(helper:Boolean) {
        val original=pin.copy(versionKey="v0:plugin-1.0.apk")
        repo.seed(original,""); repo.connected=false
        repo.prefs.downloaderPluginSourcesJson.failWrite=true
        repo.import(pin.copy(trustedAsHelperApp=helper))
        check(repo.finalized==1 && repo.continued==1 && repo.requests.isEmpty())
        val current=reopen(); current.reload()
        val before=current.saved()
        val result=runCatching { current.repair(pin.id) }
        check(current.downloads==listOf("plugin-1.0.apk"))
        if (helper) {
            check(result.exceptionOrNull() is SecurityException && localApk().readText().isEmpty() &&
                current.loadedPackages.isEmpty() && current.saved()==before) { "lost helper constraint on failed repair-pin write" }
            check(before.pendingRestore?.expectHelper==true)
            current.downloadedPackage="helper"; current.repair(pin.id)
            val restarted=reopen(current); restarted.reload()
            check(restarted.saved().trustedSignatureHex==null && restarted.sourceStates.value.values.single().state is State.Untrusted)
        } else {
            check(result.isSuccess && current.saved().trustedSignatureHex=="signer" && current.loadedPackages.isNotEmpty())
        }
        check(repo.prefs.downloaderPluginSourcesJson.rejectedWrites==0) { "archive checks before metadata writes" }
    }
    @Test fun failedRepairWriteCannotLoseHelperConstraint()=runBlocking { interruptedHelperPin(true) }
    @Test fun failedRepairWriteStillAllowsOrdinaryRepair()=runBlocking { interruptedHelperPin(false) }
    @Test fun interruptedReloadKeepsHelperConstraintInFirstCommit()=runBlocking {
        repo.seed(pin.copy(versionKey="v0:plugin-1.0.apk"),"old:signer:broken")
        repo.connected=false; repo.reloadFailure=true
        check(runCatching { repo.import(pin.copy(trustedAsHelperApp=true)) }.isFailure && repo.finalized==1)
        val current=reopen(); current.reload()
        val before=current.saved()
        val error=runCatching { current.repair(before.id) }.exceptionOrNull()
        check(current.downloads==listOf("plugin-1.0.apk"))
        check(error is SecurityException && before.pendingRestore?.expectHelper==true && "plugin" !in current.loadedPackages &&
            localApk().readText()=="old:signer:broken") { "helper restriction absent from first settings commit" }
    }
    @Test fun legacyPendingWithoutApprovalTagDoesNotGuessRename()=runBlocking {
        repo.rememberWithoutApks(pin.copy(autoUpdate=true,versionKey="v2:plugin-1.1.apk",
            pendingRestore=PendingDownloaderRestore("other",false,"plugin-1.0.apk")))
        val before=repo.saved(); repo.assets=listOf("plugin-1.1.apk")
        val error=runCatching { repo.importSourcesFromUrl("${pin.repoUrl}/releases/download/v1/plugin-1.1.apk") }.exceptionOrNull()
        check(repo.downloads==repo.assets)
        check(error is SecurityException && repo.saved()==before && repo.loadedPackages.isEmpty() && !localApk().exists()) {
            "legacy pending record guessed an approved rename"
        }
    }

    private suspend fun healthyMovingSelection(alias:Boolean=false, separateId:Boolean=false, unapproved:Boolean=false,
                                               unique:Boolean=false, deferred:Boolean=false, differentSigner:Boolean=false) {
        val local=pin.copy(autoUpdate=true,trustedSignatureHex=if (unapproved) null else "signer")
        repo.seed(local,"prior:signer")
        val wanted=local.copy(id=if (separateId) "backup" else pin.id,versionKey="v2:plugin-1.1.apk",
            trustedSignatureHex=if (differentSigner) "other" else "signer",
            repoUrl=if (alias) pin.repoUrl.replace("example","Example") else pin.repoUrl)
        repo.assets=if (unique) listOf("plugin-1.1.apk") else listOf("plugin-1.1.apk","plugin-1.0.apk")
        repo.downloadedSigner=checkNotNull(wanted.trustedSignatureHex); repo.connected=!deferred
        repo.import(wanted)
        val current=if (!deferred) repo else reopen().also {
            check(repo.requests.isEmpty() && localApk().readText()=="prior:signer")
            it.assets=repo.assets.reversed(); it.downloadedSigner=repo.downloadedSigner; it.updateCheck()
        }
        if (unique) {
            check(current.downloads.isEmpty() && current.saved()==local && localApk().readText()=="prior:signer")
            return
        }
        check(current.downloads==listOf("plugin-1.1.apk")) { "healthy cross-tag restore discarded explicit sibling" }
        val saved=current.saved()
        check(saved.versionKey==wanted.versionKey && saved.id!=pin.id && saved.trustedSignatureHex==null && saved.autoUpdate)
        check(localApk().readText()=="prior:signer" && "plugin" !in current.loadedPackages)
        check(current.managedSourceRoot.resolve(saved.id).resolve("downloader.apk").readText()=="plugin:${wanted.trustedSignatureHex}")
        val restarted=reopen(current); restarted.reload()
        check(restarted.sourceStates.value.getValue(saved.id).state is State.Untrusted && restarted.loadedPackages.isEmpty())
        restarted.assets=repo.assets; restarted.import(wanted)
        check(restarted.saved()==saved && restarted.downloads.isEmpty())
    }
    @Test fun healthyCrossTagMovingSibling()=runBlocking { healthyMovingSelection() }
    @Test fun healthyCrossTagAliasDistinctId()=runBlocking { healthyMovingSelection(alias=true,separateId=true) }
    @Test fun healthyCrossTagDifferentSigner()=runBlocking { healthyMovingSelection(differentSigner=true) }
    @Test fun healthyUnapprovedCrossTagSibling()=runBlocking { healthyMovingSelection(unapproved=true) }
    @Test fun healthyCrossTagOfflineRetry()=runBlocking { healthyMovingSelection(deferred=true,alias=true) }
    @Test fun healthyCrossTagOfflineUnapprovedRetry()=runBlocking {
        healthyMovingSelection(deferred=true,unapproved=true,differentSigner=true)
    }
    @Test fun healthyCrossTagOfflinePendingUrl()=runBlocking {
        repo.seed(pin,"prior:signer"); repo.connected=false
        val wanted=pin.copy(versionKey="v2:plugin-1.1.apk",autoUpdate=true,trustedSignatureHex="other")
        repo.import(wanted)
        val current=reopen(); current.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        val url="${pin.repoUrl}/releases/download/v2/plugin-1.1.apk"
        val error=runCatching { current.importSourcesFromUrl(url) }.exceptionOrNull()
        check(current.downloads==listOf("plugin-1.1.apk"))
        check(error is SecurityException && current.sourceStates.value.keys==setOf(pin.id) &&
            localApk().readText()=="prior:signer") { "URL ignored healthy deferred sibling signer" }
        current.downloadedSigner="other"; check(current.importSourcesFromUrl(url)==1)
        check(current.saved().trustedSignatureHex==null && current.saved().id!=pin.id && current.saved().versionKey==wanted.versionKey)
        check(localApk().readText()=="prior:signer" && "plugin" !in current.loadedPackages)
    }
    @Test fun healthyMovingUniqueUpgradePreservesFile()=runBlocking { healthyMovingSelection(unique=true) }
    @Test fun healthyCrossTagCatalogExposesPendingSibling()=runBlocking {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val old=pin.copy(repoUrl=provider,autoUpdate=true)
        repo.seed(old,"prior:signer"); repo.connected=false
        repo.import(old.copy(versionKey="v2:plugin-1.1.apk"))
        val current=reopen(); current.reload(); current.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        val choices=current.catalogAssets().filter { it.repoUrl==provider }
        check(choices.singleOrNull()?.versionKey=="v2:plugin-1.1.apk") { "catalog hid pending sibling behind healthy APK" }
        check(current.catalogSource(choices.single())==null && localApk().readText()=="prior:signer") {
            "catalog treated the other downloaded APK as the pending sibling"
        }
    }

    private suspend fun frozenCrossTag(everything:Boolean, approved:Boolean, deferred:Boolean=false,
                                       rejectFirst:Boolean=false, differing:Boolean=false) {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val local=pin.copy(repoUrl=provider,trustedSignatureHex=if (approved) "signer" else null,
            autoUpdate=differing,prerelease=differing)
        val wanted=pin.copy(repoUrl=if (everything) provider.replace("brosssh","Brosssh") else provider,
            versionKey="v2:plugin-1.1.apk",trustedSignatureHex="other",autoUpdate=false,prerelease=false)
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(wanted)
        val settings=if (everything) {
            val backup=everythingBackup(Context,origin.prefs,PatchBundleRepository,PatchProfileRepository,
                PatchSelectionRepository,PatchOptionsRepository)
            json.decodeFromString<EverythingExportFile>(json.encodeToString(backup)).managerSettings.settings
        } else {
            val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
            json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        }
        repo.seed(local,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.connected=!deferred; repo.downloadedSigner=if (rejectFirst) "signer" else "other"
        repo.apply(settings)
        if (!deferred) {
            check(repo.requests==listOf("v2") && repo.downloads==listOf("plugin-1.1.apk")) {
                "frozen restore skipped the selected sibling"
            }
        } else check(repo.requests.isEmpty() && repo.downloads.isEmpty())
        val current=if (!deferred && !rejectFirst) repo else reopen().also {
            it.reload()
            val before=it.saved()
            check(before.copy(pendingRestore=null)==local && localApk().readText()=="prior:signer" &&
                it.managedSourceRoot.walk().count { file -> file.isFile }==1 && "plugin" !in repo.loadedPackages)
            check(before.pendingRestore?.requestedVersionKey==wanted.versionKey &&
                before.pendingRestore?.expectedSignatureHex=="other") { "lost frozen choice on restart" }
            it.assets=repo.assets.reversed(); it.updateCheck(); check(it.downloads.isEmpty())
            val item=it.catalogAssets().single { row -> row.repoUrl==provider }
            check(item.versionKey==wanted.versionKey && it.catalogSource(item)==null)
            it.requests.clear(); it.downloadedSigner="other"
            if (deferred) check(it.importSourcesFromUrl("$provider/releases/download/v2/plugin-1.1.apk")==1)
            else it.apply(settings)
            check(it.requests==listOf("v2") && it.downloads==listOf("plugin-1.1.apk"))
        }
        val restored=current.sourceStates.value.values.single { it.entry.versionKey==wanted.versionKey }.entry
        check(restored.id!=local.id && !restored.autoUpdate && !restored.latest && restored.trustedSignatureHex==null &&
            !restored.trustedAsHelperApp && restored.pendingRestore?.requestedVersionKey==null)
        val file=current.managedSourceRoot.resolve(restored.id).resolve("downloader.apk")
        val restarted=reopen(current); restarted.reload()
        for (instance in listOf(current,restarted)) {
            val states=instance.sourceStates.value
            check(states.keys==setOf(local.id,restored.id) && states.getValue(local.id).entry==local &&
                (states.getValue(local.id).state is State.Loaded)==approved) { "frozen sibling displaced local approval" }
            check(states.getValue(restored.id).entry==restored && states.getValue(restored.id).state is State.Untrusted &&
                file.readText()=="plugin:other" && localApk().readText()=="prior:signer" && "plugin" !in instance.loadedPackages)
            if (differing) check(states.getValue(local.id).entry.autoUpdate && states.getValue(local.id).entry.prerelease &&
                !states.getValue(restored.id).entry.autoUpdate && !states.getValue(restored.id).entry.latest &&
                !states.getValue(restored.id).entry.prerelease) { "split copied sibling settings across rows" }
        }
        restarted.assets=repo.assets; restarted.apply(settings)
        check(restarted.requests.isEmpty() && restarted.downloads.isEmpty() && localApk().readText()=="prior:signer" &&
            restarted.sourceStates.value.mapValues { it.value.entry }==mapOf(local.id to local,restored.id to restored))
    }
    @Test fun settingsFrozenOverUnapprovedSibling()=runBlocking { frozenCrossTag(false,false) }
    @Test fun everythingFrozenOverDifferentSigner()=runBlocking { frozenCrossTag(true,true) }
    @Test fun settingsFrozenSiblingRejectsLocalSigner()=runBlocking { frozenCrossTag(false,true,rejectFirst=true) }
    @Test fun everythingFrozenSiblingAfterRestart()=runBlocking { frozenCrossTag(true,false,deferred=true) }
    @Test fun settingsFrozenSiblingAfterRestart()=runBlocking { frozenCrossTag(false,true,deferred=true) }
    @Test fun frozenUniqueRenameCannotReplaceDifferentSigner()=runBlocking {
        repo.seed(pin,"prior:signer"); repo.assets=listOf("plugin-1.1.apk"); repo.downloadedSigner="other"
        repo.import(pin.copy(versionKey="v2:plugin-1.1.apk",trustedSignatureHex="other"))
        check(repo.saved()==pin && localApk().readText()=="prior:signer" && repo.downloads.isEmpty())
    }

    private suspend fun portablePendingSibling(everything:Boolean, signer:String, expected:String="other") {
        repo.rememberWithoutApks(pin); repo.connected=false
        val wanted=pin.copy(versionKey="v2:plugin-1.1.apk",trustedSignatureHex=expected,trustedAsHelperApp=true)
        repo.import(wanted)
        val original=repo.saved()
        check(original.trustedSignatureHex=="signer" && original.pendingRestore?.expectedSignatureHex==expected)
        val settings=if (everything) {
            val backup=everythingBackup(Context,repo.prefs,PatchBundleRepository,PatchProfileRepository,
                PatchSelectionRepository,PatchOptionsRepository)
            json.decodeFromString<EverythingExportFile>(json.encodeToString(backup)).managerSettings.settings
        } else {
            val backup=managerSettingsBackup(Context,repo.prefs,PatchBundleRepository)
            json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        }
        val destination=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        destination.connected=false; destination.apply(settings)
        val current=reopen(destination); current.reload()
        val before=current.saved()
        check(before.versionKey==wanted.versionKey && before.trustedSignatureHex==null && !before.trustedAsHelperApp)
        current.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        current.downloadedPackage="helper"; current.downloadedSigner=signer
        val result=runCatching { current.repair(before.id) }
        check(current.downloads==listOf("plugin-1.1.apk") && current.loadedPackages.isEmpty())
        if (signer==expected) {
            check(result.isSuccess) { "re-export rejected the pending sibling signer" }
            val restarted=reopen(current); restarted.reload()
            val state=restarted.sourceStates.value.getValue(before.id).state
            check(state is State.Untrusted && state.helperApp && state.signature==expected && restarted.loadedPackages.isEmpty())
            check(restarted.saved().trustedSignatureHex==null && !restarted.saved().trustedAsHelperApp)
        } else {
            check(result.exceptionOrNull() is SecurityException && current.saved()==before &&
                current.managedSourceRoot.walk().none { it.isFile }) { "re-export accepted the displaced local signer" }
        }
        check(before.pendingRestore?.expectedSignatureHex==expected && before.pendingRestore.expectHelper)
        check(repo.saved()==original)
    }
    @Test fun healthyDeferredSelectionSurvivesEverythingReExport()=runBlocking {
        repo.seed(pin,"prior:signer"); repo.connected=false
        val wanted=pin.copy(autoUpdate=true,versionKey="v2:plugin-1.1.apk",trustedSignatureHex="other")
        repo.import(wanted)
        val backup=everythingBackup(Context,repo.prefs,PatchBundleRepository,PatchProfileRepository,
            PatchSelectionRepository,PatchOptionsRepository)
        val settings=json.decodeFromString<EverythingExportFile>(json.encodeToString(backup)).managerSettings.settings
        val current=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        current.assets=listOf("plugin-1.0.apk","plugin-1.1.apk"); current.downloadedSigner="other"
        current.apply(settings)
        check(current.downloads==listOf("plugin-1.1.apk") && current.saved().versionKey==wanted.versionKey) {
            "re-export forgot the deferred healthy selection"
        }
        check(current.saved().trustedSignatureHex==null && current.loadedPackages.isEmpty() &&
            current.sourceStates.value.values.single().state is State.Untrusted)
        check(localApk().readText()=="prior:signer")
    }
    @Test fun settingsReExportAcceptsPendingSigner()=runBlocking { portablePendingSibling(false,"other") }
    @Test fun everythingReExportAcceptsPendingSigner()=runBlocking { portablePendingSibling(true,"other") }
    @Test fun settingsReExportRejectsDisplacedSigner()=runBlocking { portablePendingSibling(false,"signer") }
    @Test fun everythingReExportRejectsDisplacedSigner()=runBlocking { portablePendingSibling(true,"signer") }
    @Test fun settingsReExportSharedSignerIsUnapproved()=runBlocking { portablePendingSibling(false,"signer","signer") }
    @Test fun everythingReExportSharedSignerIsUnapproved()=runBlocking { portablePendingSibling(true,"signer","signer") }

    private suspend fun privateMetadata(status:HttpStatusCode) {
        repo.prefs.gitHubPat.value="synthetic"
        repo.privateResponse=Reply(status, "fixture-private")
        Log.leaked=false
        val error=runCatching { repo.getLatestRepositoryRelease(pin.repoUrl).getOrThrow() }.exceptionOrNull()
        check(repo.privateRequests==1 && error!=null)
        check(!Log.leaked && generateSequence<Throwable>(error) { it.cause }.none {
            "fixture-private" in it.message.orEmpty()
        }) { "private metadata reached diagnostics" }
        if (status==HttpStatusCode.Forbidden) check(error is APIError && error.code.value==403)
        else check(error is APIFailure)
    }
    @Test fun privateMetadataDenialIsRedacted()=runBlocking { privateMetadata(HttpStatusCode.Forbidden) }
    @Test fun privateMetadataDecodeFailureIsRedacted()=runBlocking { privateMetadata(HttpStatusCode.OK) }
    @Test fun helperBackupCannotReplaceApprovedPluginWithOrdinaryCode()=runBlocking {
        val original=pin.copy(versionKey="v0:plugin-0.9.apk")
        repo.seed(original,"prior:signer")
        repo.import(pin.copy(trustedAsHelperApp=true))
        check(localApk().readText()=="prior:signer" && "plugin" !in repo.loadedPackages) { "executed non-helper replacement" }
        check(repo.saved()==original && repo.sourceStates.value.getValue(pin.id).state is State.Loaded)
    }
    private suspend fun restoreHelperOverPlugin(deferred:Boolean, declared:Boolean=true, automatic:Boolean=false) {
        val original=pin.copy(versionKey="v0:plugin-0.9.apk")
        if (automatic) repo.rememberWithoutApks(original) else repo.seed(original,if (deferred) "" else "prior:signer")
        fun configure(target:Repository) {
            target.downloadedPackage="helper"
            target.installedHelperSignatures=mapOf("helper" to "signer")
        }
        configure(repo); repo.connected=!deferred
        repo.import(pin.copy(trustedAsHelperApp=declared,autoUpdate=automatic))
        val current=if (!deferred) repo else reopen().also {
            configure(it)
            if (automatic) it.updateCheck() else { it.reload(); it.repair(it.saved().id) }
        }
        check(current.downloads==listOf("plugin-1.0.apk"))
        val restarted=reopen(current); configure(restarted); restarted.reload()
        for (instance in listOf(current,restarted)) {
            val entry=instance.saved()
            val state=instance.sourceStates.value.getValue(entry.id).state
            check(state is State.Untrusted && state.helperApp && !entry.trustedAsHelperApp &&
                entry.trustedSignatureHex==null && instance.availableHelpers.isEmpty()) { "ordinary approval promoted a helper" }
            check("helper" !in instance.loadedPackages)
        }
    }
    @Test fun restoredHelperNeedsLocalApproval()=runBlocking { restoreHelperOverPlugin(false) }
    @Test fun undeclaredHelperNeedsLocalApproval()=runBlocking { restoreHelperOverPlugin(false,declared=false) }
    @Test fun repairedHelperNeedsLocalApproval()=runBlocking { restoreHelperOverPlugin(true) }
    @Test fun automaticHelperRepairNeedsLocalApproval()=runBlocking { restoreHelperOverPlugin(true,automatic=true) }
    @Test fun existingApprovedHelperStillMigrates()=runBlocking {
        repo.seed(pin,"helper:signer"); repo.installedHelperSignatures=mapOf("helper" to "signer")
        repo.reload()
        check(repo.saved()==pin.copy(trustedAsHelperApp=true) && repo.availableHelpers.single().packageName=="helper")
        check(repo.sourceStates.value.getValue(pin.id).state is State.HelperApp)
    }
    private suspend fun restoreDifferentFrozenAsset(alias:Boolean, tag:String="v1") {
        repo.seed(pin,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        val url=if (alias) pin.repoUrl.replace("example","Example") else pin.repoUrl
        val other=pin.copy(repoUrl=url,versionKey="$tag:plugin-1.1.apk")
        repo.import(other)
        val saved=repo.saved()
        check(localApk().readText()=="prior:signer" && "plugin" !in repo.loadedPackages) { "backup displaced approved sibling" }
        check(saved.id!=pin.id && saved.versionKey==other.versionKey && saved.trustedSignatureHex==null)
        check(repo.sourceStates.value.getValue(saved.id).state is State.Untrusted)
        repo.import(other)
        check(repo.saved()==saved && repo.downloads==listOf("plugin-1.1.apk"))
    }
    @Test fun frozenBackupCannotClaimApprovedSibling()=runBlocking { restoreDifferentFrozenAsset(false) }
    @Test fun aliasBackupCannotClaimApprovedSibling()=runBlocking { restoreDifferentFrozenAsset(true) }
    private suspend fun damagedFrozenSibling(corrupt:Boolean, offline:Boolean) {
        if (corrupt) repo.seed(pin, "") else repo.rememberWithoutApks(pin)
        val other=pin.copy(versionKey="v2:plugin-1.1.apk",trustedSignatureHex=null)
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.connected=!offline
        repo.import(other)
        val current=if (offline) reopen().also {
            it.assets=repo.assets; it.reload(); it.repair(it.saved().id)
        } else repo
        val saved=current.saved()
        check(current.downloads==listOf("plugin-1.1.apk") && saved.versionKey==other.versionKey)
        check(saved.trustedSignatureHex==null && saved.id!=pin.id && current.loadedPackages.isEmpty() &&
            current.sourceStates.value.getValue(saved.id).state is State.Untrusted) { "damaged source transferred approval" }
        check(!localApk().exists() || localApk().readText().isEmpty())
    }
    @Test fun missingFrozenSiblingGetsNoApproval()=runBlocking { damagedFrozenSibling(false,false) }
    @Test fun corruptFrozenSiblingGetsNoApproval()=runBlocking { damagedFrozenSibling(true,false) }
    @Test fun missingFrozenSiblingRepairAfterRestart()=runBlocking { damagedFrozenSibling(false,true) }
    @Test fun corruptFrozenSiblingRepairAfterRestart()=runBlocking { damagedFrozenSibling(true,true) }
    @Test fun withdrawnCatalogChoiceDoesNotSelectItsSibling()=runBlocking {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        repo.seed(pin.copy(repoUrl=provider,versionKey="v2:plugin-1.0.apk")); repo.reload()
        repo.assets=listOf("plugin-1.0.apk")
        val previous=repo.catalogAssets().single { it.repoUrl==provider }
        check(repo.catalogSource(previous)!=null)
        repo.assets=listOf("plugin-1.1.apk")
        val replacement=repo.catalogAssets().single { it.repoUrl==provider }
        check(repo.catalogSource(replacement)==null)
        check(previous.id!=replacement.id) { "sibling inherited catalog selection" }
    }
    @Test fun crossTagBackupCannotClaimApprovedSibling()=runBlocking { restoreDifferentFrozenAsset(false,"v2") }
    @Test fun healthyMovingBackupSelectsRequestedSibling()=runBlocking {
        val first=pin.copy(autoUpdate=true,versionKey="v2:plugin-1.0.apk")
        repo.seed(first,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        val other=first.copy(versionKey="v2:plugin-1.1.apk")
        repo.import(other)
        check(repo.saved().versionKey==other.versionKey && repo.downloads==listOf("plugin-1.1.apk")) { "kept wrong moving key" }
        check(repo.saved().trustedSignatureHex==null && repo.saved().id!=first.id && localApk().readText()=="prior:signer")
        check("plugin" !in repo.loadedPackages)
    }
    @Test fun offlineRestoreMatchesFilenameAfterTagAdvance()=runBlocking {
        val advanced=pin.copy(versionKey="v2:plugin-1.0.apk")
        val other=pin.copy(id="sibling",versionKey="v1:plugin-1.1.apk",trustedSignatureHex=null)
        repo.seed(advanced,"prior:signer")
        repo.rememberWithoutApks(advanced,other)
        repo.managedSourceRoot.resolve(other.id).resolve("downloader.apk").apply { parentFile.mkdirs(); writeText("other:signer") }
        repo.connected=false
        for (entries in listOf(listOf(pin,other),listOf(other,pin))) {
            repo.import(*entries.toTypedArray())
            check(repo.sourceStates.value.mapValues { it.value.entry }==mapOf(pin.id to advanced,other.id to other)) {
                "lost advanced sibling offline"
            }
            check(repo.sourceStates.value.getValue(pin.id).state is State.Loaded && repo.requests.isEmpty())
        }
    }
    @Test fun sameSelectorBackupKeepsBothLocalIdentities()=runBlocking {
        val second=pin.copy(id="other",versionKey="v1:plugin-1.1.apk",trustedSignatureHex=null)
        repo.seed(pin,"prior:signer")
        repo.rememberWithoutApks(pin,second)
        repo.managedSourceRoot.resolve(second.id).resolve("downloader.apk").apply { parentFile.mkdirs(); writeText("other:signer") }
        repo.import(second,pin)
        check(repo.sourceStates.value.keys==setOf(pin.id,second.id) && repo.requests.isEmpty()) { "backup lost sibling identities" }
        check(repo.sourceStates.value.getValue(pin.id).entry==pin && repo.sourceStates.value.getValue(second.id).entry==second)
    }
    @Test fun damagedApprovedPluginStillChecksHelperBackup()=runBlocking {
        repo.seed(pin.copy(versionKey="v0:plugin-0.9.apk"),"")
        repo.connected=false; repo.import(pin.copy(trustedAsHelperApp=true))
        repo.connected=true; repo.reload()
        runCatching { repo.repair(pin.id) }
        check(localApk().readText().isEmpty() && "plugin" !in repo.loadedPackages) { "damaged repair forgot helper contract" }
    }
    @Test fun pendingHelperCannotBeLostAgainstApprovedMissingPlugin()=runBlocking {
        repo.rememberWithoutApks(pin.copy(versionKey="v0:plugin-0.9.apk"))
        repo.connected=false
        repo.import(pin.copy(trustedSignatureHex=null,pendingRestore=PendingDownloaderRestore("signer",true)))
        repo.connected=true; repo.reload()
        runCatching { repo.repair(pin.id) }
        check(!localApk().exists() && repo.loadedPackages.isEmpty()) { "repair forgot helper contract" }
        check(repo.saved().trustedSignatureHex=="signer" && !repo.saved().trustedAsHelperApp)
    }
    private suspend fun distinctExplicitAsset(alias:Boolean) {
        repo.seed(pin,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        val url=if (alias) pin.repoUrl.replace("example","Example") else pin.repoUrl
        val exact="$url/releases/download/v1/plugin-1.1.apk"
        check(repo.importSourcesFromUrl(exact)==1)
        check(localApk().readText()=="prior:signer" && repo.sourceStates.value.getValue(pin.id).entry==pin) {
            "explicit asset displaced frozen sibling"
        }
        val other=repo.sourceStates.value.values.single { it.entry.id!=pin.id }
        check(other.entry.versionKey=="v1:plugin-1.1.apk" && other.state is State.Untrusted)
        check(other.entry.trustedSignatureHex==null && "plugin" !in repo.loadedPackages)
        repo.assets=repo.assets.reversed()
        repo.importSourcesFromUrl(exact)
        check(repo.sourceStates.value.keys==setOf(pin.id,other.entry.id) && localApk().readText()=="prior:signer")
        repo.importSourcesFromUrl("${pin.repoUrl}/releases/download/v1/plugin-1.0.apk")
        check(repo.sourceStates.value.getValue(pin.id).entry==pin && repo.sourceStates.value.getValue(other.entry.id).entry==other.entry)
    }
    @Test fun aliasAssetCannotClaimFrozenSibling()=runBlocking { distinctExplicitAsset(true) }
    @Test fun sameRepoAssetCannotClaimFrozenSibling()=runBlocking { distinctExplicitAsset(false) }
    @Test fun explicitAliasAssetImportsOnlyRequestedFile()=runBlocking {
        repo.seed(pin, "prior:signer")
        repo.assets=listOf("plugin-1.0.apk", "plugin-1.1.apk")
        val alias=pin.repoUrl.replace("example", "Example")
        val count=repo.importSourcesFromUrl("$alias/releases/download/v2/plugin%2D1.0.apk")
        check(count==1 && repo.downloads==listOf("plugin-1.0.apk")) { "imported a sibling APK" }
        check(repo.saved().id==pin.id && repo.saved().versionKey=="v2:plugin-1.0.apk")
    }
    @Test fun missingExplicitAssetNeverFallsBackToSelector()=runBlocking {
        repo.seed(pin, "prior:signer")
        val result=runCatching { repo.importSourcesFromUrl("${pin.repoUrl}/releases/download/v2/plugin-1.1.apk") }
        check(result.isFailure && repo.downloads.isEmpty() && repo.saved()==pin) { "replaced missing explicit asset" }
    }
    @Test fun ambiguousRepositoryImportCannotOverwriteTrustedEntry()=runBlocking {
        repo.seed(pin, "prior:signer")
        repo.assets=listOf("plugin-1.0.apk", "plugin-1.1.apk")
        val result=runCatching { repo.importSourcesFromUrl(pin.repoUrl.replace("example", "Example")) }
        check(result.isFailure && repo.downloads.isEmpty() && repo.saved()==pin) { "guessed ambiguous repository asset" }
    }
    @Test fun failedPinWriteDoesNotBlockSiblingsOrRemainingSections()=runBlocking {
        val local=pin.copy(repoUrl=pin.repoUrl)
        val wanted=pin.copy(repoUrl=pin.repoUrl, versionKey="v2:plugin-1.1.apk", trustedSignatureHex="other")
        repo.seed(local,"prior:signer")
        repo.assets=listOf("plugin-1.1.apk", "other-1.0.apk")
        repo.downloadedSigner="signer"
        repo.prefs.downloaderPluginSourcesJson.failWrite=true
        repo.import(wanted, pin.copy(id="other",assetSelector="other",versionKey="v1:other-1.0.apk"))
        check(repo.prefs.downloaderPluginSourcesJson.rejectedWrites==1) { "pending choice clear did not hit failed write" }
        val savedLocal=repo.sourceStates.value.getValue(local.id).entry
        check(savedLocal.pendingRestore?.requestedVersionKey==wanted.versionKey &&
            localApk().readText()=="prior:signer") { "failed write lost the pending choice" }
        check(repo.sourceStates.value.getValue("other").state is State.Untrusted) { "sibling not restored" }
        check(repo.finalized==1 && repo.continued==1) { "skipped later sections" }
    }
    @Test fun unapprovedBackupCannotSuppressStandaloneHelperApproval()=runBlocking {
        repo.installedHelperSignatures=mapOf("helper" to "local")
        repo.prefs.trustedApkDownloadHelpersJson.update(json.encodeToString(repo.installedHelperSignatures))
        repo.reload()
        check(repo.availableHelpers.single().packageName=="helper")
        repo.downloadedPackage="helper"
        repo.import(pin.copy(trustedAsHelperApp=true))
        check(repo.saved().trustedSignatureHex==null && repo.sourceStates.value.getValue(pin.id).state is State.Untrusted)
        check(repo.availableHelpers.size==1) { "local helper hidden by unapproved archive" }
        repo.installedHelperSignatures=mapOf("helper" to "changed")
        repo.reload()
        check(repo.availableHelpers.isEmpty()) { "approved a changed installed signer" }
    }
    @Test fun offlineCorruptApkKeepsImportedRepairPin()=runBlocking {
        repo.seed(pin.copy(versionKey="v2:plugin-1.0.apk"), "")
        repo.connected=false
        repo.import(pin)
        check(repo.requests.isEmpty() && repo.sourceStates.value.getValue(pin.id).state is State.Failed)
        repo.connected=true
        repo.repair(pin.id)
        check(repo.requests==listOf("v1") && repo.saved()==pin) { "repaired corrupt APK at obsolete local tag" }
        check(repo.sourceStates.value.getValue(pin.id).state is State.Loaded)
    }
    @Test fun aliasImportPublishesSuccessfulSiblingOnCancellation()=runBlocking {
        repo.seed(pin, "prior:signer"); repo.reload()
        repo.assets=listOf("plugin-1.0.apk", "other-1.0.apk"); repo.cancelAt=2
        val error=runCatching { repo.importSourcesFromUrl(pin.repoUrl.replace("example", "Example")) }.exceptionOrNull()
        check(error is CancellationException && repo.downloads==repo.assets)
        val saved=repo.saved()
        check(saved.id==pin.id && saved.versionKey=="v2:plugin-1.0.apk") { "successful sibling missing metadata" }
        val state=repo.sourceStates.value.getValue(pin.id)
        check(state.entry==saved && state.state is State.Loaded && state.name=="plugin")
    }
    @Test fun aliasImportRollsBackFailedMetadataWrite()=runBlocking {
        repo.seed(pin, "prior:signer"); repo.reload()
        repo.prefs.downloaderPluginSourcesJson.failWrite=true
        val error=runCatching { repo.importSourcesFromUrl(pin.repoUrl.replace("example", "Example")) }.exceptionOrNull()
        check(error is IOException && repo.downloads.size==1 && repo.saved()==pin)
        check(repo.managedSourceRoot.resolve(pin.id).resolve("downloader.apk").readText()=="prior:signer") {
            "failed write replaced working APK"
        }
    }
    @Test fun meteredHistoryPaginationStopsBeforeSecondSend()=runBlocking {
        repo.metadataPage=true; repo.afterLookup={ repo.unmetered=false }
        repo.import(pin.copy(autoUpdate=true))
        check(repo.requests==listOf("channel:false") && repo.downloads.isEmpty()) { "metadata page on cellular" }
    }
    @Test fun meteredTagRetryStopsBeforeSecondSend()=runBlocking {
        repo.metadataRetry=true; repo.afterLookup={ repo.unmetered=false }
        repo.import(pin)
        check(repo.requests==listOf("v1") && repo.downloads.isEmpty()) { "metadata retry on cellular" }
    }
    @Test fun allowedTagRetryAndPageReachTransport()=runBlocking {
        repo.metadataRetry=true; repo.import(pin)
        check(repo.requests==listOf("v1", "v1") && repo.downloads.size==1)
        repo.requests.clear(); repo.metadataRetry=false; repo.metadataPage=true
        repo.import(pin.copy(id="other", repoUrl=pin.repoUrl+"2", autoUpdate=true))
        check(repo.requests==listOf("channel:false", "channel:false") && repo.downloads.size==2)
    }
    @Test fun legacyLocalAndBackupKeepTheSameApkOffline()=runBlocking {
        val legacy=pin.copy(repoUrl="https://github.com/Jman-Github/Universal-ReVanced-Manager")
        repo.seed(legacy)
        repo.connected=false
        repo.import(legacy)
        check(repo.saved()==legacy.copy(repoUrl=migrateManagerRepositoryUrl(legacy.repoUrl))) { "lost legacy local identity" }
        check(repo.sourceStates.value.getValue(pin.id).state is State.Loaded && repo.requests.isEmpty())
    }
    @Test fun meteredAfterLookupSkipsPayload()=runBlocking {
        repo.afterLookup={ repo.unmetered=false }
        repo.import(pin)
        check(repo.requests==listOf("v1") && repo.downloads.isEmpty()) { "payload started on cellular" }
        check(repo.sourceStates.value.getValue(pin.id).state==State.Missing)
    }
    @Test fun meteredRetryDoesNotSendOrInstall()=runBlocking {
        repo.retryMetered=true
        repo.import(pin)
        check(repo.downloads.size==1 && repo.sourceStates.value.getValue(pin.id).state==State.Missing) {
            "resumed on cellular"
        }
    }
    @Test fun meteredAfterFirstApkStopsSiblings()=runBlocking {
        repo.afterDownload={ repo.unmetered=false }
        repo.assets=listOf("plugin-1.0.apk", "other-1.0.apk")
        repo.import(pin,pin.copy(id="other",assetSelector="other",versionKey="v2:other-1.0.apk"))
        check(repo.requests==listOf("v1") && repo.downloads==listOf("plugin-1.0.apk")) { "started next source on cellular" }
        check(repo.sourceStates.value.getValue(pin.id).state is State.Untrusted)
    }
    @Test fun catalogRepairPreservesMissingPin()=runBlocking {
        repo.connected=false
        repo.rememberWithoutApks(pin)
        repo.import(pin)
        repo.connected=true
        repo.assets=listOf("plugin-1.1.apk", "plugin-1.0.apk")
        repo.repair(pin.id)
        check(repo.requests==listOf("v1") && repo.downloads==listOf("plugin-1.0.apk") && repo.saved()==pin) {
            "catalog repair advanced the pin"
        }
        check(repo.sourceStates.value.getValue(pin.id).state is State.Loaded)
    }
    private fun localApk()=repo.managedSourceRoot.resolve(pin.id).resolve("downloader.apk")
    @Test fun latestAssetAliasCannotReplaceFrozenSibling()=runBlocking {
        repo.seed(pin,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk", "other-1.0.apk")
        val alias=pin.repoUrl.replace("example", "Example")
        val count=repo.importSourcesFromUrl("$alias/releases/latest/download/other%2D1.0.apk")
        check(count==1 && repo.downloads==listOf("other-1.0.apk")) { "latest URL imported a sibling" }
        check(repo.requests==listOf("latest") && localApk().readText()=="prior:signer")
        check(repo.sourceStates.value.getValue(pin.id).entry==pin)
    }
    @Test fun missingLatestFilenameCannotImportTheRepository()=runBlocking {
        repo.seed(pin,"prior:signer")
        for (url in listOf("${pin.repoUrl}/releases/latest/download/absent.apk",
                "${pin.repoUrl}/releases/latest/download", "${pin.repoUrl}/releases/assets/123",
                "https://api.github.com/repos/example/downloaders/releases/assets/123")) {
            check(runCatching { repo.importSourcesFromUrl(url) }.isFailure &&
                repo.downloads.isEmpty() && repo.saved()==pin && localApk().readText()=="prior:signer") {
                "unsupported asset URL replaced an APK"
            }
        }
    }
    @Test fun reconnectRespectsBackupAssetOnCorruptAutomaticSource()=runBlocking {
        val wanted=pin.copy(autoUpdate=true,versionKey="v2:plugin-1.0.apk")
        repo.seed(wanted.copy(versionKey="v2:plugin-1.1.apk"), "")
        repo.connected=false; repo.import(wanted)
        repo.assets=listOf("plugin-1.1.apk","plugin-1.0.apk")
        repo.connected=true; repo.updateCheck()
        check(repo.downloads==listOf("plugin-1.0.apk") && repo.saved().versionKey==wanted.versionKey) { "lost automatic repair choice" }
        check(repo.saved().id!=wanted.id && repo.saved().trustedSignatureHex==null && repo.loadedPackages.isEmpty() &&
            repo.sourceStates.value.values.single().state is State.Untrusted) { "automatic repair approved a different filename on the same tag" }
    }
    private suspend fun movingRepair(corrupt:Boolean, deferred:Boolean, latest:Boolean=false,
                                     sameTag:Boolean=false, unique:Boolean=false) {
        val original=pin.copy(autoUpdate=!latest,latest=latest,versionKey=if (sameTag) "v2:plugin-1.0.apk" else pin.versionKey)
        val wanted=original.copy(versionKey="v2:plugin-1.1.apk")
        if (corrupt) repo.seed(original, "") else repo.rememberWithoutApks(original)
        repo.assets=if (unique) listOf("plugin-1.1.apk") else listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.connected=!deferred
        repo.import(wanted)
        val current=if (!deferred) repo else reopen().also {
            check(repo.requests.isEmpty() && repo.saved().versionKey==wanted.versionKey)
            it.assets=repo.assets.reversed()
            if (latest) { it.reload(); it.repair(it.saved().id) } else it.updateCheck()
        }
        val saved=current.saved()
        check(current.downloads==listOf("plugin-1.1.apk") && saved.versionKey==wanted.versionKey)
        val restarted=reopen(current); restarted.reload()
        val state=restarted.sourceStates.value.getValue(saved.id).state
        if (unique && !sameTag) {
            check(saved==wanted && state is State.Loaded) { "unique ordinary upgrade lost approval" }
        } else {
            check(saved.id!=original.id && saved.trustedSignatureHex==null && state is State.Untrusted &&
                current.loadedPackages.isEmpty() && restarted.loadedPackages.isEmpty()) { "moving restore ran an unapproved sibling" }
            check(!localApk().exists() || localApk().readText().isEmpty())
        }
    }
    @Test fun missingMovingSiblingGetsNoApproval()=runBlocking { movingRepair(false,false) }
    @Test fun corruptMovingSiblingGetsNoApproval()=runBlocking { movingRepair(true,false) }
    @Test fun missingMovingSiblingAfterRestart()=runBlocking { movingRepair(false,true) }
    @Test fun corruptMovingSiblingAfterRestart()=runBlocking { movingRepair(true,true) }
    @Test fun latestSiblingCatalogRepairAfterRestart()=runBlocking { movingRepair(true,true,latest=true) }
    @Test fun withdrawnSameTagFileIsNotARename()=runBlocking { movingRepair(false,true,sameTag=true,unique=true) }
    @Test fun uniqueMovingRenameKeepsApproval()=runBlocking { movingRepair(true,true,unique=true) }
    private suspend fun resumeFresh(block:String) {
        repo.connected=block!="offline"; repo.unmetered=block!="metered"
        if (block=="failed") repo.afterDownload={ error("unavailable") }
        repo.import(pin.copy(autoUpdate=true))
        check(repo.saved().trustedSignatureHex==null && !localApk().exists())
        val reopened=Repository(repo.managedSourceRoot)
        reopened.prefs.downloaderPluginSourcesJson.value=repo.prefs.downloaderPluginSourcesJson.value
        reopened.updateCheck()
        check(reopened.downloads==listOf("plugin-1.0.apk") && localApk().isFile) { "skipped pending restore: $block" }
        check(reopened.saved().trustedSignatureHex==null && reopened.loadedPackages.isEmpty())
        check(reopened.sourceStates.value.getValue(pin.id).state is State.Untrusted)
        reopened.updateCheck()
        check(reopened.downloads.size==1 && reopened.loadedPackages.isEmpty())
    }
    @Test fun resumeFreshOffline()=runBlocking { resumeFresh("offline") }
    @Test fun resumeFreshMetered()=runBlocking { resumeFresh("metered") }
    @Test fun resumeFreshFailedDownload()=runBlocking { resumeFresh("failed") }
    @Test fun deferredRestoreChecksBackupSignerWithoutApprovingIt()=runBlocking {
        repo.connected=false; repo.import(pin.copy(autoUpdate=true,trustedSignatureHex="other"))
        repo.connected=true; repo.updateCheck()
        check(repo.downloads.size==1 && !localApk().exists() && repo.loadedPackages.isEmpty()) { "missing deferred signer check" }
        check(repo.saved().trustedSignatureHex==null)
    }
    private fun reopen(from:Repository=repo)=Repository(from.managedSourceRoot).also {
        it.prefs.downloaderPluginSourcesJson.value=from.prefs.downloaderPluginSourcesJson.value
    }
    private suspend fun rejectFrozenReplacement(helper:Boolean, online:Boolean) {
        repo.connected=online
        repo.import(pin.copy(trustedAsHelperApp=helper, trustedSignatureHex=if (helper) "signer" else "other"))
        check(!localApk().exists() && repo.downloads.size==if (online) 1 else 0)
        val reopened=reopen()
        reopened.reload(); reopened.updateCheck()
        check(reopened.downloads.isEmpty()) { "automatic download of a frozen source" }
        val error=runCatching { reopened.repair(pin.id) }.exceptionOrNull()
        check(error is SecurityException && !localApk().exists()) { "catalog bypassed backup verification" }
        check(reopened.downloads==listOf("plugin-1.0.apk") && reopened.saved().trustedSignatureHex==null)
        check(!reopened.saved().trustedAsHelperApp && reopened.loadedPackages.isEmpty())
        if (helper) {
            reopened.downloadedPackage="helper"
            reopened.repair(pin.id)
            check(reopened.sourceStates.value.getValue(pin.id).state is State.Untrusted)
            check(reopened.saved().trustedSignatureHex==null && reopened.loadedPackages.isEmpty())
        }
    }
    @Test fun frozenRepairChecksSignerAfterRestart()=runBlocking { rejectFrozenReplacement(false,false) }
    @Test fun frozenRepairChecksHelperAfterRestart()=runBlocking { rejectFrozenReplacement(true,false) }
    @Test fun frozenRepairCannotBypassRejectedSigner()=runBlocking { rejectFrozenReplacement(false,true) }
    private suspend fun pendingSiblingUrl(corrupt:Boolean, badSigner:Boolean=false, badHelper:Boolean=false,
                                          backupSigner:String="signer") {
        if (corrupt) repo.seed(pin,"") else repo.rememberWithoutApks(pin)
        val wanted=pin.copy(versionKey="v2:plugin-1.1.apk",trustedAsHelperApp=true,prerelease=true,trustedSignatureHex=backupSigner)
        repo.connected=false; repo.import(wanted)
        val current=reopen(); current.reload()
        val before=current.saved()
        check(before.pendingRestore?.approvedFilename=="plugin-1.0.apk" && before.pendingRestore.expectHelper)
        val url="${pin.repoUrl}/releases/download/v2/plugin-1.1.apk"
        current.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        current.downloadedPackage=if (badHelper) "plugin" else "helper"
        current.downloadedSigner=if (!badSigner) backupSigner else if (backupSigner=="signer") "other" else "signer"
        val result=runCatching { current.importSourcesFromUrl(url) }
        check(current.downloads==listOf("plugin-1.1.apk") && current.loadedPackages.isEmpty())
        if (badSigner || badHelper) {
            check(result.exceptionOrNull() is SecurityException && current.saved()==before &&
                current.managedSourceRoot.walk().count { it.isFile }==if (corrupt) 1 else 0) { "pending sibling URL bypassed verification" }
            check(!localApk().exists() || localApk().readText().isEmpty())
        } else {
            check(result.getOrThrow()==1 && current.sourceStates.value.size==1) { "pending sibling URL duplicated the source" }
            val saved=current.saved()
            check(saved.id!=pin.id && saved.versionKey==wanted.versionKey && !saved.autoUpdate && saved.prerelease &&
                !saved.trustedAsHelperApp && saved.trustedSignatureHex==null && saved.pendingRestore?.expectHelper==true)
            val restarted=reopen(current); restarted.reload()
            check(restarted.sourceStates.value.getValue(saved.id).state is State.Untrusted && restarted.loadedPackages.isEmpty())
            restarted.assets=current.assets.reversed(); restarted.downloadedSigner=backupSigner
            check(runCatching { restarted.importSourcesFromUrl(url) }.exceptionOrNull() is SecurityException)
            check(restarted.saved()==saved && restarted.managedSourceRoot.resolve(saved.id).resolve("downloader.apk").readText()=="helper:$backupSigner")
        }
    }
    @Test fun pendingSiblingUrlRejectsWrongSigner()=runBlocking { pendingSiblingUrl(false,badSigner=true) }
    @Test fun pendingSiblingUrlRejectsNonHelper()=runBlocking { pendingSiblingUrl(true,badHelper=true) }
    @Test fun pendingSiblingUrlKeepsOneUnapprovedSource()=runBlocking { pendingSiblingUrl(false) }
    @Test fun pendingSiblingUrlRejectsPreviousSigner()=runBlocking { pendingSiblingUrl(false,badSigner=true,backupSigner="other") }
    @Test fun pendingSiblingUrlChecksItsOwnSigner()=runBlocking { pendingSiblingUrl(true,backupSigner="other") }
    @Test fun movingSiblingRejectsPreviousSigner()=runBlocking {
        repo.rememberWithoutApks(pin)
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.import(pin.copy(versionKey="v2:plugin-1.1.apk",autoUpdate=true,trustedSignatureHex="other"))
        check(repo.downloads==listOf("plugin-1.1.apk") && repo.loadedPackages.isEmpty())
        check(repo.sourceStates.value.values.single().state is State.Missing && repo.managedSourceRoot.walk().none { it.isFile }) {
            "previous signer replaced the sibling's expected signer"
        }
    }
    private suspend fun reimportPending(helper:Boolean, online:Boolean, automatic:Boolean=false) {
        repo.connected=online
        repo.import(pin.copy(autoUpdate=automatic, trustedAsHelperApp=helper,
            trustedSignatureHex=if (helper) "signer" else "other"))
        check(!localApk().exists() && repo.downloads.size==if (online) 1 else 0)
        val reopened=reopen()
        val before=reopened.saved()
        check(before.pendingRestore!=null && before.trustedSignatureHex==null)
        val url="${pin.repoUrl}/releases/download/v1/plugin-1.0.apk"
        val error=runCatching { reopened.importSourcesFromUrl(url) }.exceptionOrNull()
        check(reopened.downloads==listOf("plugin-1.0.apk"))
        check(error is SecurityException && !localApk().exists() && reopened.saved()==before) {
            "URL reimport bypassed backup verification"
        }
        check(reopened.loadedPackages.isEmpty())
    }
    @Test fun urlReimportChecksPendingSigner()=runBlocking { reimportPending(false,false) }
    @Test fun urlReimportChecksPendingHelper()=runBlocking { reimportPending(true,false) }
    @Test fun urlReimportAfterRejectedSigner()=runBlocking { reimportPending(false,true) }
    @Test fun urlReimportChecksDeferredAutomaticSigner()=runBlocking { reimportPending(false,false,true) }
    @Test fun urlReimportChecksHelperEvenWithoutBackupSigner()=runBlocking {
        repo.connected=false
        repo.import(pin.copy(trustedAsHelperApp=true, trustedSignatureHex=null))
        val reopened=reopen()
        val before=reopened.saved()
        check(before.pendingRestore?.expectHelper==true && before.trustedSignatureHex==null)
        val url="${pin.repoUrl}/releases/download/v1/plugin-1.0.apk"
        val error=runCatching { reopened.importSourcesFromUrl(url) }.exceptionOrNull()
        check(reopened.downloads==listOf("plugin-1.0.apk"))
        check(error is SecurityException && !localApk().exists() && reopened.saved()==before) {
            "missing helper contract accepted without backup signer"
        }
    }
    @Test fun validUrlReimportDoesNotApproveOrForgetFrozenHelper()=runBlocking {
        repo.connected=false
        repo.import(pin.copy(trustedAsHelperApp=true))
        val reopened=reopen()
        reopened.downloadedPackage="helper"
        val url="${pin.repoUrl}/releases/download/v1/plugin-1.0.apk"
        check(reopened.importSourcesFromUrl(url)==1 && localApk().readText()=="helper:signer")
        check(reopened.saved().trustedSignatureHex==null && !reopened.saved().trustedAsHelperApp)
        check(reopened.sourceStates.value.getValue(pin.id).state is State.Untrusted && reopened.loadedPackages.isEmpty())
        reopened.downloadedPackage="plugin"
        val error=runCatching { reopened.importSourcesFromUrl(url) }.exceptionOrNull()
        check(error is SecurityException && localApk().readText()=="helper:signer") { "URL reimport forgot helper checks" }
    }
    private suspend fun resumeDamaged(metered:Boolean, mismatch:Boolean=false) {
        val source=pin.copy(autoUpdate=true, versionKey="v2:plugin-1.0.apk")
        repo.import(source)
        localApk().setWritable(true); localApk().writeText("")
        repo.connected=metered; repo.unmetered=false
        repo.import(if (mismatch) source.copy(trustedSignatureHex="other") else source)
        check(repo.downloads.size==1 && repo.sourceStates.value.getValue(pin.id).state is State.Failed)
        val reopened=reopen()
        reopened.updateCheck()
        check(reopened.downloads==listOf("plugin-1.0.apk")) { "skipped failed unapproved restore" }
        check(reopened.saved().trustedSignatureHex==null && reopened.loadedPackages.isEmpty())
        if (mismatch) {
            check(localApk().readText().isEmpty() && reopened.sourceStates.value.getValue(pin.id).state is State.Failed)
        } else {
            check(localApk().readText()=="plugin:signer" && reopened.sourceStates.value.getValue(pin.id).state is State.Untrusted)
            reopened.updateCheck(); check(reopened.downloads.size==1 && reopened.saved().pendingRestore==null)
        }
    }
    @Test fun resumeDamagedOffline()=runBlocking { resumeDamaged(false) }
    @Test fun resumeDamagedMetered()=runBlocking { resumeDamaged(true) }
    @Test fun resumeDamagedRejectsChangedSigner()=runBlocking { resumeDamaged(false,true) }
    @Test fun revokedMissingSourceDoesNotGainBackgroundPermission()=runBlocking {
        repo.rememberWithoutApks(pin.copy(autoUpdate=true,trustedSignatureHex=null))
        repo.updateCheck(); check(repo.downloads.isEmpty())
    }
    @Test fun localReimportRollsBackUnresolvablePlugin()=runBlocking {
        val entry=pin.copy(repoUrl="",versionKey=null)
        repo.seed(entry); repo.reload()
        val file=repo.managedSourceRoot.resolve("replacement.apk").apply { writeText("plugin:signer:broken") }
        val result=runCatching { repo.importSourceFile(Uri(file)) }
        repo.reload()
        check(result.isFailure && localApk().readText()=="plugin:signer" && repo.saved()==entry &&
            repo.sourceStates.value.getValue(entry.id).state is State.Loaded) { "invalid local APK replaced working plugin" }
    }
    @Test fun catalogOffersExactRepairDespiteAmbiguousSelector()=runBlocking {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val frozen=pin.copy(repoUrl=provider.replace("brosssh","Brosssh"),versionKey="v2:plugin-1.0.apk")
        repo.rememberWithoutApks(frozen); repo.reload()
        repo.assets=listOf("plugin-1.1.apk","plugin-1.0.apk")
        val rows=repo.catalogAssets()
        check(rows.size==1 && rows.single().versionKey==frozen.versionKey) { "lost exact catalog repair" }
        val existing=checkNotNull(repo.catalogSource(rows.single()))
        check(existing.entry==frozen && existing.state is State.Missing)
        repo.assets=repo.assets.reversed()
        check(repo.catalogAssets()==rows)
        repo.repair(existing.entry.id)
        check(repo.downloads==listOf("plugin-1.0.apk") && repo.saved()==frozen)
    }
    @Test fun withdrawnAliasDoesNotHideAvailableSibling()=runBlocking {
        val provider="https://github.com/Brosssh/revanced-manager-downloaders"
        repo.seed(pin.copy(repoUrl=provider,versionKey="v2:plugin-1.0.apk")); repo.reload()
        repo.assets=listOf("plugin-1.1.apk")
        val row=repo.catalogAssets().single { it.repoUrl.equals(provider,true) }
        check(repo.catalogSource(row)==null) { "catalog hid uninstalled sibling" }
    }
    @Test fun catalogNeverPicksFirstOfCollidingSelectors()=runBlocking {
        repo.assets=listOf("plugin-1.0.apk","other-1.0.apk","plugin-1.1.apk")
        val first=repo.catalogAssets()
        repo.assets=repo.assets.reversed()
        val second=repo.catalogAssets()
        check(first.size==2 && first.all { it.assetSelector=="other" } && first==second) { "ambiguous catalog choice" }
    }
    private suspend fun designatedLatest(url:String) {
        repo.designated="v9"
        repo.importSourcesFromUrl(url)
        check(repo.requests==listOf("latest") && repo.saved().versionKey=="v9:plugin-1.0.apk") { "ignored designated latest release" }
    }
    @Test fun webLatestUsesDesignatedRelease()=runBlocking { designatedLatest("${pin.repoUrl}/releases/latest") }
    @Test fun apiLatestUsesDesignatedRelease()=runBlocking {
        designatedLatest("https://api.github.com/repos/example/downloaders/releases/latest")
    }
    @Test fun reconnectRepairsCorruptTrustedApkAtSameKey()=runBlocking {
        val entry=pin.copy(autoUpdate=true,versionKey="v2:plugin-1.0.apk")
        repo.seed(entry, ""); repo.connected=false; repo.import(entry)
        check(repo.sourceStates.value.getValue(entry.id).state is State.Failed)
        repo.connected=true; repo.updateCheck()
        check(repo.downloads.size==1 && repo.sourceStates.value.getValue(entry.id).state is State.Loaded) {
            "corrupt same-key APK was not recovered"
        }
        repo.updateCheck()
        check(repo.downloads.size==1 && repo.saved()==entry)
    }
    @Test fun scheduledCheckRepairsBeforeInitialReload()=runBlocking {
        repo.seed(pin.copy(autoUpdate=true,versionKey="v2:plugin-1.0.apk"),"noMetadata:signer")
        repo.updateCheck()
        check(repo.downloads.size==1 && repo.sourceStates.value.getValue(pin.id).state is State.Loaded) {
            "scheduled check treated a broken plugin as healthy"
        }
    }
    @Test fun automaticCheckStopsAfterMeteredLookup()=runBlocking {
        val entry=pin.copy(autoUpdate=true)
        repo.seed(entry); repo.reload(); repo.afterLookup={repo.unmetered=false}
        repo.updateCheck()
        check(repo.requests.size==1 && repo.downloads.isEmpty() && repo.saved()==entry) { "automatic metered payload" }
    }
    @Test fun automaticCheckGuardsMetadataPages()=runBlocking {
        val entry=pin.copy(autoUpdate=true)
        repo.seed(entry); repo.reload(); repo.metadataPage=true; repo.afterLookup={repo.unmetered=false}
        repo.updateCheck()
        check(repo.requests.size==1 && repo.downloads.isEmpty() && repo.saved()==entry) { "automatic metered page" }
    }
    @Test fun automaticCheckGuardsRetryAndNextSource()=runBlocking {
        val entry=pin.copy(autoUpdate=true)
        repo.seed(entry,"prior:signer")
        repo.rememberWithoutApks(entry,entry.copy(id="second",repoUrl="https://github.com/other/downloaders"))
        repo.reload(); repo.retryMetered=true; repo.updateCheck()
        check(repo.requests.size==1 && repo.downloads.size==1 && localApk().readText()=="prior:signer" &&
            repo.sourceStates.value.getValue("second").state is State.Missing) {
            "automatic metered retry or next source"
        }
    }
    @Test fun automaticCheckCanUseApprovedMeteredConnection()=runBlocking {
        repo.seed(pin.copy(autoUpdate=true)); repo.reload()
        repo.prefs.allowMeteredUpdates.value=true; repo.unmetered=false; repo.updateCheck()
        check(repo.downloads.size==1 && repo.saved().versionKey=="v2:plugin-1.0.apk")
    }
    private suspend fun failedUpdate(automatic:Boolean, badMetadata:Boolean) {
        val entry=pin.copy(autoUpdate=automatic)
        repo.seed(entry,"prior:signer"); repo.reload()
        if (badMetadata) repo.downloadedPackage="noMetadata" else repo.prefs.downloaderPluginSourcesJson.failWrite=true
        val result=runCatching { if (automatic) repo.updateCheck() else repo.updateSource(entry.id) }
        check(repo.downloads.size==1)
        check(localApk().readText()=="prior:signer" && repo.saved()==entry) { "failed update replaced working APK" }
        check(result.isSuccess==automatic && repo.sourceStates.value.getValue(entry.id).name=="prior")
    }
    @Test fun manualUpdateRollsBackBadPlugin()=runBlocking { failedUpdate(false,true) }
    @Test fun manualUpdateRollsBackFailedWrite()=runBlocking { failedUpdate(false,false) }
    @Test fun automaticUpdateRollsBackBadPlugin()=runBlocking { failedUpdate(true,true) }
    @Test fun automaticUpdateRollsBackFailedWrite()=runBlocking { failedUpdate(true,false) }
    @Test fun automaticCancellationPublishesCompletedSibling()=runBlocking {
        val entry=pin.copy(autoUpdate=true)
        repo.rememberWithoutApks(entry,entry.copy(id="second",repoUrl=entry.repoUrl+"2"))
        repo.reload(); repo.cancelAt=2
        check(runCatching { repo.updateCheck() }.exceptionOrNull() is CancellationException)
        val stored=json.decodeFromString<List<DownloaderPluginSourceEntry>>(repo.prefs.downloaderPluginSourcesJson.get())
        val committed=stored.single { it.versionKey=="v2:plugin-1.0.apk" }
        val interrupted=stored.single { it.versionKey==entry.versionKey }
        check(repo.downloads.size==2 && committed.id!=interrupted.id)
        check(repo.managedSourceRoot.resolve(committed.id).resolve("downloader.apk").readText()=="plugin:signer")
        check(!repo.managedSourceRoot.resolve(interrupted.id).resolve("downloader.apk").exists())
        val states=repo.sourceStates.value
        check(states.getValue(committed.id).entry==committed && states.getValue(committed.id).state is State.Loaded &&
            states.getValue(interrupted.id).state is State.Missing) { "committed automatic update not published" }
    }
    private suspend fun missingSibling(automatic:Boolean, tag:String="v2") {
        val first=pin.copy(autoUpdate=automatic,versionKey="$tag:plugin-1.0.apk")
        repo.seed(first,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.importSourcesFromUrl("${pin.repoUrl}/releases/download/$tag/plugin-1.1.apk")
        val before=repo.sourceStates.value.mapValues { it.value.entry }
        check(before.size==2 && before.getValue(pin.id)==first)
        repo.requests.clear(); repo.downloads.clear(); repo.loadedPackages.clear()
        repo.assets=listOf("plugin-1.1.apk")
        val result=runCatching { if (automatic) repo.updateCheck() else repo.updateSource(pin.id) }
        check(repo.requests.isNotEmpty() && repo.downloads.isEmpty() && localApk().readText()=="prior:signer" &&
            "plugin" !in repo.loadedPackages) { "missing filename transferred approval" }
        check(result.isSuccess==automatic && repo.sourceStates.value.mapValues { it.value.entry }==before)
    }
    @Test fun automaticCheckRejectsVanishedSibling()=runBlocking { missingSibling(true) }
    @Test fun manualUpdateRejectsVanishedSibling()=runBlocking { missingSibling(false) }
    @Test fun manualUpdateCannotClaimAnotherSourceOnNextTag()=runBlocking { missingSibling(false,"v1") }
    @Test fun automaticCheckCannotClaimAnotherSourceOnNextTag()=runBlocking { missingSibling(true,"v1") }
    @Test fun automaticCheckAcceptsUniqueAssetOnNextTag()=runBlocking {
        repo.seed(pin.copy(autoUpdate=true),"prior:signer")
        repo.assets=listOf("plugin-1.1.apk")
        repo.updateCheck()
        check(repo.downloads==repo.assets && repo.saved().versionKey=="v2:plugin-1.1.apk")
    }
    private suspend fun restoreAliasedSibling(automatic:Boolean, reverse:Boolean) {
        val first=pin.copy(autoUpdate=automatic)
        repo.seed(first,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.importSourcesFromUrl("${pin.repoUrl}/releases/download/v1/plugin-1.1.apk")
        val second=repo.sourceStates.value.values.single { it.entry.id!=pin.id }.entry
        val alias=pin.repoUrl.replace("example","Example")
        repo.importSourcesFromUrl("$alias/releases/download/v1/plugin-1.0.apk")
        val saved=repo.sourceStates.value.mapValues { it.value.entry }
        check(saved.getValue(first.id).trustedSignatureHex=="signer" && saved.getValue(second.id).trustedSignatureHex==null)
        repo.connected=false; repo.downloads.clear(); repo.requests.clear()
        if (reverse) repo.import(second,first) else repo.import(first,second)
        check(repo.sourceStates.value.mapValues { it.value.entry }==saved) { "offline alias lost sibling identity" }
        check(repo.sourceStates.value.getValue(first.id).state is State.Loaded &&
            repo.sourceStates.value.getValue(second.id).state is State.Untrusted && repo.requests.isEmpty())
    }
    @Test fun aliasedSiblingSurvivesOfflineRestore()=runBlocking { restoreAliasedSibling(false,false) }
    @Test fun movingSiblingSurvivesReverseRestore()=runBlocking { restoreAliasedSibling(true,true) }
    @Test fun automaticCheckCannotUndoExactChoice()=runBlocking {
        val selected=pin.copy(autoUpdate=true,versionKey="v2:plugin-1.0.apk")
        repo.seed(selected); repo.reload()
        repo.assets=listOf("plugin-1.1.apk", "plugin-1.0.apk")
        repo.updateCheck()
        check(repo.requests.isNotEmpty() && repo.downloads.isEmpty() && repo.saved()==selected) {
            "automatic check changed the chosen APK"
        }
    }
    @Test fun manualUpdateCannotGuessAmbiguousAsset()=runBlocking {
        repo.seed(pin)
        repo.assets=listOf("plugin-1.1.apk", "plugin-1.0.apk")
        val result=runCatching { repo.updateSource(pin.id) }
        check(result.isFailure && repo.downloads.isEmpty() && repo.saved()==pin) { "manual update guessed a sibling APK" }
    }
    @Test fun explicitUpdateCanAdvancePin()=runBlocking {
        repo.seed(pin)
        repo.updateSource(pin.id)
        check(repo.requests==listOf("channel:false") && repo.saved().versionKey=="v2:plugin-1.0.apk")
    }
    @Test fun finishCommittedImportOnCancellation()=runBlocking {
        repo.cancelled=true
        check(runCatching { repo.import(pin) }.exceptionOrNull() is CancellationException)
        check(repo.finalized==1 && repo.deferredImportedAutoPatchSettings==repo.deferred) {
            "skipped import finalization after cancellation"
        }
    }
    @Test fun finishCommittedImportOnReloadFailure()=runBlocking {
        repo.reloadFailure=true
        check(runCatching { repo.import(pin) }.exceptionOrNull() is IllegalStateException)
        check(repo.finalized==1) { "skipped import finalization after reload failure" }
    }
    @Test fun invalidImportNeverFinalizes()=runBlocking {
        check(runCatching { repo.import(pin.copy(id="../bad")) }.isFailure)
        check(repo.finalized==0 && repo.prefs.downloaderPluginSourcesJson.get().isEmpty())
    }
    @Test fun successfulImportFinalizesExactlyOnce()=runBlocking {
        repo.apply(PreferencesManager.SettingsSnapshot(patchBundleDiscoveryFiltersExpanded=true))
        check(repo.finalized==1 && repo.state.filtersExpanded)
    }
    @Test fun catalogRepairRejectsUnavailablePinnedAsset()=runBlocking {
        repo.connected=false
        repo.import(pin)
        repo.connected=true
        repo.assets=listOf("plugin-1.1.apk")
        check(runCatching { repo.repair(pin.id) }.isFailure)
        check(repo.requests==listOf("v1") && repo.downloads.isEmpty() && repo.saved().versionKey==pin.versionKey)
    }
    @Test fun catalogRepairDoesNotReplaceWorkingSource()=runBlocking {
        repo.seed(pin)
        repo.reload()
        repo.repair(pin.id)
        check(repo.requests.isEmpty() && repo.downloads.isEmpty() && repo.saved()==pin)
    }
    @Test fun exactPinnedAsset()=runBlocking {
        repo.rememberWithoutApks(pin)
        repo.assets=listOf("plugin-1.1.apk", "plugin-1.0.apk")
        repo.import(pin)
        check(repo.downloads==listOf("plugin-1.0.apk")) { "missing pinned APK was not restored" }
        check(repo.requests==listOf("v1") && repo.saved()==pin)
        check(repo.sourceStates.value.getValue(pin.id).state is State.Loaded)
    }
    @Test fun backupAloneCannotAuthorizeNewPluginCode()=runBlocking {
        repo.import(pin)
        check(repo.downloads==listOf("plugin-1.0.apk"))
        check(repo.saved().trustedSignatureHex==null) { "trusted a signer supplied only by a backup" }
        check(repo.sourceStates.value.getValue(pin.id).state is State.Untrusted)
    }
    @Test fun untrustedStaysUntrusted()=runBlocking {
        repo.import(pin.copy(trustedSignatureHex=null))
        check(repo.sourceStates.value.getValue(pin.id).state is State.Untrusted) { "missing APK must await trust" }
        check(repo.saved().trustedSignatureHex==null)
    }
    @Test fun missingAndCorruptSameVersion()=runBlocking {
        val source=pin.copy(autoUpdate=true,prerelease=true,versionKey="v2:plugin-1.0.apk")
        repo.rememberWithoutApks(source)
        repo.import(source)
        check(repo.downloads.size==1 && repo.requests==listOf("channel:true"))
        repo.sourceStates.value.getValue(source.id).let { repo.managedSourceRoot.resolve(it.entry.id)
            .resolve("downloader.apk").setWritable(true) }
        repo.seed(source, "")
        repo.import(source)
        check(repo.downloads.size==2) { "same-version broken APK still missing" }
        check(repo.sourceStates.value.getValue(repo.saved().id).state is State.Loaded)
    }
    @Test fun corruptedUnapprovedRestoreCanBeRepaired()=runBlocking {
        repo.import(pin)
        val file=repo.managedSourceRoot.resolve(pin.id).resolve("downloader.apk")
        file.setWritable(true)
        file.writeText("")
        repo.import(pin)
        check(repo.downloads.size==2 && file.readText()=="plugin:signer") { "corrupt APK not repaired" }
        check(repo.saved().trustedSignatureHex==null && repo.loadedPackages.isEmpty())
        check(repo.sourceStates.value.getValue(pin.id).state is State.Untrusted)
    }
    @Test fun helperApprovalsRemainLocal()=runBlocking {
        val local="""{"local.helper":"local-signer"}"""
        repo.prefs.trustedApkDownloadHelpersJson.update(local)
        for (sources in listOf(null,json.encodeToString(listOf(pin)))) {
            repo.apply(PreferencesManager.SettingsSnapshot(downloaderPluginSourcesJson=sources,
                trustedApkDownloadHelpersJson="""{"revoked.helper":"other-signer"}"""))
            check(repo.prefs.trustedApkDownloadHelpersJson.get()==local) { "replaced standalone helper trust" }
        }
    }
    @Test fun legacyManagerRepositoryKeepsTheCurrentFile()=runBlocking {
        val current=pin.copy(repoUrl="https://github.com/Jman-Github/Universal-Patch-Manager")
        repo.seed(current)
        repo.import(pin.copy(id="historic",repoUrl="https://github.com/Jman-Github/Universal-ReVanced-Manager"))
        check(repo.saved()==current && repo.requests.isEmpty()) { "matched before repository migration" }
        check(repo.sourceStates.value.getValue(current.id).state is State.Loaded)
    }
    @Test fun restoredAliasStillMatchesTheCatalog()=runBlocking {
        val item=DownloaderCatalogItem("plugin","Plugin","v1",pin.repoUrl,pin.assetSelector,"fixture",pin.versionKey!!,null)
        repo.seed(pin)
        repo.import(pin.copy(id="backup",repoUrl="https://github.com/Example/downloaders"))
        check(repo.catalogSource(item)?.entry==pin && repo.requests.isEmpty()) { "lost local catalog identity" }
    }
    @Test fun freshAliasIsVisibleInTheCatalog()=runBlocking {
        val item=DownloaderCatalogItem("plugin","Plugin","v1",pin.repoUrl,pin.assetSelector,"fixture",pin.versionKey!!,null)
        repo.import(pin.copy(repoUrl="https://api.github.com/repos/Example/downloaders.git/"))
        check(repo.catalogSource(item)?.entry?.id==pin.id) { "catalog offered a duplicate download" }
    }
    @Test fun cancellationPublishesCompletedSiblings()=runBlocking {
        repo.assets=listOf("plugin-1.0.apk", "other-1.0.apk")
        repo.cancelAt=2
        val other=pin.copy(id="other",assetSelector="other",versionKey="v1:other-1.0.apk")
        check(runCatching { repo.import(pin,other) }.exceptionOrNull() is CancellationException)
        check(repo.sourceStates.value.getValue(pin.id).state is State.Untrusted) { "completed APK still shown missing" }
        check(repo.sourceStates.value.getValue(other.id).state==State.Missing)
    }
    @Test fun workingAndLocalApks()=runBlocking {
        repo.seed(pin)
        val local=pin.copy(id="file", repoUrl="", versionKey=null)
        repo.import(pin.copy(id="backup"),local)
        check(repo.requests.isEmpty()) { "working APK was not reused" }
        check(repo.sourceStates.value.getValue(pin.id).state is State.Loaded)
        check(repo.sourceStates.value.getValue(local.id).state==State.Missing)
    }
    @Test fun failedPinAndSibling()=runBlocking {
        repo.rememberWithoutApks(pin.copy(id="good",assetSelector="other",versionKey="v1:other-1.0.apk"))
        repo.assets=listOf("plugin-1.0.apk","fake-1.0.apk","other-1.0.apk")
        repo.import(pin.copy(trustedSignatureHex="different"),pin.copy(id="helper",trustedAsHelperApp=true,
            assetSelector="fake",versionKey="v1:fake-1.0.apk"),
            pin.copy(id="good",assetSelector="other",versionKey="v1:other-1.0.apk"))
        check(repo.sourceStates.value.getValue("good").state is State.Loaded) { "sibling not repaired" }
        check(repo.sourceStates.value.getValue("helper").state==State.Missing)
        check(repo.sourceStates.value.getValue(pin.id).state==State.Missing)
        check(repo.managedSourceRoot.walk().none { it.extension=="tmp" })
    }
    @Test fun missingPinNeverFallsForward()=runBlocking {
        repo.rememberWithoutApks(pin)
        repo.assets=listOf("plugin-1.1.apk")
        repo.import(pin)
        check(repo.requests==listOf("v1") && repo.downloads.isEmpty() && repo.saved()==pin) { "pin bypassed" }
    }
    @Test fun cancellation()=runBlocking {
        repo.cancelled=true
        check(runCatching { repo.import(pin) }.exceptionOrNull() is CancellationException) { "cancel not propagated" }
        check(repo.managedSourceRoot.walk().none { it.isFile })
    }
    @Test fun policyAndRetry()=runBlocking {
        repo.rememberWithoutApks(pin)
        repo.connected=false
        repo.import(pin)
        repo.connected=true
        repo.unmetered=false
        repo.import(pin)
        check(repo.requests.isEmpty() && repo.saved()==pin)
        repo.prefs.allowMeteredUpdates.update(true)
        repo.import(pin.copy(latest=true))
        check(repo.requests==listOf("channel:null") && repo.saved().versionKey=="v2:plugin-1.0.apk") { "latest retry failed" }
    }
    @Test fun localOnlyNoNetwork()=runBlocking {
        val local=pin.copy(repoUrl="",versionKey=null,assetSelector="local.package")
        repo.seed(local)
        repo.import(local)
        check(repo.requests.isEmpty() && repo.saved()==local)
        check(repo.sourceStates.value.getValue(local.id).state is State.Loaded)
    }
    @Test fun autoUpdateOffStillRespectsMeteredPolicy()=runBlocking {
        repo.rememberWithoutApks(pin)
        repo.unmetered=false
        repo.import(pin)
        check(repo.requests.isEmpty() && repo.saved()==pin)
    }
    @Test fun invalidPluginCannotReplaceWorkingPin()=runBlocking {
        val old=pin.copy(versionKey="v0:plugin-0.9.apk")
        repo.seed(old,"original:signer")
        repo.downloadedPackage="noMetadata"
        repo.import(pin)
        repo.reload()
        check("noMetadata" in repo.loadedPackages)
        check(repo.managedSourceRoot.resolve(pin.id).resolve("downloader.apk").readText()=="original:signer") { "lost working downloader" }
        check(repo.saved()==old && repo.sourceStates.value.getValue(old.id).state is State.Loaded)
        check(repo.managedSourceRoot.walk().count { it.isFile }==1)
    }
    @Test fun freshBackupNeverRunsPluginToCheckItsMetadata()=runBlocking {
        repo.import(pin)
        check(repo.loadedPackages.isEmpty() && repo.sourceStates.value.getValue(pin.id).state is State.Untrusted)
    }
    @Test fun channelUsesExactAssetBeforeNormalizedSelector()=runBlocking {
        val source=pin.copy(autoUpdate=true,versionKey="v2:plugin-1.0.apk")
        repo.rememberWithoutApks(source)
        repo.assets=listOf("plugin-1.1.apk","plugin-1.0.apk")
        repo.import(source)
        check(repo.downloads==listOf("plugin-1.0.apk")) { "ignored exact channel asset" }
        check(repo.saved()==source && repo.sourceStates.value.getValue(source.id).state is State.Loaded)
    }
    @Test fun changedChannelTagCannotGuessAmbiguousAsset()=runBlocking {
        repo.assets=listOf("plugin-1.1.apk","plugin-1.0.apk")
        repo.import(pin.copy(autoUpdate=true))
        check(repo.downloads.isEmpty() && repo.sourceStates.value.getValue(pin.id).state==State.Missing)
    }
    @Test fun repositoryAliasesDoNotClaimTheSameLocalApk()=runBlocking {
        repo.seed(pin)
        val alias=pin.copy(id="alias",repoUrl="https://github.com/Example/downloaders")
        val original=pin.copy(id="backup")
        repo.import(alias,original)
        val first=repo.sourceStates.value
        check(first.size==2 && first.getValue(pin.id).entry==pin && first.getValue(pin.id).state is State.Loaded)
        check(first.getValue(alias.id).state is State.Untrusted && repo.downloads.size==1)
        repo.import(original,alias)
        check(repo.sourceStates.value==first && repo.downloads.size==1) { "reimport duplicated a downloader or moved trust" }
    }
    @Test fun sameVersionPresent()=runBlocking {
        val source=pin.copy(autoUpdate=true,versionKey="v2:plugin-1.0.apk")
        repo.seed(source)
        repo.import(source)
        check(repo.downloads.isEmpty() && repo.saved()==source)
    }
    @Test fun failedChangeKeepsWorkingApk()=runBlocking {
        val old=pin.copy(versionKey="v0:plugin-0.9.apk")
        repo.seed(old)
        repo.assets=emptyList()
        repo.import(pin)
        check(repo.saved()==old) { "unavailable pin relabeled the working APK" }
        check(repo.sourceStates.value.getValue(old.id).state is State.Loaded)
    }
    @Test fun pinWriteFailureAndRetry()=runBlocking {
        val old=pin.copy(versionKey="v0:plugin-0.9.apk")
        repo.seed(old,"original:signer")
        val file=repo.managedSourceRoot.resolve(old.id).resolve("downloader.apk")
        repo.prefs.downloaderPluginSourcesJson.failWrite=true
        repo.import(pin)
        check(repo.saved()==old && file.readText()=="original:signer") { "failed save replaced the working APK" }
        repo.prefs.downloaderPluginSourcesJson.failWrite=false
        repo.import(pin)
        check(repo.saved()==pin && file.readText()=="plugin:signer") { "pin retry did not take effect" }
        check(repo.managedSourceRoot.walk().count { it.isFile }==1)
    }
    @Test fun reusedIdCannotOverwriteUnrelatedLocalApk()=runBlocking {
        repo.seed(pin.copy(repoUrl="",versionKey=null),"local:signer")
        repo.import(pin)
        check(repo.saved().id!=pin.id && repo.downloads.size==1) { "backup reused unrelated storage" }
        check(repo.managedSourceRoot.resolve(pin.id).resolve("downloader.apk").readText()=="local:signer")
    }
    @Test fun newerBackupCannotReplaceLocalTrustOnSignerConflict()=runBlocking {
        val local=pin.copy(trustedSignatureHex="original")
        repo.seed(local, "plugin:original")
        repo.import(pin.copy(id="another",versionKey="v2:plugin-1.0.apk"))
        check(repo.saved().trustedSignatureHex=="original") { "backup replaced existing signer" }
        check(repo.requests.isEmpty() && repo.sourceStates.value.getValue(local.id).state is State.Loaded)
    }
    @Test fun missingCopyOfSameSourceKeepsTheCurrentTrustDecision()=runBlocking {
        repo.import(pin.copy(trustedSignatureHex=null))
        val file=repo.managedSourceRoot.resolve(pin.id).resolve("downloader.apk")
        file.setWritable(true)
        check(file.delete())
        repo.import(pin)
        check(repo.saved().trustedSignatureHex==null) { "backup granted revoked trust" }
        check(repo.sourceStates.value.getValue(pin.id).state is State.Untrusted)
    }
    @Test fun equivalentRepositorySpellingCannotRegrantRevokedTrust()=runBlocking {
        repo.seed(pin.copy(trustedSignatureHex=null))
        repo.import(pin.copy(id="frombackup",repoUrl="https://api.github.com/repos/example/downloaders.git/"))
        check(repo.saved().id==pin.id && repo.saved().trustedSignatureHex==null) { "repository alias bypassed revocation" }
        check(repo.requests.isEmpty() && repo.sourceStates.value.getValue(pin.id).state is State.Untrusted)
    }
    @Test fun multiplePluginsUseOneReleaseForTheSameChannel()=runBlocking {
        repo.assets=listOf("plugin-1.0.apk", "other-1.0.apk")
        val first=pin.copy(autoUpdate=true)
        val second=first.copy(id="second",assetSelector="other")
        repo.rememberWithoutApks(first,second)
        repo.import(first,second)
        check(repo.downloads==repo.assets)
        check(repo.sourceStates.value.values.all { it.state is State.Loaded })
        check(repo.requests==listOf("channel:false")) { "fetched the same release for every plugin" }
    }
    @Test fun unsupportedSourcesDoNotFetch()=runBlocking {
        repo.import(pin.copy(repoUrl="https://github.com/example/downloaders?query=fixture"),
            pin.copy(id="other",repoUrl="https://example.invalid/other"),
            pin.copy(id="local",versionKey="local:plugin.apk"))
        check(repo.requests.isEmpty()) { "invalid source was queried" }
    }
    @Test fun unsafePathRejectedBeforeWrite()=runBlocking {
        repo.seed(pin)
        check(runCatching { repo.import(pin.copy(id="nested/other")) }.isFailure) { "unsafe storage id accepted" }
        check(repo.saved()==pin && repo.requests.isEmpty())
    }
    @Test fun unrelatedSettings()=runBlocking {
        repo.seed(pin)
        repo.apply(PreferencesManager.SettingsSnapshot(acknowledgedDownloaderPlugins=emptySet()))
        check(repo.requests.isEmpty() && repo.saved()==pin) { "acknowledgements triggered downloads" }
    }

    private suspend fun frozenOfflineSameSigner(everything:Boolean) {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=if (everything) provider.replace("brosssh","Brosssh") else provider,
            versionKey="v2:plugin-1.1.apk",trustedSignatureHex="signer")
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(wanted)
        val settings=if (everything) {
            val backup=everythingBackup(Context,origin.prefs,PatchBundleRepository,PatchProfileRepository,
                PatchSelectionRepository,PatchOptionsRepository)
            json.decodeFromString<EverythingExportFile>(json.encodeToString(backup)).managerSettings.settings
        } else {
            val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
            json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        }
        repo.seed(local,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.connected=false
        repo.apply(settings)
        check(repo.requests.isEmpty() && repo.downloads.isEmpty())
        val current=reopen(); current.reload()
        current.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        val before=current.saved()
        check(before.id==local.id && before.versionKey==local.versionKey && before.trustedSignatureHex=="signer" &&
            before.pendingRestore?.requestedVersionKey==wanted.versionKey &&
            before.pendingRestore?.expectedSignatureHex=="signer") { "offline frozen same-signer choice was lost" }
        check(localApk().readText()=="prior:signer" &&
            current.sourceStates.value.getValue(local.id).state is State.Loaded) { "offline frozen same-signer damaged working APK" }
        val item=current.catalogAssets().single { it.repoUrl==provider }
        check(item.versionKey==wanted.versionKey && item.downloadUrl=="plugin-1.1.apk") { "catalog lost exact frozen sibling" }
        check(current.catalogSource(item)==null) { "catalog claimed working APK as the frozen sibling" }
        current.assets=listOf("plugin-1.1.apk","plugin-1.0.apk")
        current.downloadedSigner="signer"
        current.apply(settings)
        check(current.downloads==listOf("plugin-1.1.apk") && localApk().readText()=="prior:signer")
        val restored=current.saved()
        check(restored.id!=local.id && restored.versionKey==wanted.versionKey && restored.trustedSignatureHex==null)
        val restarted=reopen(current); restarted.reload()
        check(restarted.sourceStates.value.getValue(restored.id).state is State.Untrusted)
    }
    @Test fun settingsFrozenSameSignerOfflineChoice()=runBlocking { frozenOfflineSameSigner(false) }
    @Test fun everythingFrozenSameSignerOfflineChoice()=runBlocking { frozenOfflineSameSigner(true) }
    @Test fun frozenPendingOfflineAllowsExplicitUniqueUpgrade()=runBlocking {
        repo.seed(pin.copy(autoUpdate=true),"prior:signer")
        repo.connected=false
        val wanted=pin.copy(versionKey="v2:plugin-1.1.apk",autoUpdate=true,trustedSignatureHex="signer")
        repo.import(wanted)
        val current=reopen(); current.reload()
        check(current.saved().pendingRestore?.requestedVersionKey==wanted.versionKey)
        current.setSourceAutoUpdate(pin.id,false)
        check(!current.saved().autoUpdate && current.saved().pendingRestore?.requestedVersionKey==wanted.versionKey)
        val reopened=reopen(current); reopened.reload()
        reopened.connected=true
        reopened.assets=listOf("plugin-3.0.apk"); reopened.historyTag="v3"; reopened.downloadedSigner="signer"
        reopened.updateSource(pin.id)
        check(reopened.downloads==listOf("plugin-3.0.apk")) { "explicit update skipped the unique next release" }
        val saved=reopened.saved()
        check(saved.versionKey=="v3:plugin-3.0.apk" && saved.id==pin.id && saved.trustedSignatureHex=="signer" &&
            saved.pendingRestore?.requestedVersionKey==null) { "explicit update kept the stale frozen choice" }
        check(reopened.sourceStates.value.getValue(pin.id).state is State.Loaded && localApk().readText()=="plugin:signer")
    }
    @Test fun settingsFrozenSplitKeepsSiblingSettings()=runBlocking { frozenCrossTag(false,true,differing=true) }
    @Test fun everythingFrozenSplitKeepsSiblingSettings()=runBlocking { frozenCrossTag(true,true,differing=true) }
    @Test fun settingsFrozenSplitAfterRestartKeepsSiblingSettings()=runBlocking {
        frozenCrossTag(false,true,deferred=true,differing=true)
    }
    private suspend fun trustingRestoredSiblingKeepsLocal(everything:Boolean) {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=if (everything) provider.replace("brosssh","Brosssh") else provider,
            versionKey="v2:plugin-1.1.apk",trustedSignatureHex="other")
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(wanted)
        val settings=if (everything) {
            val backup=everythingBackup(Context,origin.prefs,PatchBundleRepository,PatchProfileRepository,
                PatchSelectionRepository,PatchOptionsRepository)
            json.decodeFromString<EverythingExportFile>(json.encodeToString(backup)).managerSettings.settings
        } else {
            val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
            json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        }
        repo.seed(local,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.downloadedSigner="other"
        repo.apply(settings)
        val restored=repo.sourceStates.value.values.single { it.entry.versionKey==wanted.versionKey }.entry
        check(restored.id!=local.id && repo.sourceStates.value.getValue(local.id).state is State.Loaded)
        repo.trustSource(restored.id)
        val current=reopen(repo); current.reload()
        val approved=current.sourceStates.value.getValue(restored.id).entry
        check(approved.trustedSignatureHex=="other") { "local approval of restored sibling was not saved" }
        check(current.sourceStates.value.keys==setOf(local.id,restored.id) &&
            current.sourceStates.value.getValue(local.id).state is State.Loaded &&
            current.sourceStates.value.getValue(restored.id).state is State.Loaded) { "trusting a restored sibling removed its working local sibling" }
        current.downloads.clear(); current.requests.clear()
        current.apply(settings)
        check(current.requests.isEmpty() && current.downloads.isEmpty())
        val restarted=reopen(current); restarted.reload()
        val states=restarted.sourceStates.value
        check(states.keys==setOf(local.id,restored.id)) { "reimport dropped the working sibling after trusting the restored pin" }
        check(states.getValue(local.id).entry==local && states.getValue(local.id).state is State.Loaded)
        check(states.getValue(restored.id).entry==approved && states.getValue(restored.id).state is State.Loaded)
        check(localApk().readText()=="prior:signer" &&
            restarted.managedSourceRoot.resolve(restored.id).resolve("downloader.apk").readText()=="plugin:other")
    }
    @Test fun settingsTrustedRestoredSiblingKeepsLocalOnReimport()=runBlocking { trustingRestoredSiblingKeepsLocal(false) }
    @Test fun everythingTrustedRestoredSiblingKeepsLocalOnReimport()=runBlocking { trustingRestoredSiblingKeepsLocal(true) }

    private suspend fun frozenPendingSettings() {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val local=pin.copy(repoUrl=provider, autoUpdate=true, latest=false, prerelease=false,
            trustedSignatureHex="signer")
        val wanted=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk", autoUpdate=true,
            latest=false, prerelease=true, trustedSignatureHex="other")
        repo.seed(local,"prior:signer")
        repo.connected=false
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.import(wanted)
        val current=reopen(); current.reload()
        val pending=current.saved()
        check(pending.id==local.id && pending.pendingRestore?.requestedVersionKey==wanted.versionKey &&
            pending.pendingRestore?.requestedAutoUpdate==true && pending.pendingRestore?.requestedLatest==false &&
            pending.pendingRestore?.requestedPrerelease==true) { "offline frozen pending settings were not recorded" }
        current.setSourceAutoUpdate(local.id,false)
        current.setSourceLatest(local.id,true)
        current.setSourcePrerelease(local.id,false)
        val changed=current.saved()
        check(!changed.autoUpdate && changed.latest && !changed.prerelease) { "source settings were not saved" }
        check(changed.pendingRestore?.requestedAutoUpdate==false && changed.pendingRestore?.requestedLatest==true &&
            changed.pendingRestore?.requestedPrerelease==false) {
            "pending restore kept stale requested settings: ${changed.pendingRestore}"
        }
        current.connected=true
        current.downloadedSigner="other"
        current.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        current.updateCheck()
        val after=current.saved()
        check(current.downloads.isEmpty() && after.id==local.id && after.trustedSignatureHex=="signer" &&
            localApk().readText()=="prior:signer") {
            "disabled pending restore replaced the working row: downloads=${current.downloads}"
        }
    }
    @Test fun pendingSettingsUpdatesReachOfflineFrozenRestore()=runBlocking { frozenPendingSettings() }

    private suspend fun revokingRestoredSiblingKeepsLocal(everything:Boolean) {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=if (everything) provider.replace("brosssh","Brosssh") else provider,
            versionKey="v2:plugin-1.1.apk",trustedSignatureHex="other")
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(wanted)
        val settings=if (everything) {
            val backup=everythingBackup(Context,origin.prefs,PatchBundleRepository,PatchProfileRepository,
                PatchSelectionRepository,PatchOptionsRepository)
            json.decodeFromString<EverythingExportFile>(json.encodeToString(backup)).managerSettings.settings
        } else {
            val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
            json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        }
        repo.seed(local,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.downloadedSigner="other"
        repo.apply(settings)
        val restored=repo.sourceStates.value.values.single { it.entry.versionKey==wanted.versionKey }.entry
        check(restored.id!=local.id && repo.sourceStates.value.getValue(local.id).state is State.Loaded)
        repo.trustSource(restored.id)
        repo.revokeTrustForSource(restored.id)
        val current=reopen(repo); current.reload()
        val revoked=current.sourceStates.value.getValue(restored.id).entry
        check(revoked.trustedSignatureHex==null && revoked.pendingRestore?.retainedSiblingId==local.id) {
            "revoking restored sibling dropped its working local link: ${revoked.pendingRestore}"
        }
        current.downloads.clear(); current.requests.clear()
        current.apply(settings)
        check(current.requests.isEmpty() && current.downloads.isEmpty()) { "reimport downloaded after revocation" }
        val restarted=reopen(current); restarted.reload()
        val states=restarted.sourceStates.value
        check(states.keys==setOf(local.id,restored.id)) {
            "reimport after revoking the restored pin dropped the working sibling: ${states.keys}"
        }
        check(states.getValue(local.id).entry==local && states.getValue(local.id).state is State.Loaded)
        check(states.getValue(restored.id).state is State.Untrusted)
        check(localApk().readText()=="prior:signer")
        current.connected=false
        val restoredFile=current.managedSourceRoot.resolve(restored.id).resolve("downloader.apk")
        check(restoredFile.isFile && restoredFile.setWritable(true) && restoredFile.delete()) {
            "could not remove restored APK for repair test"
        }
        current.downloads.clear(); current.requests.clear()
        current.apply(settings)
        val repaired=reopen(current); repaired.reload()
        check(repaired.sourceStates.value.keys==setOf(local.id,restored.id)) {
            "repair reimport dropped the retained local sibling: ${repaired.sourceStates.value.keys}"
        }
        check(repaired.sourceStates.value.getValue(local.id).state is State.Loaded &&
            localApk().readText()=="prior:signer") { "repair lost the local working sibling" }
    }
    @Test fun settingsRevokedRestoredSiblingKeepsLocalOnReimport()=runBlocking { revokingRestoredSiblingKeepsLocal(false) }
    @Test fun everythingRevokedRestoredSiblingKeepsLocalOnReimport()=runBlocking { revokingRestoredSiblingKeepsLocal(true) }

    private suspend fun frozenRequestedChannel(update:Boolean) {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val local=pin.copy(repoUrl=provider,autoUpdate=false,latest=false,prerelease=false)
        val wanted=pin.copy(repoUrl=provider,versionKey="v2:plugin-1.1.apk",autoUpdate=true,
            latest=false,prerelease=true,trustedSignatureHex="other")
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(wanted)
        val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
        val settings=json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        repo.seed(local,"prior:signer")
        repo.connected=false
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.import(wanted)
        val current=reopen(); current.reload()
        val before=current.saved()
        check(before.pendingRestore?.requestedVersionKey==wanted.versionKey &&
            before.pendingRestore?.requestedPrerelease==true && !before.prerelease) {
            "frozen prerelease choice was not recorded: ${before.pendingRestore}"
        }
        current.connected=true
        current.downloadedSigner="other"
        current.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        current.afterLookup = {
            current.assets = if (current.channel == true) listOf("plugin-1.0.apk","plugin-1.1.apk")
            else listOf("plugin-1.0.apk")
        }
        if (update) current.updateCheck() else current.apply(settings)
        check(current.requests == listOf("channel:true")) {
            "restore looked up the wrong channel: ${current.requests}"
        }
        check(current.downloads == listOf("plugin-1.1.apk")) {
            "frozen prerelease sibling was not restored: ${current.downloads}"
        }
        current.reload()
        val restored=current.sourceStates.value.values.singleOrNull { it.entry.versionKey==wanted.versionKey }
        check(restored != null && restored.entry.trustedSignatureHex==null &&
            restored.entry.pendingRestore?.requestedVersionKey==null) {
            "restored prerelease sibling kept approval or stale pending: ${current.sourceStates.value.values.map { it.entry.versionKey }}"
        }
    }
    @Test fun frozenPendingRestoreUsesRequestedPrereleaseChannel()=runBlocking { frozenRequestedChannel(false) }
    @Test fun frozenPendingUpdateUsesRequestedPrereleaseChannel()=runBlocking { frozenRequestedChannel(true) }

    private suspend fun offlineSameSignerHelper() {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk",
            trustedSignatureHex="signer", trustedAsHelperApp=true)
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(wanted)
        val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
        val settings=json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        repo.seed(local,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.connected=false
        repo.apply(settings)
        val current=reopen(); current.reload()
        val before=current.saved()
        check(before.id==local.id && before.pendingRestore?.requestedVersionKey==wanted.versionKey &&
            before.pendingRestore?.expectHelper==true) {
            "offline frozen helper requirement was lost: ${before.pendingRestore}"
        }
        current.connected=true
        current.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        current.downloadedSigner="signer"
        current.apply(settings)
        current.reload()
        val after=current.sourceStates.value
        check(after.keys==setOf(local.id) && after.getValue(local.id).state is State.Loaded &&
            localApk().readText()=="prior:signer") {
            "offline frozen helper accepted an ordinary sibling: ${after.keys}"
        }
    }
    @Test fun offlineFrozenSameSignerKeepsHelperRequirement()=runBlocking { offlineSameSignerHelper() }

    private suspend fun retainedLinkIgnoresRequestedChannel() {
        val provider="https://github.com/brosssh/revanced-manager-downloaders"
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk", trustedSignatureHex="other",
            latest=false, prerelease=false)
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(wanted)
        val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
        val settings=json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        repo.seed(local,"prior:signer")
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.downloadedSigner="other"
        repo.apply(settings)
        val restored=repo.sourceStates.value.values.single { it.entry.versionKey==wanted.versionKey }.entry
        repo.trustSource(restored.id)
        val current=reopen(repo); current.reload()
        current.setSourceLatest(restored.id,true)
        current.reload()
        val afterSet=current.sourceStates.value.getValue(restored.id).entry
        check(afterSet.latest && afterSet.pendingRestore?.requestedLatest==null) {
            "retained link stored a pending channel request: ${afterSet.pendingRestore}"
        }
        current.apply(settings)
        current.reload()
        val row=current.sourceStates.value.getValue(restored.id).entry
        check(!row.latest && !row.prerelease && row.pendingRestore?.requestedLatest==null &&
            row.pendingRestore?.requestedPrerelease==null) {
            "reimport kept stale pending channel settings: ${row.pendingRestore}"
        }
        current.connected=true
        current.assets=emptyList()
        current.requests.clear(); current.downloads.clear()
        current.updateCheck()
        check(current.requests.isNotEmpty() && current.requests.all { it=="channel:false" }) {
            "update check used stale pending channel: ${current.requests}"
        }
    }
    @Test fun retainedSiblingPendingDoesNotCarryStaleRequestedChannel()=runBlocking { retainedLinkIgnoresRequestedChannel() }

    private suspend fun frozenRenameSettings(wanted: DownloaderPluginSourceEntry): PreferencesManager.SettingsSnapshot {
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(wanted)
        val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
        return json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
    }
    @Test fun frozenOfflineSingleAssetRenameCanBeImported()=runBlocking {
        val provider=pin.repoUrl
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk", trustedSignatureHex="signer")
        val settings=frozenRenameSettings(wanted)
        repo.seed(local,"prior:signer")
        repo.connected=false
        repo.assets=listOf("plugin-1.1.apk")
        repo.apply(settings)
        val current=reopen(); current.reload()
        check(current.saved().pendingRestore?.requestedVersionKey==wanted.versionKey)
        current.connected=true
        current.assets=listOf("plugin-1.1.apk")
        current.downloadedSigner="signer"
        val result=runCatching { current.importSourcesFromUrl("${provider}/releases/download/v2/plugin-1.1.apk") }
        check(result.isSuccess && current.downloads==listOf("plugin-1.1.apk")) {
            "single-asset frozen rename import failed: ${result.exceptionOrNull()}"
        }
        check(current.saved().versionKey==wanted.versionKey) { "single-asset frozen rename not saved" }
    }
    @Test fun repairFrozenPendingCrossTagRestoresWorkingPin()=runBlocking {
        val provider=pin.repoUrl
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk", trustedSignatureHex="signer")
        val settings=frozenRenameSettings(wanted)
        repo.seed(local,"prior:signer")
        repo.connected=false
        repo.assets=listOf("plugin-1.1.apk")
        repo.apply(settings)
        val current=reopen(); current.reload()
        check(current.saved().pendingRestore?.requestedVersionKey==wanted.versionKey)
        localApk().writeText("")
        current.connected=true
        current.assets=listOf("plugin-1.0.apk")
        current.downloadedSigner="signer"
        current.reload()
        val result=runCatching { current.repair(local.id) }
        check(result.isSuccess && current.downloads==listOf("plugin-1.0.apk")) {
            "cross-tag pending frozen repair failed: ${result.exceptionOrNull()}"
        }
        val saved=current.saved()
        check(saved.id==local.id && saved.versionKey==local.versionKey && saved.trustedSignatureHex=="signer" &&
            saved.pendingRestore?.requestedVersionKey==wanted.versionKey) {
            "repair changed the pending restore choice: $saved"
        }
    }
    @Test fun failedRepairMetadataWritePreservesPendingConstraints()=runBlocking {
        for (helper in listOf(false, true)) {
            val working=pin.copy(versionKey="v1:plugin-1.0.apk", pendingRestore=PendingDownloaderRestore(
                expectedSignatureHex="signer", expectHelper=helper,
                approvedFilename="plugin-0.9.apk", approvedVersionKey="v0:plugin-0.9.apk"))
            val fresh=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
            fresh.rememberWithoutApks(working)
            val dir=fresh.managedSourceRoot.resolve(working.id); dir.mkdirs()
            val file=dir.resolve("downloader.apk"); file.writeText("")
            fresh.assets=listOf("plugin-1.0.apk")
            fresh.downloadedSigner="signer"
            if (helper) fresh.downloadedPackage="helper"
            fresh.reload()
            val before=fresh.saved()
            fresh.prefs.downloaderPluginSourcesJson.failWrite=true
            val result=runCatching { fresh.repair(working.id) }
            val rejected=fresh.prefs.downloaderPluginSourcesJson.rejectedWrites
            check(result.exceptionOrNull() is java.io.IOException && rejected==1 && fresh.saved()==before &&
                file.readText()=="") {
                "failed repair metadata write lost pending constraints helper=$helper rejected=$rejected error=${result.exceptionOrNull()}"
            }
            fresh.prefs.downloaderPluginSourcesJson.failWrite=false
            fresh.repair(working.id)
            val retried=fresh.saved()
            val pendingKept=if (helper) retried.pendingRestore?.expectHelper==true &&
                retried.pendingRestore?.expectedSignatureHex=="signer" else retried.pendingRestore==null
            check(retried.versionKey=="v1:plugin-1.0.apk" && retried.pendingRestore?.approvedFilename==null &&
                retried.pendingRestore?.approvedVersionKey==null && pendingKept && file.readText().isNotBlank() &&
                fresh.prefs.downloaderPluginSourcesJson.rejectedWrites==1) {
                "repair retry after failed write did not finish: $retried"
            }
        }
    }
    @Test fun frozenReimportOnlineDoesNotReplaceWorkingFile()=runBlocking {
        val provider=pin.repoUrl
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk", trustedSignatureHex="signer")
        val settings=frozenRenameSettings(wanted)
        repo.seed(local,"prior:signer")
        repo.connected=false
        repo.assets=listOf("plugin-1.1.apk")
        repo.apply(settings)
        val current=reopen(); current.reload()
        check(current.saved().id==local.id && current.saved().pendingRestore?.requestedVersionKey==wanted.versionKey)
        current.connected=true
        current.assets=listOf("plugin-1.1.apk")
        current.downloadedSigner="signer"
        current.apply(settings)
        current.reload()
        check(current.downloads.isEmpty() && localApk().readText()=="prior:signer") {
            "online reimport replaced the frozen working file"
        }
        val saved=current.saved()
        check(saved.id==local.id && saved.versionKey==local.versionKey && saved.trustedSignatureHex=="signer" &&
            saved.pendingRestore==null) { "unique pending clear was not saved: $saved" }
    }
    @Test fun explicitUpdateClearsStalePendingExpectedSignerOnExport()=runBlocking {
        val local=pin.copy(repoUrl=pin.repoUrl)
        repo.seed(local,"prior:signer")
        repo.connected=false
        val wanted=pin.copy(versionKey="v2:plugin-1.1.apk", autoUpdate=true, trustedSignatureHex="other")
        repo.import(wanted)
        val current=reopen(); current.reload()
        val pending=current.saved()
        check(pending.pendingRestore?.requestedVersionKey==wanted.versionKey &&
            pending.pendingRestore?.expectedSignatureHex=="other")
        current.setSourceAutoUpdate(local.id,false)
        current.connected=true
        current.assets=listOf("plugin-3.0.apk")
        current.historyTag="v3"
        current.downloadedSigner="signer"
        current.updateSource(local.id)
        val updated=current.saved()
        check(updated.versionKey=="v3:plugin-3.0.apk" && updated.trustedSignatureHex=="signer" &&
            updated.pendingRestore?.requestedVersionKey==null) { "explicit update did not install v3: $updated" }
        val backup=managerSettingsBackup(Context,current.prefs,PatchBundleRepository)
        val settings=json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        val destination=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        destination.connected=false
        destination.apply(settings)
        val dest=reopen(destination); dest.reload()
        val imported=dest.saved()
        check(imported.versionKey=="v3:plugin-3.0.apk" &&
            imported.pendingRestore?.expectedSignatureHex=="signer") {
            "export carried a stale pending signer: $imported"
        }
        dest.connected=true
        dest.assets=listOf("plugin-3.0.apk")
        dest.downloadedSigner="signer"
        val result=runCatching { dest.repair(imported.id) }
        check(result.isSuccess && dest.downloads==listOf("plugin-3.0.apk")) {
            "restored source could not repair with its own signer: ${result.exceptionOrNull()}"
        }
    }

    @Test fun frozenReimportReconcilesPendingConstraintsWithNewBackup()=runBlocking {
        val provider=pin.repoUrl
        val local=pin.copy(repoUrl=provider)
        repo.seed(local,"prior:signer")
        repo.connected=false
        val stale=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk", trustedSignatureHex="other",
            autoUpdate=true, trustedAsHelperApp=true)
        repo.import(stale)
        val old=repo.saved()
        check(old.pendingRestore?.expectedSignatureHex=="other" && old.pendingRestore?.expectHelper==true &&
            old.pendingRestore?.requestedAutoUpdate==true) { "old backup did not store pending constraints: $old" }
        val fresh=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk", trustedSignatureHex="signer")
        repo.import(fresh)
        val reconciled=repo.saved()
        check(reconciled.pendingRestore?.expectedSignatureHex=="signer" &&
            reconciled.pendingRestore?.expectHelper==false &&
            reconciled.pendingRestore?.requestedAutoUpdate==false &&
            reconciled.pendingRestore?.requestedLatest==false &&
            reconciled.pendingRestore?.requestedPrerelease==false) {
            "new backup did not reconcile pending constraints: $reconciled"
        }
        repo.connected=true
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.downloadedSigner="signer"
        repo.import(fresh)
        check(repo.downloads==listOf("plugin-1.1.apk")) { "reconciled backup rejected its requested signer: ${repo.downloads}" }
        check(repo.saved().versionKey==fresh.versionKey && repo.saved().pendingRestore?.expectedSignatureHex=="signer") {
            "reconciled backup did not complete its sibling: ${repo.saved()}"
        }
    }
    private suspend fun frozenUniqueMissingFile(signer:String) {
        val provider=pin.repoUrl
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk", trustedSignatureHex="other")
        val settings=frozenRenameSettings(wanted)
        repo.seed(local,"prior:signer")
        check(localApk().delete())
        repo.assets=listOf("plugin-1.1.apk")
        repo.downloadedSigner=signer
        repo.apply(settings)
        val rows=repo.sourceStates.value.values.map { it.entry }.sortedBy { it.id }
        if (signer=="other") {
            check(repo.downloads==listOf("plugin-1.1.apk")) { "matching backup signer was rejected: ${repo.downloads}" }
            val original=rows.single { it.id==local.id }
            val sibling=rows.single { it.id!=local.id }
            check(original.versionKey==local.versionKey && original.trustedSignatureHex=="signer" &&
                original.pendingRestore==null) { "local approval was not preserved: $original" }
            check(sibling.versionKey==wanted.versionKey && sibling.trustedSignatureHex==null &&
                sibling.pendingRestore?.expectedSignatureHex=="other" &&
                repo.sourceStates.value.getValue(sibling.id).state is State.Untrusted) {
                "backup sibling was not restored unapproved: $sibling"
            }
        } else {
            val original=rows.single()
            check(original.id==local.id && original.trustedSignatureHex=="signer" &&
                original.pendingRestore?.expectedSignatureHex=="other" &&
                original.pendingRestore?.approvedVersionKey==local.versionKey) {
                "displaced local signer installed or mutated the backup sibling: $original"
            }
        }
    }
    @Test fun frozenUniqueMissingApprovedFileUsesOtherBackupSigner()=runBlocking { frozenUniqueMissingFile("other") }
    @Test fun frozenUniqueMissingApprovedFileRejectsLocalSigner()=runBlocking { frozenUniqueMissingFile("signer") }

    private suspend fun reExportedPendingRestore(workingAuto:Boolean, workingPrerelease:Boolean,
        requestedAuto:Boolean, requestedLatest:Boolean, requestedPrerelease:Boolean) {
        val working=pin.copy(autoUpdate=workingAuto, prerelease=workingPrerelease,
            pendingRestore=PendingDownloaderRestore(
                expectedSignatureHex="signer", requestedVersionKey="v2:plugin-1.1.apk",
                requestedAutoUpdate=requestedAuto, requestedLatest=requestedLatest,
                requestedPrerelease=requestedPrerelease))
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(working)
        val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
        val settings=json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        val offline=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        offline.connected=false
        offline.apply(settings)
        val saved=offline.saved()
        check(saved.autoUpdate==requestedAuto && saved.latest==requestedLatest &&
            saved.prerelease==requestedPrerelease) { "re-exported restore lost requested policy: $saved" }
        check(saved.pendingRestore?.requestedAutoUpdate==requestedAuto &&
            saved.pendingRestore?.requestedLatest==requestedLatest &&
            saved.pendingRestore?.requestedPrerelease==requestedPrerelease) {
            "fresh pending row dropped requested settings: $saved"
        }
        val online=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        online.connected=true
        online.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        online.downloadedSigner="signer"
        online.apply(settings)
        check(online.downloads==listOf("plugin-1.1.apk")) {
            "re-exported restore downloaded wrong asset: ${online.downloads}"
        }
        if (!requestedAuto) {
            check(online.requests==listOf("v2")) {
                "re-exported pinned restore fetched wrong channel: ${online.requests}"
            }
        } else {
            check("v2" !in online.requests) {
                "re-exported automatic restore stayed pinned: ${online.requests}"
            }
        }
    }
    @Test fun reExportedPendingRestoreKeepsPinnedPolicy()=runBlocking {
        reExportedPendingRestore(true,true,false,false,false)
    }
    @Test fun reExportedPendingRestoreKeepsAutomaticPolicy()=runBlocking {
        reExportedPendingRestore(false,false,true,false,false)
    }
    @Test fun frozenUniqueMissingApprovedFileAutoUpdateRetainsLocal()=runBlocking {
        val local=pin.copy(repoUrl=pin.repoUrl)
        val wanted=pin.copy(repoUrl=pin.repoUrl, versionKey="v2:plugin-1.1.apk",
            trustedSignatureHex="other", autoUpdate=true)
        val settings=frozenRenameSettings(wanted)
        repo.seed(local,"prior:signer")
        check(localApk().delete())
        repo.assets=listOf("plugin-1.1.apk")
        repo.downloadedSigner="other"
        repo.apply(settings)
        check(repo.downloads==listOf("plugin-1.1.apk"))
        val rows=repo.sourceStates.value.values.map { it.entry }
        val original=rows.single { it.id==local.id }
        val sibling=rows.single { it.id!=local.id }
        check(original.versionKey==local.versionKey && original.trustedSignatureHex=="signer" &&
            original.pendingRestore==null) { "autoUpdate dropped retained local approval: $original" }
        check(sibling.versionKey==wanted.versionKey && sibling.trustedSignatureHex==null &&
            sibling.autoUpdate && repo.sourceStates.value.getValue(sibling.id).state is State.Untrusted) {
            "autoUpdate sibling was not retained unapproved: $sibling"
        }
    }
    @Test fun frozenUniqueMissingApprovedFileMultiChoiceRetainsLocal()=runBlocking {
        val local=pin.copy(repoUrl=pin.repoUrl)
        val wanted=pin.copy(repoUrl=pin.repoUrl, versionKey="v2:plugin-1.1.apk",
            trustedSignatureHex="other")
        val settings=frozenRenameSettings(wanted)
        repo.seed(local,"prior:signer")
        check(localApk().delete())
        repo.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        repo.downloadedSigner="other"
        repo.apply(settings)
        check(repo.downloads==listOf("plugin-1.1.apk"))
        val rows=repo.sourceStates.value.values.map { it.entry }
        val original=rows.single { it.id==local.id }
        val sibling=rows.single { it.id!=local.id }
        check(original.versionKey==local.versionKey && original.trustedSignatureHex=="signer" &&
            original.pendingRestore==null) { "multi-choice restore replaced local approval: $original" }
        check(sibling.versionKey==wanted.versionKey && sibling.trustedSignatureHex==null &&
            sibling.pendingRestore?.expectedSignatureHex=="other" &&
            repo.sourceStates.value.getValue(sibling.id).state is State.Untrusted) {
            "multi-choice backup sibling was not restored unapproved: $sibling"
        }
    }
    @Test fun freshBackupRemovesStalePendingHelperConstraint()=runBlocking {
        val local=pin.copy(repoUrl=pin.repoUrl, pendingRestore=PendingDownloaderRestore(
            expectedSignatureHex="signer", expectHelper=true,
            approvedFilename="plugin-1.0.apk", approvedVersionKey="v1:plugin-1.0.apk"))
        repo.rememberWithoutApks(local)
        val wanted=pin.copy(repoUrl=pin.repoUrl, versionKey="v2:plugin-1.1.apk",
            trustedSignatureHex="signer")
        repo.assets=listOf("plugin-1.1.apk")
        repo.downloadedSigner="signer"
        repo.import(wanted)
        check(repo.downloads==listOf("plugin-1.1.apk"))
        val saved=repo.saved()
        check(saved.versionKey==wanted.versionKey && saved.trustedSignatureHex=="signer" &&
            saved.pendingRestore?.expectHelper!=true) { "stale helper constraint survived: $saved" }
        check(repo.sourceStates.value.values.single().state is State.Loaded) {
            "ordinary backup rejected by stale helper requirement: $saved"
        }
    }
    @Test fun offlineRestoreRecordsEveryPendingChoice()=runBlocking {
        val localA=pin.copy(id="a", assetSelector="plugin")
        val localB=pin.copy(id="b", assetSelector="other", versionKey="v1:other-1.0.apk")
        repo.rememberWithoutApks(localA,localB)
        for (local in listOf(localA,localB)) {
            val file=repo.managedSourceRoot.resolve(local.id).resolve("downloader.apk")
            file.parentFile.mkdirs(); file.writeText("prior:signer")
        }
        val wantedA=localA.copy(versionKey="v2:plugin-1.1.apk")
        val wantedB=localB.copy(versionKey="v2:other-1.1.apk")
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(wantedA,wantedB)
        val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
        val settings=json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        repo.connected=false
        repo.apply(settings)
        val states=repo.sourceStates.value
        for ((id,key) in listOf(localA.id to wantedA.versionKey, localB.id to wantedB.versionKey)) {
            val entry=states.getValue(id).entry
            check(entry.pendingRestore?.requestedVersionKey==key &&
                entry.pendingRestore?.expectedSignatureHex=="signer") {
                "offline restore skipped pending source $id: $entry"
            }
            val file=repo.managedSourceRoot.resolve(id).resolve("downloader.apk")
            check(file.readText()=="prior:signer") { "offline restore damaged $id" }
        }
    }

    @Test fun freshReExportedRestoreUsesUserPolicy()=runBlocking {
        val working=pin.copy(autoUpdate=true, prerelease=true,
            pendingRestore=PendingDownloaderRestore(expectedSignatureHex="signer",
                requestedVersionKey="v2:plugin-1.1.apk", requestedAutoUpdate=false,
                requestedLatest=false, requestedPrerelease=false))
        val origin=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        origin.rememberWithoutApks(working)
        val backup=managerSettingsBackup(Context,origin.prefs,PatchBundleRepository)
        val settings=json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup)).settings
        val offline=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        offline.connected=false
        offline.apply(settings)
        val fresh=offline.saved()
        check(!fresh.autoUpdate && !fresh.latest && !fresh.prerelease &&
            fresh.pendingRestore?.requestedVersionKey==null) { "fresh restore policy was not applied: $fresh" }
        offline.setSourceAutoUpdate(fresh.id,true)
        offline.setSourceLatest(fresh.id,true)
        offline.setSourcePrerelease(fresh.id,true)
        val toggled=offline.saved()
        check(toggled.autoUpdate && toggled.latest && toggled.prerelease)
        val backup2=managerSettingsBackup(Context,offline.prefs,PatchBundleRepository)
        val settings2=json.decodeFromString<ManagerSettingsExportFile>(json.encodeToString(backup2)).settings
        val dest=Repository(File(app.cacheDir,UUID.randomUUID().toString()))
        dest.connected=true
        dest.assets=listOf("plugin-1.0.apk","plugin-1.1.apk")
        dest.downloadedSigner="signer"
        dest.apply(settings2)
        check(dest.downloads==listOf("plugin-1.1.apk"))
        check("v2" !in dest.requests) { "re-exported toggled restore stayed pinned: ${dest.requests}" }
        val restored=dest.saved()
        check(restored.autoUpdate && restored.latest && restored.prerelease) {
            "re-export reverted user policy: $restored"
        }
    }
    @Test fun freshOrdinaryBackupClearsPresentHelperPendingConstraint()=runBlocking {
        val restored=pin.copy(id="restored", versionKey="v2:plugin-1.1.apk",
            trustedSignatureHex=null, trustedAsHelperApp=false,
            pendingRestore=PendingDownloaderRestore(expectedSignatureHex="signer", expectHelper=true))
        repo.rememberWithoutApks(restored)
        val file=repo.managedSourceRoot.resolve(restored.id).resolve("downloader.apk")
        file.parentFile.mkdirs(); file.writeText("helper:signer")
        repo.reload()
        val wanted=restored.copy(trustedSignatureHex="signer", trustedAsHelperApp=false, pendingRestore=null)
        repo.connected=false
        repo.import(wanted)
        val reconciled=repo.saved()
        check(reconciled.pendingRestore?.expectHelper==false &&
            reconciled.pendingRestore?.expectedSignatureHex=="signer") {
            "fresh ordinary backup kept stale helper constraint: $reconciled"
        }
        repo.connected=true
        repo.assets=listOf("plugin-1.1.apk")
        repo.downloadedSigner="signer"
        repo.downloadedPackage=null
        val count=repo.importSourcesFromUrl("${pin.repoUrl}/releases/download/v2/plugin-1.1.apk")
        check(count==1 && repo.saved().pendingRestore?.expectHelper==false) {
            "ordinary plugin reimport still required helper: ${repo.saved()}"
        }
        check(repo.managedSourceRoot.resolve(restored.id).resolve("downloader.apk").readText()=="plugin:signer")
    }

    private suspend fun freshOrdinaryClearsMissingHelper(corrupt:Boolean) {
        val restored=pin.copy(id="restored", versionKey="v2:plugin-1.1.apk",
            trustedSignatureHex=null, trustedAsHelperApp=false,
            pendingRestore=PendingDownloaderRestore(expectedSignatureHex="signer", expectHelper=true))
        repo.rememberWithoutApks(restored)
        if (corrupt) {
            val file=repo.managedSourceRoot.resolve(restored.id).resolve("downloader.apk")
            file.parentFile.mkdirs(); file.writeText("")
        }
        repo.reload()
        val wanted=restored.copy(trustedSignatureHex="signer", trustedAsHelperApp=false, pendingRestore=null)
        repo.connected=true
        repo.assets=listOf("plugin-1.1.apk")
        repo.downloadedSigner="signer"
        repo.downloadedPackage=null
        repo.import(wanted)
        val saved=repo.saved()
        check(saved.versionKey==wanted.versionKey && saved.pendingRestore?.expectHelper==false &&
            saved.pendingRestore?.expectedSignatureHex=="signer") {
            "missing helper row kept stale constraint: $saved"
        }
        val file=repo.managedSourceRoot.resolve(restored.id).resolve("downloader.apk")
        check(file.readText()=="plugin:signer") { "ordinary backup did not replace missing helper row" }
    }
    @Test fun freshOrdinaryBackupClearsMissingHelperPendingConstraint()=runBlocking {
        freshOrdinaryClearsMissingHelper(false)
    }
    @Test fun freshOrdinaryBackupClearsCorruptHelperPendingConstraint()=runBlocking {
        freshOrdinaryClearsMissingHelper(true)
    }
    @Test fun explicitUrlImportOverridesFrozenPendingChoice()=runBlocking {
        val provider=pin.repoUrl
        val local=pin.copy(repoUrl=provider)
        val wanted=pin.copy(repoUrl=provider, versionKey="v2:plugin-1.1.apk", trustedSignatureHex="signer")
        val settings=frozenRenameSettings(wanted)
        repo.seed(local,"prior:signer")
        repo.connected=false
        repo.assets=listOf("plugin-1.1.apk")
        repo.apply(settings)
        val current=reopen(); current.reload()
        check(current.saved().pendingRestore?.requestedVersionKey==wanted.versionKey)
        current.connected=true
        current.assets=listOf("plugin-1.1.apk")
        current.downloadedSigner="signer"
        val count=current.importSourcesFromUrl("${provider}/releases/download/v3/plugin-1.1.apk")
        check(count==1 && current.downloads==listOf("plugin-1.1.apk")) {
            "explicit URL import was blocked by the frozen pending choice"
        }
        val saved=current.saved()
        check(saved.versionKey=="v3:plugin-1.1.apk" && saved.trustedSignatureHex=="signer") {
            "explicit URL import did not replace the frozen source: $saved"
        }
    }

    @Test fun offlineFrozenRequestKeepsRetainedLink()=runBlocking {
        val provider=pin.repoUrl
        val retained=pin.copy(id="restored", repoUrl=provider, versionKey="v2:plugin-1.1.apk",
            trustedSignatureHex="signer", autoUpdate=false, latest=false, prerelease=false,
            pendingRestore=PendingDownloaderRestore(retainedSiblingId="removed-local"))
        repo.seed(retained,"plugin:signer")
        val wanted=pin.copy(repoUrl=provider, versionKey="v3:plugin-1.2.apk",
            trustedSignatureHex="signer", autoUpdate=false, latest=false, prerelease=false)
        val settings=frozenRenameSettings(wanted)
        repo.connected=false
        repo.apply(settings)
        val current=reopen(); current.reload()
        val saved=current.saved()
        check(saved.id==retained.id && saved.versionKey==retained.versionKey &&
            saved.pendingRestore?.requestedVersionKey==wanted.versionKey &&
            saved.pendingRestore?.retainedSiblingId=="removed-local") {
            "offline frozen request lost retained link or choice: $saved"
        }
    }

}
'''
versions = tomllib.loads((ROOT / "gradle/libs.versions.toml").read_text())["versions"]
artifact, cp = env["artifact"], env["cp"]
plugin = artifact("org.jetbrains.kotlin", "kotlin-serialization-compiler-plugin-embeddable", versions["kotlin"])
deps = env["deps"] + [artifact("org.jetbrains.kotlinx", f"kotlinx-serialization-{name}-jvm", versions["serialization"])
                      for name in ("core", "json")]
deps += [artifact("io.ktor", f"ktor-{name}-jvm", versions["ktor"]) for name in ("http", "utils", "io")]
deps += [artifact("org.slf4j", "slf4j-api", "2.0.18"),
         artifact("org.jetbrains.kotlinx", "kotlinx-io-core-jvm", "0.9.0"),
         artifact("org.jetbrains.kotlinx", "kotlinx-io-bytestring-jvm", "0.9.0")]
scratch = ROOT / "build/downloader-restore"
scratch.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(prefix="fixture-", dir=scratch) as directory:
    work = Path(directory)
    source = work / "Test.kt"
    source.write_text(fixture, encoding="utf-8")
    loaded = work / "Loaded.kt"
    loaded.write_text("package app.universal.patch.manager.network.downloader\nclass LoadedDownloaderPlugin\n")
    inputs = [BASE / "network/downloader/DownloaderPluginSourceState.kt", BASE / "network/dto/GitHubRelease.kt",
              BASE / "network/downloader/DownloaderCatalogItem.kt", BASE / "network/utils/APIResponse.kt",
              BASE / "network/api/RepositoryReleasePages.kt",
              BASE / "network/runtime/RuntimeDownloadProgress.kt", source, loaded]
    java = [str(env["JAVA"]), f"-Djava.io.tmpdir={work}"]
    classes = work / "classes"
    subprocess.run(java + ["-cp", cp(env["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-no-stdlib", "-no-reflect", "-jvm-target", "17", f"-Xplugin={plugin}", "-classpath", cp(deps),
        "-d", str(classes), *map(str, inputs)], check=True, timeout=120)
    try:
        result = subprocess.run(java + [f"-Dfixtures={work / 'fixtures'}", "-cp", cp([classes] + deps),
            "org.junit.runner.JUnitCore", "fixture.RestoreTest"], timeout=45)
        raise SystemExit(result.returncode)
    finally:
        for apk in work.rglob("*.apk"):
            apk.chmod(0o600)
