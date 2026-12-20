"""Exercise the production catalog ViewModel through refresh, retry and background imports."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
BASE = ROOT / "app/src/main/java/app/universal/patch/manager"
helper = ROOT / "app/src/test/scripts/bundle-ui-issues-test.py"
env = {"__file__": str(helper)}
exec(helper.read_text(encoding="utf-8").split('(ROOT / "build").mkdir', 1)[0], env)
# Feed the real provider grouping and asset IDs to the ViewModel, including filtered sibling groups.
repo = (BASE / "domain/repository/DownloaderPluginRepository.kt").read_text(encoding="utf-8")
assets = repo[repo.index("    suspend fun catalogAssets("):repo.index("    fun catalogSource(")]
assets += repo[repo.index("    private fun isSupportedDownloaderAsset("):repo.index("    private enum class SourceUpdateMode")]
assets += repo[repo.index("        val VERSION_SUFFIX_REGEX"):repo.index("        val GITHUB_URL_REGEX")]
files = {
    "State.kt": """
package androidx.compose.runtime
import kotlin.reflect.KProperty
class State<T>(var value:T)
fun <T> mutableStateOf(value:T)=State(value)
operator fun <T> State<T>.getValue(receiver:Any?,property:KProperty<*>)=value
operator fun <T> State<T>.setValue(receiver:Any?,property:KProperty<*>,next:T) { value=next }
""",
    "Lifecycle.kt": """
package androidx.lifecycle
import kotlinx.coroutines.*
open class ViewModel { val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined) }
val ViewModel.viewModelScope:CoroutineScope get()=scope
""",
    "Platform.kt": """
package android.net
data class Uri(val value:String)
""",
    "PM.kt": """
package app.universal.patch.manager.util
class App { fun getString(id:Int)="error-$id" }
class PM { val application=App() }
""",
    "R.kt": """
package app.universal.patch.manager
object R { object string {
 const val downloader_catalog_load_failed=1
 const val runtime_progress_preparing=2
 const val downloader_catalog_import_failed=3
 const val downloader_catalog_importing_file=4
 const val downloader_file_import_failed=5
 const val downloader_catalog_partial=6
} }
""",
    "Source.kt": """
package app.universal.patch.manager.network.downloader
data class Entry(val versionKey:String?)
data class DownloaderPluginSourceState(val entry:Entry,val state:State) {
 sealed interface State {
  data object Missing:State
  data object Failed:State
  data object Untrusted:State
 }
}
""",
    "Repository.kt": """
package app.universal.patch.manager.domain.repository
import android.net.Uri
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import app.universal.patch.manager.network.downloader.*
import app.universal.patch.manager.network.runtime.*
data class GitHubAsset(val name:String,val downloadUrl:String,val size:Long?=null)
data class GitHubRelease(val tagName:String,val assets:List<GitHubAsset>)
data class Pending(val requestedVersionKey:String?)
data class Saved(val repoUrl:String,val assetSelector:String,val versionKey:String?,val pendingRestore:Pending?=null)
class Provider(val release:GitHubRelease,val saved:List<Saved>) {
 val tag="fixture"
 object Log { fun w(tag:String,message:String,error:Throwable) {} }
 fun latestImportReleaseFor(repo:String)=release
 fun readSourceEntries()=saved
 fun downloaderRepositoryKey(url:String)=url.lowercase()
 fun String.toDownloaderMainName()=this
""" + assets + """
}
class DownloaderPluginRepository {
 val sourceStates=MutableStateFlow(emptyMap<String,DownloaderPluginSourceState>())
 var catalog=emptyList<DownloaderCatalogItem>()
 var failRefresh=false
 val unavailableProviders=mutableSetOf<String>()
 val failures=mutableSetOf<String>()
 val attempts=mutableListOf<String>()
 val repairs=mutableListOf<String>()
 var gate:CompletableDeferred<Unit>?=null
 suspend fun reload() {}
 suspend fun catalogAssets(onProviderFailure:((String)->Unit)?=null):List<DownloaderCatalogItem> {
  if(failRefresh) error("offline")
  unavailableProviders.forEach { onProviderFailure?.invoke(it) }
  return catalog.filterNot { it.repoUrl in unavailableProviders }
 }
 fun catalogSource(item:DownloaderCatalogItem,sources:Map<String,DownloaderPluginSourceState>)=sources[item.id]
 suspend fun getManagedSourceApk(id:String):File?=null
 suspend fun importSourcesFromUrl(url:String,onProgress:(RuntimeDownloadProgress)->Unit) {
  attempts.add(url)
  gate?.await()
  if(url in failures) error("download failed")
  val item=catalog.single { it.downloadUrl==url }
  onProgress(RuntimeDownloadProgress(item.id,item.name,RuntimeDownloadStage.DOWNLOADING,50,100))
  sourceStates.value=sourceStates.value+(item.id to
   DownloaderPluginSourceState(Entry(item.versionKey,item.id),DownloaderPluginSourceState.State.Untrusted))
 }
 suspend fun repairSource(id:String,onProgress:((RuntimeDownloadProgress)->Unit)?=null) {
  attempts.add("url-"+id)
  repairs.add(id)
  gate?.await()
  val source=sourceStates.value.getValue(id)
  sourceStates.value=sourceStates.value+(id to source.copy(state=DownloaderPluginSourceState.State.Untrusted))
 }
 suspend fun importSourceFile(uri:Uri) { gate?.await() }
}
""",
    "Test.kt": """
import kotlinx.coroutines.*
import app.universal.patch.manager.domain.repository.*
import app.universal.patch.manager.network.downloader.*
import app.universal.patch.manager.ui.viewmodel.*
import app.universal.patch.manager.util.*
fun main()=runBlocking {
 val repo=DownloaderPluginRepository()
 fun item(id:String,version:String="v1")=DownloaderCatalogItem(
  id,id,version,"repo-"+id,id,"url-"+id,version,100L)
 repo.catalog=listOf(item("a"),item("b"))
 val vm=DownloaderCatalogViewModel(repo,PM())
 vm.select("a",true); vm.select("b",true)
 repo.failures.add("url-b")
 vm.downloadSelected().join()
 check(vm.selectedIds==setOf("a","b")) { "Successful downloads must stay selected" }
 check(vm.isDownloaded(repo.catalog[0],repo.sourceStates.value))
 check(!vm.isDownloaded(repo.catalog[1],repo.sourceStates.value))
 check(vm.importError!=null && vm.currentDownload==null && vm.progress==null)
 repo.failures.clear()
 vm.downloadSelected().join()
 check(repo.attempts==listOf("url-a","url-b","url-b")) { "Retry must skip successful imports" }
 check(vm.importError==null && repo.catalog.all { vm.isDownloaded(it,repo.sourceStates.value) })
 println("PASS: selections survive success/failure; retry imports only unfinished items")

 repo.unavailableProviders.add("repo-b")
 vm.refresh().join()
 check(vm.warning!=null && vm.catalog.map { it.id }==listOf("a","b"))
 check(vm.selectedIds==setOf("a","b")) { "Partial outages must preserve selections" }
 repo.unavailableProviders.clear()
 vm.refresh().join()
 check(vm.warning==null)
 println("PASS: partial provider outages retain entries, order and selections")

 repo.failRefresh=true
 vm.refresh().join()
 check(vm.warning!=null && vm.catalog.size==2 && vm.selectedIds==setOf("a","b"))
 repo.failRefresh=false
 repo.catalog=listOf(item("a","v2"),item("b"))
 vm.refresh().join()
 check(vm.selectedIds==setOf("a","b") && vm.warning==null)
 check(vm.isDownloaded(repo.catalog[0],repo.sourceStates.value))
 println("PASS: failed refresh retains catalog; stable selection survives release changes")

 val attemptsBeforeExisting=repo.attempts.size
 repo.sourceStates.value=repo.sourceStates.value+("a" to
  DownloaderPluginSourceState(Entry("v3-dev.1","a"),DownloaderPluginSourceState.State.Untrusted))
 vm.downloadSelected().join()
 check(repo.attempts.size==attemptsBeforeExisting) {
  "Catalog import must not replace an existing prerelease with a stable release"
 }
 check(repo.sourceStates.value["a"]!!.entry.versionKey=="v3-dev.1")
 println("PASS: existing prereleases are preserved instead of silently replaced")

 repo.sourceStates.value=repo.sourceStates.value+("a" to
  DownloaderPluginSourceState(Entry("v3-dev.1","a"),DownloaderPluginSourceState.State.Missing))
 check(!vm.isDownloaded(repo.catalog[0],repo.sourceStates.value))
 repo.gate=CompletableDeferred()
 val job=vm.downloadSelected()
 check(vm.currentDownload!=null)
 vm.select("a",false)
 check("a" in vm.selectedIds)
 vm.downloadSelected().join()
 val count=repo.attempts.size
 repo.gate!!.complete(Unit)
 job.join()
 check(vm.currentDownload==null && vm.isDownloaded(repo.catalog[0],repo.sourceStates.value))
 check(repo.repairs==listOf("a") && repo.sourceStates.value["a"]!!.entry.versionKey=="v3-dev.1") {
  "Missing sources must be repaired through their existing release preferences"
 }
 check(repo.attempts.size==count) { "A second tap must not start another download" }
 println("PASS: ongoing imports retain their ViewModel state and reject duplicate actions")
 repo.catalog=listOf(item("a","v2"))
 vm.refresh().join()
 check(vm.catalog.map { it.id }==listOf("a") && vm.selectedIds==setOf("a"))
 println("PASS: successful refresh removes entries no longer provided")
 vm.scope.cancel()

 val provider="https://github.com/brosssh/revanced-manager-downloaders"
 suspend fun choices(tag:String,vararg versions:String):List<DownloaderCatalogItem> {
  val assets=versions.map { GitHubAsset("plugin-$it.apk","url-$it") }
  val saved=Saved(provider,"plugin",tag+":"+assets.first().name)
  return Provider(GitHubRelease(tag,assets),listOf(saved)).catalogAssets().filter { it.repoUrl==provider }
 }
 suspend fun refreshChoice(before:List<DownloaderCatalogItem>,after:List<DownloaderCatalogItem>,keep:Boolean) {
  val source=DownloaderPluginRepository()
  source.catalog=before
  val model=DownloaderCatalogViewModel(source,PM())
  model.select(before.single().id,true)
  source.catalog=after
  model.refresh().join()
  check(model.catalog==after && model.warning==null)
  check(model.selectedIds==if (keep) setOf(after.single().id) else emptySet<String>()) { "wrong selection after APK rename" }
  model.downloadSelected().join()
  check(source.attempts==if (keep) listOf(after.single().downloadUrl) else emptyList<String>())
  model.scope.cancel()
 }
 val old=choices("v1","1.0")
 val next=choices("v2","2.0")
 refreshChoice(old,choices("v1","1.1"),false)
 refreshChoice(old,choices("v2","2.0","2.1"),false)
 refreshChoice(choices("v1","1.0","1.1"),next,false)
 println("PASS: same-tag withdrawals and filtered selector collisions never inherit selection")
 refreshChoice(old,next,true)
 println("PASS: a unique renamed APK stays selected on a new tag and downloads its new URL")
}
"""
}
files["DownloaderCatalogViewModel.kt"] = (BASE / "ui/viewmodel/DownloaderCatalogViewModel.kt").read_text(encoding="utf-8")
files["DownloaderCatalogItem.kt"] = (BASE / "network/downloader/DownloaderCatalogItem.kt").read_text(encoding="utf-8")
files["RuntimeDownloadProgress.kt"] = (BASE / "network/runtime/RuntimeDownloadProgress.kt").read_text(encoding="utf-8")
# The platform source fixture only needs identity, while the production VM exposes the source id for APK lookup.
files["Source.kt"] = files["Source.kt"].replace("data class Entry(val versionKey:String?)",
    'data class Entry(val versionKey:String?,val id:String="source")')
(ROOT / "build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="downloader-catalog-", dir=ROOT / "build") as directory:
    work = Path(directory)
    sources = []
    for name, content in files.items():
        source = work / name
        source.write_text(content, encoding="utf-8")
        sources.append(source)
    deps = env["deps"] + [env["artifact"]("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm")]
    cp = env["cp"]
    classes = work / "classes"
    subprocess.run(list(map(str, [env["JAVA"], "-cp", cp(env["compiler"]),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-jvm-target", "17",
        "-classpath", cp(deps), "-d", classes] + sources)), check=True, timeout=120)
    subprocess.run(list(map(str, [env["JAVA"], "-cp", cp([classes] + deps), "TestKt"])),
        check=True, timeout=45)
