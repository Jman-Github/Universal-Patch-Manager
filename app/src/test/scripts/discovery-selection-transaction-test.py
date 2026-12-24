"""Compile the production Discovery selection transaction and verify failure/cancellation recovery."""
from pathlib import Path
import subprocess
import tempfile
ROOT = Path(__file__).resolve().parents[4]
namespace = {"__file__": str(Path(__file__).with_name("bundle-ui-issues-test.py"))}
exec(Path(namespace["__file__"]).read_text().split('(ROOT / "build").mkdir')[0], namespace)
compiler, deps, JAVA, cp = (namespace[key] for key in ("compiler", "deps", "JAVA", "cp"))
deps += [namespace["artifact"]("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2")]
source = (ROOT / "app/src/main/java/app/universal/patch/manager/domain/repository/PatchBundleRepository.kt").read_text(encoding="utf-8")
hydration = source[source.index("                val registrySource = if (legacy != null)"):
                   source.index("                if (legacy == null && (registrySource")]
method = source[source.index("    private suspend fun updateDiscoveryReleaseSelection("):source.index("    suspend fun createLocal(")]
update = source[source.index("    private suspend fun updateDb("):source.index("    suspend fun reset()")]
rename = source[source.index("    enum class DisplayNameUpdateResult"):source.index("    suspend fun updateRemoteEndpoint(")]
dispatch = source[source.index("    private suspend inline fun dispatchAction("):
                  source.index("    private suspend inline fun <T> withTrackedReload(")]
start = source.index("            val updatedUids = updated.keys.mapTo")
commit = source[start:source.index("        } finally {", start)].replace("changelogStore(src.uid).clear()", "changelogStore(src.uid).clear(); clears++")
base = ROOT / "app/src/main/java/app/universal/patch/manager"
create = source[source.index("    suspend fun createRemote("):source.index("    suspend fun createRemoteFromDiscovery(")]
vm = (base / "ui/viewmodel/ImportExportViewModel.kt").read_text(encoding="utf-8")
start_import = vm.index("                    val pendingEnabledUpdates =", vm.index("private suspend fun importPatchBundleExportFile("))
handoff = vm[start_import:vm.index("                    val importedUids", start_import)].replace("PatchBundleRepository.", "Repository.")
restore = source[source.index("    suspend fun JsonPatchBundle.restoreRepositorySettings("):source.index("    suspend fun JsonPatchBundle.setVersionSelection(")]
history = source[source.index("    private suspend fun isCurrentHistory("):source.index("    suspend fun restoreChangelogHistory(")]
history += source[source.index("    private suspend fun mergeChangelogHistory("):source.index("    suspend fun synchronizeChangelogHistory(")]
history += source[source.index("    private fun mergeChangelogHistoryEntries("):source.index("    private suspend fun normalizedChangelogFetchLimit(")]
index = vm[vm.index("                    val savedSources =", vm.index("private suspend fun importPatchBundleExportFile(")):vm.index("                    val importedEndpoints =", vm.index("private suspend fun importPatchBundleExportFile("))]
conflicts = vm[vm.index("internal fun List<PatchBundleSnapshot>.conflictingBundleEndpoints("):vm.index("// The caller already matched the endpoint.")]

history += source[source.index("    suspend fun restoreChangelogHistory("):source.index("    suspend fun setChangelogHistory(")]
queue = source[source.index("    suspend fun updateNow("):source.index("    private suspend fun <T> withRemoteUpdateReservation(")]
remote_signature = source[source.index("    private suspend fun performRemoteUpdate("):source.index("        val progressStartedOrder = if (showProgress)", source.index("    private suspend fun performRemoteUpdate("))]
remote = (base / "domain/bundles/RemotePatchBundle.kt").read_text(encoding="utf-8")
files = (base / "domain/bundles/PatchBundleSource.kt").read_text(encoding="utf-8")
archive = files[files.index("    protected fun publishBundle("):files.index("    sealed interface State")]
download = remote[remote.index("    protected val installedArtifactUrlFile"):remote.index("    /**", remote.index("    protected val installedArtifactUrlFile"))]
targets = source[source.index("            // Prepare unpinned candidates"):]
targets = targets[:targets.index("            if (targets.isEmpty())")]
cleanup = source[source.index("            selectionOverrides.values.forEach"):].splitlines()[0]
notes = source[source.index("                        if (historyIdentity != null) {", source.index("results[bundle] = result")):source.index("                        onBundleUpdated?.invoke(", source.index("results[bundle] = result"))]
settings = (base / "ui/component/bundle/DiscoveryBundleReleaseSettings.kt").read_text(encoding="utf-8")
lookup = settings[settings.index("            val registry = "):settings.index("            val version = ")]
state = settings[settings.index("private data class DiscoveryReleaseState"):settings.index("internal suspend fun discoveryPickerSnapshot")]
load = settings[settings.index("    LaunchedEffect(source.uid"):settings.index("    val state = selection")]
apply = settings[settings.index("    fun apply(settings:"):settings.index("    pendingMetered?.let")]
stage = remote[remote.index("    private var selectionBaseline:"):remote.index("    override fun publishDownload(", remote.index("    private var selectionBaseline:"))]
helpers = [base / path for path in ("domain/bundles/BundleIconSource.kt", "domain/bundles/LegacyDiscoveryMigration.kt",
                                    "network/api/ExternalBundlesEndpoints.kt")]
helpers.append(base / "domain/repository/BundleUpdateNetworkPolicy.kt")
search = source[source.index("    suspend fun RemotePatchBundle.setAutoUpdate("):source.index("    /** Download a candidate first")]
manual = source[source.index("    private suspend fun checkManualUpdates("):]
manual = manual[:manual.index("        val snapshot = store.state.value")] + "        null\n    }"
migration = source[source.index("    private suspend fun migrateLegacyDiscoveryEndpoints("):source.index("    internal suspend fun downloadNetworkBlock(")]
publish = source[source.index("internal suspend fun RemotePatchBundle.hydrateDiscoveryMetadata("):source.index("internal suspend fun ExternalBundlesApi.lookupDiscoveryHydration(")]
toggles = settings[settings.index("    Toggle(R.string.repository_bundle_prereleases"):settings.index("    BundleListItem(headlineText = stringResource(R.string.bundle_select_version)")]
reload_start = source.index("    private suspend fun doReload(")
reload_body = source[reload_start:source.index("        val entityByUid", reload_start)]
artifact = namespace["artifact"]
plugin = artifact("org.jetbrains.kotlin", "kotlin-serialization-compiler-plugin-embeddable", namespace["kotlin"])
versions = namespace["tomllib"].loads((ROOT / "gradle/libs.versions.toml").read_text())["versions"]
deps += [artifact("org.jetbrains.kotlinx", f"kotlinx-serialization-{name}-jvm", versions["serialization"]) for name in ("core", "json")]
merge = (base / "domain/bundles/PatchBundleChangelogHistory.kt").read_text(encoding="utf-8")
store = (base / "domain/repository/BundleChangelogStore.kt").read_text(encoding="utf-8")
# Exercise real record decoding, restore, publisher filtering, merge and write. Metadata migration is simulated separately.
records = (store[store.index("internal class BundleChangelogStore("):store.index("    suspend fun prepareDiscoveryMigration(")] +
           '    private fun canResumeLegacyWrites(endpoint: String, record: Record): Boolean = error("Unexpected alias")\n' +
           '    private fun hydratedHistory(previous: String?, identity: String?, entries: List<PatchBundleChangelogEntry>) = emptyList<PatchBundleChangelogEntry>()\n' +
           '    private fun retiredJson(identity: String?) = false\n' + store[store.index("    fun write("):])
records += merge[merge.index("internal fun PatchBundleChangelogEntry.isSameRelease"):merge.index("internal fun GitHubRelease.")]
records += remote[remote.index("private fun String.discoveryRepositoryName()"):remote.index("private fun String.discoveryRepositoryKey()")]
records += remote[remote.index("private fun registryGitHubKey("):remote.index("private val githubReleasePage =")]
sidecar = (base / "domain/bundles/ExternalBundleMetadata.kt").read_text(encoding="utf-8")
# Keep file publication, icon updates and migration validation real. Adapt the fixture's integer directories.
metadata_store = sidecar[sidecar.index("@Serializable"):sidecar.index("@Serializable\ndata class ExternalBundleMetadata")] + sidecar[sidecar.index("object ExternalBundleMetadataStore {"):].rstrip()[:-1] + """
    fun forget() { migrations.clear(); owners.clear() }
    var writes = 0
    var metadata: String?
        get() = read(folder(1))?.downloadUrl
        set(value) {
            if (value == null) {
                folder(1).resolve(FILE_NAME).delete()
                read(folder(1))
                return
            }
            val forge = if (value == "foreign") "gitlab.com" else "github.com"
            val owner = if (value == "example") "example" else "group"
            write(folder(1), Metadata("https://$forge/$owner/patches", value, value == "candidate", ownerName = owner))
        }
    fun read(directory: Int) = read(folder(directory))
    fun retainsLegacySelection(directory: Int, uid: Int, endpoint: String, saved: Metadata?) =
        retainsLegacySelection(folder(directory), uid, endpoint, saved)
    fun write(directory: Int, value: Metadata) { writes++; write(folder(directory), value) }
    fun writeMigration(directory: Int, value: Metadata?, uid: Int, from: String, to: String) {
        writes++
        writeMigration(folder(directory), value, uid, from, to)
    }
    fun matchesMigration(directory: Int, uid: Int, from: String, to: String) = matchesMigration(folder(directory), uid, from, to)
    fun clear(directory: Int) = clear(folder(directory))
}
"""
harness = """
import app.universal.patch.manager.domain.repository.*
import app.universal.patch.manager.domain.bundles.*
import kotlinx.serialization.*
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.*
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import android.util.Log
import app.universal.patch.manager.util.tag
import app.universal.patch.manager.data.redux.*
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
typealias PatchBundleDownloadProgress = (Long, Long?) -> Unit
data class RepositoryBundleSettings(val latest: Boolean = false, val useLatest: Boolean = false,
    val usePrereleases: Boolean = false, val useSpecificVersion: Boolean = false, val selectedVersion: ReVancedAsset? = null)
typealias PatchBundleProperties = PatchBundleEntity
typealias PatchBundleSource = RemotePatchBundle
@kotlinx.serialization.Serializable
data class PatchBundleChangelogEntry(val version: String, val description: String,
    val publishedAtMillis: Long? = version.removePrefix("v").toLongOrNull(), val pageUrl: String? = null,
    val hasReleaseBody: Boolean = false, val gitLabNotesPublic: Boolean? = null)
fun writeBundleCacheFile(file: File, text: String, limit: Int) {
    historyWriteHook?.invoke(file, text)
    file.writeText(text)
}
var historyWriteHook: ((File, String) -> Unit)? = null
var productionHistoryIdentities = false
// RECORDS
class PatchBundle(path: String) { val manifestAttributes: PatchBundleEntity? = null }
data class Download(val versionSignature: String, val assetCreatedAtMillis: Long? = null, val changelogAsset: String? = "notes")
data class ReVancedAsset(val version: String, val downloadUrl: String = version)
fun File.sha256OrNull() = readBytes().toList()
object PatchBundleSignature {
    fun verify(candidate: File) = "signer"
    fun fingerprint(value: String) = value
}
fun folder(uid: Int) = File(System.getProperty("fixture"), uid.toString()).apply { mkdirs() }
fun archive(uid: Int, version: String): File = File.createTempFile("bundle-", ".tmp", folder(uid)).also { file ->
    ZipOutputStream(file.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("classes.dex"))
        zip.write(version.toByteArray())
    }
}
fun seed(uid: Int) {
    folder(uid).listFiles()!!.forEach { it.setWritable(true); check(it.delete()) }
    archive(uid, "v1").renameTo(folder(uid).resolve("patches.jar"))
    for (name in listOf("key", "release", "history", "installed_artifact_url", "pin")) folder(uid).resolve(name).writeText("old")
    folder(uid).resolve("pin").writeText("")
}
fun disk(uid: Int) = folder(uid).listFiles()!!.associate { it.name to it.readBytes().toList() }
fun installed(uid: Int, version: String): Boolean {
    val dir = folder(uid)
    val bytes = ZipFile(dir.resolve("patches.jar")).use { it.getInputStream(it.getEntry("classes.dex")).readBytes() }
    return bytes.decodeToString() == version && dir.resolve("pin").readText() == "signer" &&
        !dir.resolve("key").exists() && dir.resolve("release").readText() == version &&
        dir.resolve("history").readText() == version && dir.resolve("installed_artifact_url").readText() == "old" &&
        dir.listFiles()!!.none { it.extension in listOf("tmp", "bak") }
}
class JsonPatchBundle(uid: Int, endpoint: String, val repositorySettings: RepositoryBundleSettings) :
    RemotePatchBundle(uid, endpoint) {
    fun gitLabReleaseRecord(asset: ReVancedAsset) = asset.version
    val useSpecificVersion get() = repositorySettings.useSpecificVersion
    val selectedVersion get() = repositorySettings.selectedVersion
    fun withRepositorySettings(value: RepositoryBundleSettings) = JsonPatchBundle(uid, endpoint, value).also {
        it.searchUpdate = searchUpdate
        it.installedVersionSignature = installedVersionSignature
    }
}
object RepositoryBundleSettingsStore {
    const val FILE_NAME = "settings"
    fun read(directory: File) = read(directory.name.toInt())
    fun withSelection(directory: File, settings: RepositoryBundleSettings, publish: () -> Unit) {
        if (directory.name == "1") saved = settings
        publish()
    }
    private val file get() = folder(1).resolve(FILE_NAME)
    var saved: RepositoryBundleSettings
        get() {
            if (!file.exists()) return RepositoryBundleSettings(true)
            val fields = file.readText().split('|')
            return RepositoryBundleSettings(fields[0].toBoolean(), fields[1].toBoolean(), fields[2].toBoolean(),
                fields[3].toBoolean(), fields[4].takeIf { it.isNotEmpty() }?.let { ReVancedAsset(it, fields[5]) })
        }
        set(value) {
            file.writeText(listOf(value.latest, value.useLatest, value.usePrereleases, value.useSpecificVersion,
                value.selectedVersion?.version.orEmpty(), value.selectedVersion?.downloadUrl.orEmpty()).joinToString("|"))
        }
    fun read(uid: Int) = if (uid == 2) siblingSaved else saved
    var siblingSaved = RepositoryBundleSettings()
    var failWrite = false
    var attempts = 0
    fun write(uid: Int, value: RepositoryBundleSettings) {
        attempts++
        if (uid == 2) { siblingSaved = value; return }
        if (failWrite) throw IOException("settings")
        saved = value
    }
}
open class RemotePatchBundle(val uid: Int, val endpoint: String) {
    val directory = folder(uid)
    val patchesFile = directory.resolve("patches.jar")
    val patchesJarFile get() = patchesFile
    val installedRepositoryKey = directory.resolve("key")
    val installedGitLabReleaseFile = directory.resolve("release")
    val signingPin = directory.resolve("pin")
    val displayTitle get() = name
    val publishLock = Any()
    val STAGING_PREFIX = "bundle-"
    fun fetchLatestReleaseInfo(): String = error("missing asset")
    fun receive(version: String) {
        // Like Android, let a private directory replace an existing read-only file on Windows.
        if (File.separatorChar == '\\\\') patchesFile.setWritable(true)
        val asset = (this as? JsonPatchBundle)?.selectedVersion?.takeIf { isVersionPinned } ?: ReVancedAsset(version)
        publishDownload(archive(uid, asset.version), asset)
    }
    fun stagingFile() = File.createTempFile("bundle-", ".tmp", directory)
    fun <T> withPublicationLock(block: () -> T) = synchronized(publishLock, block)
    // ARCHIVE
    fun legacyPin(endpoint: String, settings: RepositoryBundleSettings) = JsonPatchBundle(uid, endpoint, settings).also {
        it.installedVersionSignature = installedVersionSignature
        it.searchUpdate = searchUpdate
        it.autoUpdate = autoUpdate
    }
    // DOWNLOAD
    val isVersionPinned get() = this is JsonPatchBundle && repositorySettings.useSpecificVersion
    val asRemoteOrNull get() = this
    val displayName: String? = null
    var autoUpdate = false
    var searchUpdate = false
    val bundleDirectory get() = uid
    val updatedAt: Long? = null
    val createdAt: Long? = null
    fun hasProvisionalHistoryIdentity() = false
    fun changelogHistoryIdentity(): String {
        if (!productionHistoryIdentities) return downloadSelectionKey
        return when (this) {
            is JsonPatchBundle -> "$endpoint|history|channel=" + when {
                repositorySettings.useLatest -> "LATEST"
                repositorySettings.usePrereleases -> "PRERELEASE"
                else -> "RELEASE"
            }
            is ExternalGraphqlPatchBundle -> {
                val saved = (this as ExternalGraphqlPatchBundle).metadata
                "$endpoint|history|owner=${saved.ownerName}|repo=${saved.repoName}|prerelease=${saved.isPrerelease}"
            }
            else -> endpoint
        }
    }
    var installedVersionSignature: String? = "v1"
    val downloadSelectionKey get() = if (this is JsonPatchBundle) "$endpoint|$repositorySettings" else endpoint
    val updatesAutomatically = false
    val enabled = true
    fun copy(displayName: String? = null, createdAt: Long? = null, updatedAt: Long? = null,
             searchUpdate: Boolean = this.searchUpdate, autoUpdate: Boolean = this.autoUpdate): RemotePatchBundle =
        (if (this is JsonPatchBundle) withRepositorySettings(repositorySettings) else ExternalGraphqlPatchBundle(uid, endpoint, (this as? ExternalGraphqlPatchBundle)?.metadata ?: ExternalBundleMetadataStore.read(uid) ?: Metadata(null, "missing")))
            .also { it.searchUpdate = searchUpdate; it.autoUpdate = autoUpdate }
    fun isManualUpdateEligible() = true
    fun canHaveUpdateBadge() = true
    protected var discoveryOwner = ExternalBundleMetadataStore.owner(directory)
    fun ownsDiscoveryMetadata() = discoveryOwner === ExternalBundleMetadataStore.owner(directory)
    val name = "Test"
}
class ExternalGraphqlPatchBundle(uid: Int, endpoint: String,
    var metadata: Metadata = ExternalBundleMetadataStore.read(uid) ?: Metadata(null, "missing")) : RemotePatchBundle(uid, endpoint) {
    fun preserveHistoryScope(value: Metadata?) {}
    private var deferSelectionWrite = false
    val staged get() = deferSelectionWrite
    // STAGE
}
object SourceInfo { fun from(endpoint: String) = endpoint }
data class PatchBundleEntity(val uid: Int = 1, val name: String = "Bundle", val displayName: String? = null,
    val versionHash: String? = "v1", val source: String = "old", val autoUpdate: Boolean = true,
    val searchUpdate: Boolean = true, val lastNotifiedVersion: String? = null, val enabled: Boolean = true,
    val sortOrder: Int = 0, val createdAt: Long? = null, val updatedAt: Long? = null)
class Dao {
    var props: PatchBundleEntity? = PatchBundleEntity()
    var siblingRow = PatchBundleEntity(uid = 2, source = "sibling", searchUpdate = false)
    var hasSibling = false
    var restoreFault = ""
    var reloadFault = ""
    var reloadCalls = 0
    var fallbackReads = 0
    suspend fun all(): List<PatchBundleEntity> {
        if (reloadFault.isNotEmpty() && (++reloadCalls == 1 || reloadFault == "persistent")) {
            check(props!!.source == targetUrl && ExternalBundleMetadataStore.metadata == "candidate")
            if (reloadFault == "newer") props = props!!.copy(source = "other", versionHash = "v3")
            if (reloadFault == "cancel") throw CancellationException("reload")
            throw IOException("reload")
        }
        if (restoreFault.startsWith("unpin") && failedReads >= 2) fallbackReads++
        if (restoreFault.startsWith("unpin unresolved") && injections > 0) {
            reloadCalls++
            throw IOException("unresolved")
        }
        if (restoreFault.startsWith("reload") && props?.versionHash == "v7" && ++reloadCalls == 1) {
            if (restoreFault == "reload cancel") throw CancellationException("reload")
            throw IOException("reload")
        }
        return listOfNotNull(props, siblingRow.takeIf { hasSibling })
    }
    var reads = 0
    var upserts = 0
    var injections = 0
    var fail = ""
    var renameAt = ""
    var failAfterSearch = false
    var readFaults = 0
    var failedReads = 0
    var conflictCheck: suspend () -> Unit = {}
    suspend fun hasDisplayNameConflict(uid: Int, name: String): Boolean {
        conflictCheck()
        return false
    }
    private suspend fun checkpoint(stage: String) {
        check(!Thread.holdsLock(ExternalBundleMetadataStore) && !Thread.holdsLock(RepositoryBundleSettingsStore))
        yield()
        if (stage != fail) return
        injections++
        if (stage == "cancel") throw CancellationException(stage)
        throw java.io.IOException(stage)
    }
    suspend fun getProps(uid: Int): PatchBundleEntity? {
        if (uid == 2) return siblingRow
        if (++reads == 2 && fail == "missing") {
            injections++
            props = null
        }
        if (reads == 3) checkpoint("read")
        if (injections > 0 && failedReads < readFaults) {
            failedReads++
            check(currentCoroutineContext().isActive)
            throw java.io.IOException("durable read")
        }
        return props
    }
    suspend fun upsert(row: PatchBundleEntity) {
        if (row.uid == 2) {
            if (restoreFault == "second source" && row.versionHash == "v3") {
                injections++
                throw IOException("second source")
            }
            siblingRow = row
            return
        }
        if (restoreFault.startsWith("unpin migration") && row.source != props!!.source) {
            check(row.versionHash == "v7" && ExternalBundleMetadataStore.metadata == null &&
                RepositoryBundleSettingsStore.saved.useSpecificVersion)
            injections++
            if (restoreFault.endsWith("cancel")) throw CancellationException("migration")
            throw IOException("migration")
        }
        if (row.versionHash == "v7" && restoreFault.endsWith("upsert")) {
            injections++
            if (restoreFault == "cancel upsert") throw CancellationException("upsert")
            throw IOException("upsert")
        }
        upserts++
        checkpoint("upsert")
        checkpoint("cancel")
        if (failAfterSearch && row.searchUpdate && props?.searchUpdate == false) readFaults++
        props = row
    }
    suspend fun withTransaction(block: suspend () -> Unit) {
        if (renameAt == "before") props = props!!.copy(displayName = "Renamed")
        val before = props
        try {
            block()
            if (restoreFault.contains("commit ") || restoreFault in listOf("newer archive", "unpin newer writer")) {
                check(props!!.versionHash == "v7" && folder(1).resolve("history").readText() == "old")
                check(!folder(1).resolve("key").exists() && folder(1).resolve("pin").readText() == "signer")
                injections++
                if (restoreFault in listOf("newer archive", "unpin newer writer")) {
                    if (restoreFault == "unpin newer writer") {
                        ExternalBundleMetadataStore.clear(1)
                        ExternalBundleMetadataStore.metadata = "foreign"
                    }
                    val target = folder(1).resolve("patches.jar")
                    target.setWritable(true)
                    Files.move(archive(1, "v9").toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    folder(1).resolve("release").writeText("v9")
                    RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
                }
                if (restoreFault.endsWith("cancel")) throw CancellationException("commit")
                throw IOException("commit")
            }
            if (fail == "commit") check(ExternalBundleMetadataStore.metadata == "candidate" && props!!.source != before!!.source)
            if (fail == "cancelCommit") {
                injections++
                throw CancellationException("cancelCommit")
            }
            checkpoint("commit")
        } catch (error: Throwable) {
            props = when (renameAt) {
                "rollback" -> before!!.copy(displayName = "Renamed")
                "newer" -> before!!.copy(versionHash = "v3", displayName = "Renamed")
                else -> before
            }
            throw error
        }
        if (renameAt == "afterCommit") props = props!!.copy(source = "other", versionHash = "v3")
        if (restoreFault.endsWith("late")) {
            injections++
            throw CancellationException("late")
        }
        if (fail == "cancelAfterCommit") {
            injections++
            throw CancellationException(fail)
        }
        checkpoint("committed")
    }
}
// SIDECAR
class Preference { suspend fun get() = false }
class Preferences { val allowMeteredUpdates = Preference() }
data class RemoteUpdateResult(val updated: Boolean = false, val error: String? = null)
object R { object string {
    const val repository_bundle_prereleases = 5
    const val repository_bundle_prereleases_description = 6
    const val repository_bundle_latest = 7
    const val repository_bundle_latest_description = 8
    const val bundle_use_specific_version = 9
    const val bundle_use_specific_version_description = 10
    const val patch_bundle_download_title = 11
    const val bundle_update_offline = 4
    const val patches_download_fail = 1
    const val patches_name_fallback = 1001
    const val patches_update_success = 2
    const val patch_bundle_discovery_error = 3
} }
private val originalUrl = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST,
    "https://github.com/group/patches", false)!!
private val targetUrl = originalUrl.replace("channel=stable", "channel=prerelease")
class Repository(scope: CoroutineScope, val original: String = originalUrl, val target: String = targetUrl) {
    private val discoveryMigrationMutex = Mutex()
    private val pendingDownloads = PendingBundleDownloads()
    val networkInfo get() = this
    var connected = true
    fun isConnected() = connected
    suspend fun migrate() = migrateLegacyDiscoveryEndpoints()
    fun isUnmetered() = true
    fun catalogRequestPolicy(allowMetered: Boolean) = Dispatchers.Default
    val externalBundlesApi get() = this
    fun getBundleById(id: Int, host: String, forceRefresh: Boolean, accept: (Metadata) -> Boolean): Result<Metadata> = error("numeric")
    val lookups = mutableListOf<String>()
    var duringLookup: suspend () -> Unit = {}
    internal suspend fun lookupDiscoveryHydration(resolved: DiscoveryRegistryMigration, requestedVersion: String): DiscoveryHydration? {
        lookups += ExternalBundleMetadataStore.metadata ?: "absent"
        if (emptyHydration) return DiscoveryHydration(null, null)
        duringLookup()
        return DiscoveryHydration(Metadata(resolved.sourceUrl, "hydrated", resolved.prerelease == true), null)
    }
    suspend fun enableSearch() = store.state.value.sources.getValue(1).setSearchUpdate(true)
    suspend fun retryCheck() = checkManualUpdates(1)
    suspend fun recover() = dispatchAction("Retry reload") { doReload() }
    fun reopen() = dao.props!!.load()
    fun pending() = pendingSelections.containsKey(1)
    fun currentSource() = store.state.value.sources.getValue(1)
    fun currentEndpoint() = currentSource().endpoint
    suspend fun changeToPreview() = updateRemoteEndpoint(currentSource(), targetUrl, RepositoryBundleSettings(true), false)
    // SEARCH
    // MANUAL
    // MIGRATE
    val dao = Dao().apply { props = PatchBundleEntity(source = original, searchUpdate = original == originalUrl) }
    val db get() = dao
    val changelogHistoryMutex = Mutex()
    var clears = 0
    private fun changelogStore(uid: Int) = BundleChangelogStore(folder(uid))
    fun ensureUniqueName(name: String, uid: Int) = name
    // UPDATE
    data class State(val sources: Map<Int, RemotePatchBundle>, val metadataLoaded: Boolean = true)
    private val store = Store(scope, State(mapOf(1 to ExternalGraphqlPatchBundle(1, original))))
    // DISPATCH
    suspend fun <T> withTrackedReload(block: suspend () -> T) = block()
    private suspend fun loadFromDb() = dao.all()
    // RELOAD
        return State(sources)
    }
    val updateJobMutex = Mutex()
    val manualUpdateInfoFlow = MutableStateFlow(mapOf(1 to "badge"))
    var removals = 0
    var records = 0
    var toastId = 0
    var updateFailed = false
    var lastResult: RemoteUpdateResult? = null
    val app get() = this
    fun getString(id: Int) = "failure"
    fun Throwable.simpleMessage() = message
    fun toast(id: Int, message: String? = null) { toastId = id }
    fun removeUpdatedBundleNotifications(app: Repository, ids: Set<Int>) { check(ids == setOf(1) || importing); removals++ }
    suspend fun recordChangelog(bundle: RemotePatchBundle, asset: String, identity: String,
                               keepDownloadedRelease: Boolean = false) {
        if (importing && !isCurrentHistory(bundle.uid, identity)) return
        records++
        if (importing) {
            folder(bundle.uid).resolve("history").writeText(asset)
            val fresh = PatchBundleChangelogEntry(asset, "downloaded", gitLabNotesPublic = freshPublic)
            mergeChangelogHistory(bundle.uid, listOf(fresh), identity, fetchedSource = bundle,
                keepDownloadedRelease = keepDownloadedRelease)
        }
    }
    fun untouched() = manualUpdateInfoFlow.value[1] == "badge" && removals == 0 && records == 0
    fun published() = manualUpdateInfoFlow.value.isEmpty() && removals == 1 && records == 1 &&
        toastId == R.string.patches_update_success && lastResult == RemoteUpdateResult(updated = true)
    fun Map<Int, RemotePatchBundle>.put(uid: Int, row: RemotePatchBundle) = this + (uid to row)
    // RENAME
    val prefs = Preferences()
    var usedMeteredConsent = false
    var success = false
    var cancel = false
    val started = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    fun directoryOf(uid: Int) = uid
    fun PatchBundleEntity.load(staged: Metadata? = null): RemotePatchBundle {
        val settings = RepositoryBundleSettingsStore.read(uid)
        val external = staged ?: ExternalBundleMetadataStore.read(uid)
        val pinnedLegacySidecar = staged == null && external != null && settings.useSpecificVersion &&
            ExternalBundleMetadataStore.retainsLegacySelection(uid, uid, source, external)
        return (if (staged != null) ExternalGraphqlPatchBundle(uid, source, staged)
            else if (pinnedLegacySidecar) JsonPatchBundle(uid, source, settings)
            else if (importing && (uid == 2 || external == null)) JsonPatchBundle(uid, source, settings)
            else ExternalGraphqlPatchBundle(uid, source)).also {
            it.installedVersionSignature = versionHash
        }
    }
    // CREATE
    var importing = false
    var emptyHydration = false
    var downloadOnCreate = false
    var freshPublic: Boolean? = null
    var replacement: String? = null
    var sibling: String? = null
    val sources get() = store.state.map { state ->
        listOfNotNull(sibling?.let { RemotePatchBundle(2, it) }) + state.sources.values
    }
    var creations = 0
    fun createEntity(name: String, source: String, autoUpdate: Boolean, searchUpdate: Boolean,
                     createdAt: Long?, updatedAt: Long?) = PatchBundleEntity(source = source).also { creations++; dao.props = it }
    fun normalizeRemoteBundleUrl(url: String) = url
    fun toast(message: String): Unit = error(message)
    fun bundleImportLabel(url: String) = url
    val downloadProgressNotifier get() = this
    fun begin(label: String) = this
    fun update(read: Long, total: Long?) {}
    fun complete() {}
    fun fail() {}
    fun cancel() {}
    var selected: RemotePatchBundle? = null
    enum class BundleImportPhase { Processing, Downloading, Finalizing }
    var cancelDownload = false
    var downloadFailure = false
    var replaceOnDownload = false
    var observed: Triple<String, RepositoryBundleSettings, String?>? = null
    var downloadedVersion = "v7"
    var attempts = 0
    var callbacks = 0
    private var updateJob: Job? = null
    private fun finishRemoteUpdateJob(job: Job) { updateJob = null }
    // QUEUE
    suspend fun replaceDestination() {
        dao.props = dao.props!!.copy(source = "replacement")
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
        dispatchAction("Replace destination") { state -> state.copy(sources = mapOf(1 to dao.props!!.load())) }
    }
    suspend fun existingDestination(withSibling: Boolean) {
        importing = true
        dao.hasSibling = withSibling
        val destination = dao.props!!.load()
        dispatchAction("Existing JSON") { state ->
            val rows = mutableMapOf(1 to destination)
            if (withSibling) rows[2] = dao.siblingRow.load()
            state.copy(sources = rows)
        }
    }
    data class ImportProgress(val processed: Int, val total: Int, val currentBundleName: String? = null,
        val phase: BundleImportPhase? = null, val bytesRead: Long = 0, val bytesTotal: Long? = null)
    fun setBundleImportProgress(progress: ImportProgress) {}
    val restored: Pair<Int, String>? get() = currentSource().let { bundle ->
        (bundle.uid to bundle.endpoint).takeIf {
            changelogStore(bundle.uid).read(bundle.changelogHistoryIdentity()).any { it.description == "saved notes" }
        }
    }
    fun normalizedChangelogStorageLimit() = 10
    fun resolveChangelogHistoryIdentity(source: PatchBundleSource) = source.changelogHistoryIdentity()
    fun notifyChangelogChanged(uid: Int) {}
    // HISTORY
    fun setEnabledStates(states: Map<Int, Boolean>) {
        if (states.keys != setOf(1)) return
        dao.props = dao.props!!.copy(enabled = states.getValue(1))
    }
    var ordered = emptyList<Int>()
    fun reorderBundles(ids: List<Int>) { ordered = ids }
    suspend fun notifyQueuedBundleSetting() {}
    suspend fun <T> withRemoteUpdateReservation(onQueued: suspend () -> Unit = {}, block: suspend () -> T) = block()
    // REMOTE SIGNATURE
        try {
        val updated = mutableMapOf<RemotePatchBundle, Download>()
        val selectionHistory = mutableMapOf<RemotePatchBundle, String>()
        if (importing) {
            if (force) attempts++
            replacement?.let { url ->
                dispatchAction("Replace source") { state ->
                    dao.props = dao.props!!.copy(source = url)
                    state.copy(sources = mapOf(1 to dao.props!!.load()))
                }
            }
            if (replaceOnDownload) replaceDestination()
            // TARGETS
            selected = targets.firstOrNull { it.uid == 1 }
            if (dao.restoreFault == "unpin pending") {
                observed = Triple(dao.props!!.source, RepositoryBundleSettingsStore.saved, ExternalBundleMetadataStore.metadata)
            }
            if (!force && !downloadOnCreate) return@withContext RemoteUpdateResult(updated = !emptyHydration && selected != null)
            if (cancelDownload) throw CancellationException("download")
            if (downloadFailure || targets.isEmpty()) return@withContext RemoteUpdateResult()
            for (bundle in targets.sortedByDescending { if (dao.restoreFault == "second source") -it.uid else it.uid }) {
                val version = (bundle as? JsonPatchBundle)?.selectedVersion?.takeIf { bundle.isVersionPinned }?.version
                    ?: if (bundle.uid == 1) downloadedVersion else "v3"
                bundle.receive(version)
                val result = Download(version, changelogAsset = version)
                val results = updated
                val historyIdentity = bundle.changelogHistoryIdentity()
                results[bundle] = result
                // NOTES
                if (dao.restoreFault == "unpin staged replacement") {
                    ExternalBundleMetadataStore.clear(1)
                    ExternalBundleMetadataStore.metadata = "foreign"
                    RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
                }
                if (dao.restoreFault == "pin duplicate") {
                    dao.hasSibling = true
                    dao.siblingRow = dao.siblingRow.copy(source = bundle.endpoint)
                }
                if (dao.restoreFault == "lost origin") {
                    // Remove only the proof. No owner invalidation or release metadata change can mask a stale match.
                    check(folder(1).resolve(ExternalBundleMetadataStore.FILE_NAME).delete())
                }
                if (dao.restoreFault == "pin changed") {
                    val saved = checkNotNull(ExternalBundleMetadataStore.read(folder(1)))
                    ExternalBundleMetadataStore.write(folder(1), saved.copy(downloadUrl = "newer"))
                }
                if (dao.restoreFault == "newer selection") replaceDestination()
                if (dao.restoreFault == "after download cancel") throw CancellationException("after download")
                callbacks++
                onBundleUpdated?.invoke(bundle, null, version)
            }
        } else {
            check(force && showProgress && refreshMetadata && showToast)
            usedMeteredConsent = allowUnsafeNetwork
            val candidate = selectionOverrides.getValue(1)
            check(predicate(candidate) && (target == "picker" || candidate.endpoint == target) && discoverySelections.getValue(1).latest)
            check(dao.props!!.source == currentEndpoint()) { "Changed endpoint before downloading" }
            check(candidate is ExternalGraphqlPatchBundle && candidate.staged)
            started.complete(Unit)
            finish.await()
            if (cancel) throw CancellationException("interrupted")
            if (!success) return@withContext RemoteUpdateResult()
            candidate.metadata = candidate.metadata.copy(downloadUrl = "candidate", isPrerelease = true)
            candidate.receive("v2")
            updated[candidate] = Download("v2")
            selectionHistory[candidate] = "identity"
        }
        val hadBundleFailures = false
        val lastUpdateError: Throwable? = null
        val failureMessage: String? = null
        try {
            // COMMIT
        }
        } finally {
            // CLEANUP
        }
    }.also { lastResult = it }
    internal fun downloadNetworkBlock(allowMeteredOnce: Boolean): BundleUpdateNetworkBlock? = null
    suspend fun updateRemoteEndpoint(source: RemotePatchBundle, url: String,
        discoverySettings: RepositoryBundleSettings, allowMeteredOnce: Boolean) =
        updateDiscoveryReleaseSelection(source, url, discoverySettings, null, allowMeteredOnce)
    suspend fun change(confirmed: Boolean = false) = updateDiscoveryReleaseSelection(
        RemotePatchBundle(1, original), target, RepositoryBundleSettings(true), null, confirmed
    )
    // PRODUCTION
}
@Serializable
data class Metadata(val sourceUrl: String?, val downloadUrl: String, val isPrerelease: Boolean? = false,
    val ownerName: String = "group", val repoName: String = "patches", val bundleId: Int = 0,
    val numericMigration: NumericDiscoveryMigration? = null,
    val pendingDiscoveryEndpoint: String? = null, val iconUrl: String? = null, val ownerAvatarUrl: String? = null, val apiHost: String = ExternalBundlesEndpoints.REGISTRY_HOST) {
    fun conflictsWithSavedRepository(other: Metadata?) = false
    fun toExternalBundleMetadata(pre: Boolean?) = this
}
typealias ExternalBundleMetadata = Metadata
typealias ExternalBundleSnapshot = Metadata
class MigrationFixture(directory: Int) {
    fun prepareDiscoveryMigration(bundle: RemotePatchBundle, endpoint: String, latest: Metadata) {}
}
class Url(raw: String) {
    val host = java.net.URI(raw).host
    val encodedPath = java.net.URI(raw).rawPath
    val parameters = java.net.URI(raw).discoveryQuery().mapValues { it.value.first() } }
// PUBLISH
fun hydrationSource(bundle: RemotePatchBundle, metadata: Metadata?) = run {
    val legacy = legacyDiscoveryEndpoint(bundle.endpoint)
    // HYDRATION
    registrySource?.sourceUrl
}
fun settingsSource(source: RemotePatchBundle, metadata: Metadata) = run withContext@ {
    // SETTINGS LOOKUP
    registry.sourceUrl
}
// STATE
private class Settings(var source: RemotePatchBundle, val repository: Repository) {
    private val context get() = this
    fun getString(id: Int) = "error"
    fun toast(message: String) {}
    private var busy = false
    private var selection: DiscoveryReleaseState? = null
    private var pendingMetered: Pair<RepositoryBundleSettings, String?>? = null
    private var reload = 0
    private var previous = emptyList<Any>()
    private suspend fun LaunchedEffect(vararg keys: Any, block: suspend () -> Unit) {
        if (previous == keys.toList()) return
        previous = keys.toList()
        block()
    }
    suspend fun compose() {
        // LOAD
    }
    fun displayed(): List<Any?> {
        val state = checkNotNull(selection)
        val settings = state.settings
        val controls = mutableListOf<Any?>()
        fun Toggle(title: Int, description: Int, checked: Boolean, enabled: Boolean, change: () -> Unit) {
            controls.add(checked)
            controls.add(enabled)
        }
        fun apply(settings: RepositoryBundleSettings) = Unit
        fun openHistory() = Unit
        // TOGGLES
        controls.add(state.version)
        return controls
    }
    suspend fun submit(pin: Boolean) = coroutineScope {
        val scope = this
        val state = checkNotNull(selection)
        val isCurrent = state.endpoint == source.endpoint
        // APPLY
        if (pin) apply(state.settings.copy(useSpecificVersion = true), "v1")
        else apply(state.settings.copy(usePrereleases = !state.settings.usePrereleases, useLatest = false))
    }
}

class PatchBundleSnapshot(val endpoint: String, val selectedVersion: ReVancedAsset?, val enabled: Boolean,
    val changelogHistory: List<PatchBundleChangelogEntry> = listOf(PatchBundleChangelogEntry("v1", "saved notes"))) {
    var useSpecificVersion = selectedVersion != null
    val useLatest = false
    val usePrereleases = false
    var searchUpdate = true
    val autoUpdate = false
    val name = "Bundle"
    var displayName: String? = "Restored"
    fun restoredReleaseSettings(previous: RepositoryBundleSettings) = previous.copy(
        useSpecificVersion = useSpecificVersion, selectedVersion = selectedVersion)
    val createdAt: Long? = null
    val updatedAt: Long? = null
    val position: Int? = 1
}
// CONFLICTS
fun Map<String, RemotePatchBundle>.forBackupRestore(saved: Set<String>): Map<String, RemotePatchBundle?> = this
suspend fun Repository.importBackup(input: PatchBundleSnapshot, earlier: PatchBundleSnapshot? = null,
                                    stale: Boolean = false): Pair<Int, Int> {
    val initialSources = if (importing) sources.first() else emptyList()
    if (stale) replaceDestination()
    importing = true
    val patchBundleRepository = this
    val candidates = listOfNotNull(earlier, input)
    // INDEX
    val importActive = java.util.concurrent.atomic.AtomicBoolean(true)
    var createdCount = 0
    var skippedCount = 0
    var updatedCount = 0
    fun bundleImportLabel(endpoint: String, label: String?) = endpoint
        // HANDOFF
    return createdCount to skippedCount
}
fun writeLegacyGraphqlSidecar(kind: String, legacy: String, stable: String, preview: String) {
    val sidecar = ExternalBundleMetadataStore
    seed(1)
    sidecar.clear(1)
    val meta = Metadata("https://github.com/group/patches", "hydrated", isPrerelease = false)
    when (kind) {
        "plain" -> sidecar.write(1, meta)
        "migrated" -> sidecar.writeMigration(1, meta, 1, legacy, stable)
        "foreign" -> {
            sidecar.writeMigration(1, meta, 1, legacy, stable)
            val proof = checkNotNull(sidecar.read(1))
            sidecar.write(1, proof.copy(sourceUrl = "https://gitlab.com/group/patches"))
        }
    }
}
fun runLegacyGraphqlBindingTests(scope: CoroutineScope, failures: MutableList<String>, legacy: String, stable: String, preview: String) {
    val mapper = Repository(scope)
    fun forwardBound(kind: String, target: String): Boolean {
        writeLegacyGraphqlSidecar(kind, legacy, stable, preview)
        val initialSources = listOf(ExternalGraphqlPatchBundle(1, legacy))
        val candidates = listOf(PatchBundleSnapshot(target, null, false))
        val patchBundleRepository = mapper
        // INDEX
        return endpointToSource[target] != null && target !in conflicts
    }
    for ((kind, target, expected) in listOf(
        Triple("migrated", stable, true),
        Triple("migrated", preview, false),
        Triple("plain", stable, false),
        Triple("foreign", stable, false)
    )) {
        val name = "Discovery forward alias binding $kind -> ${if (target == stable) "stable" else "preview"}"
        if (forwardBound(kind, target) == expected) println("PASS: $name") else failures += "$name expected=$expected"
    }
}
suspend fun runLegacyGraphqlImportTests(scope: CoroutineScope, failures: MutableList<String>, legacy: String, stable: String, preview: String) {
    val sidecar = ExternalBundleMetadataStore
    val graphqlPin = ReVancedAsset("v2", "https://github.com/group/patches/releases/download/v2/exact.rvp")
    suspend fun activeLegacyGraphql(kind: String): Repository {
        writeLegacyGraphqlSidecar(kind, legacy, stable, preview)
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
        val repo = Repository(scope, legacy, stable)
        repo.existingDestination(false)
        check(repo.currentSource() is ExternalGraphqlPatchBundle) { "Expected legacy GraphQL source for $kind" }
        return repo
    }
    for ((kind, targetKind) in listOf("plain" to "legacy", "migrated" to "legacy", "migrated" to "stable")) {
        val targetEndpoint = if (targetKind == "legacy") legacy else stable
        val repo = activeLegacyGraphql(kind)
        val expectedSidecar = sidecar.read(1)
        val snapshot = PatchBundleSnapshot(targetEndpoint, graphqlPin, true)
            .apply { displayName = null; searchUpdate = false }
        val expectedSettings = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = graphqlPin)
        val result = runCatching { repo.importBackup(snapshot) }
        val row = repo.dao.props!!
        val live = repo.currentSource()
        val archive = ZipFile(folder(1).resolve("patches.jar")).use {
            it.getInputStream(it.getEntry("classes.dex")).readBytes().decodeToString()
        }
        val name = "Discovery GraphQL pin $targetKind from $kind sidecar"
        val valid = result.isSuccess && repo.creations == 0 && repo.callbacks == 1 && repo.attempts == 1 &&
            row.uid == 1 && row.source == targetEndpoint && row.versionHash == graphqlPin.version &&
            archive == graphqlPin.version && live is JsonPatchBundle && live.endpoint == targetEndpoint &&
            live.repositorySettings == expectedSettings && sidecar.read(1) == expectedSidecar &&
            folder(1).resolve("installed_artifact_url").readText() == graphqlPin.downloadUrl &&
            RepositoryBundleSettingsStore.saved == expectedSettings
        if (valid) println("PASS: $name")
        else failures += "$name result=$result attempts=${repo.attempts} callbacks=${repo.callbacks} creations=${repo.creations} " +
            "row=${row.source}/${row.versionHash} live=${live::class.simpleName}:${live.endpoint} " +
            "settings=${RepositoryBundleSettingsStore.saved} sidecar=${sidecar.read(1)} " +
            "url=${folder(1).resolve("installed_artifact_url").readText()}"
        sidecar.forget()
        val cold = repo.reopen()
        val coldName = "Discovery GraphQL pin $targetKind from $kind sidecar cold reopen"
        if (cold is JsonPatchBundle && cold.endpoint == targetEndpoint &&
            cold.repositorySettings == expectedSettings && sidecar.read(1) == expectedSidecar)
            println("PASS: $coldName")
        else failures += "$coldName cold=${cold::class.simpleName}:${cold.endpoint} " +
            "settings=${(cold as? JsonPatchBundle)?.repositorySettings} sidecar=${sidecar.read(1)}"
        val after = disk(1)
        val attempts = repo.attempts
        val callbacks = repo.callbacks
        repo.existingDestination(false)
        val retry = runCatching { repo.importBackup(snapshot) }
        val retryLive = repo.currentSource()
        val retryName = "Discovery GraphQL pin $targetKind from $kind sidecar retry"
        val retryValid = retry.isSuccess && repo.creations == 0 && repo.attempts == attempts &&
            repo.callbacks == callbacks && repo.dao.props == row &&
            disk(1)["patches.jar"] == after["patches.jar"] &&
            sidecar.read(1) == expectedSidecar && retryLive is JsonPatchBundle &&
            retryLive.endpoint == targetEndpoint && retryLive.repositorySettings == expectedSettings
        if (retryValid) println("PASS: $retryName")
        else failures += "$retryName retry=$retry attempts=${repo.attempts} callbacks=${repo.callbacks} " +
            "sameRow=${repo.dao.props == row} changed=${(after.keys + disk(1).keys).filter { after[it] != disk(1)[it] }} " +
            "live=${retryLive::class.simpleName}:${retryLive.endpoint}"
    }
    run {
        val repo = activeLegacyGraphql("migrated")
        val settings = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = graphqlPin)
        val result = runCatching {
            repo.restoreBundleSelections(listOf(Repository.ImportedSelection(repo.currentSource(), settings, stable)))
        }
        val name = "Discovery GraphQL forward restore guard"
        val row = repo.dao.props!!
        val live = repo.currentSource()
        val archive = ZipFile(folder(1).resolve("patches.jar")).use {
            it.getInputStream(it.getEntry("classes.dex")).readBytes().decodeToString()
        }
        val restored = result.getOrNull()
        val ok = result.isSuccess && restored?.failure == null && repo.creations == 0 && repo.callbacks == 1 &&
            row.source == stable && row.versionHash == graphqlPin.version && archive == graphqlPin.version &&
            live is JsonPatchBundle && live.endpoint == stable && live.repositorySettings == settings &&
            sidecar.read(1)?.numericMigration != null &&
            folder(1).resolve("installed_artifact_url").readText() == graphqlPin.downloadUrl
        if (ok) println("PASS: $name")
        else failures += "$name result=$result row=${row.source}/${row.versionHash} live=${live::class.simpleName} " +
            "settings=${(live as? JsonPatchBundle)?.repositorySettings} attempts=${repo.attempts} callbacks=${repo.callbacks}"
    }
    for ((kind, target) in listOf("plain" to stable, "foreign" to stable, "migrated" to preview)) {
        val repo = activeLegacyGraphql(kind)
        val snapshot = PatchBundleSnapshot(target, graphqlPin, true)
            .apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery GraphQL $kind sidecar does not convert to $target"
        val ok = result.isSuccess && repo.creations == 1 && repo.callbacks == 0 && repo.attempts == 0 &&
            repo.dao.props?.source == target &&
            RepositoryBundleSettingsStore.saved.useSpecificVersion &&
            RepositoryBundleSettingsStore.saved.selectedVersion == graphqlPin
        if (ok) println("PASS: $name")
        else failures += "$name result=$result creations=${repo.creations} callbacks=${repo.callbacks} " +
            "attempts=${repo.attempts} row=${repo.dao.props?.source} settings=${RepositoryBundleSettingsStore.saved}"
    }
    run {
        val repo = activeLegacyGraphql("plain")
        val before = disk(1)
        val row = repo.dao.props!!
        val snapshot = PatchBundleSnapshot(legacy, null, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val changed = (before.keys + disk(1).keys).filter { before[it] != disk(1)[it] }
        val name = "Discovery genuine GraphQL export without pin stays GraphQL"
        val ok = result.isSuccess && repo.creations == 0 && repo.callbacks == 0 && repo.attempts == 0 &&
            repo.dao.props == row && changed.none { it !in setOf("history", "changelog_history.json") } &&
            repo.currentSource() is ExternalGraphqlPatchBundle &&
            RepositoryBundleSettingsStore.saved == RepositoryBundleSettings(useLatest = true)
        if (ok) println("PASS: $name")
        else failures += "$name result=$result creations=${repo.creations} callbacks=${repo.callbacks} " +
            "attempts=${repo.attempts} row=${repo.dao.props?.source}/${repo.dao.props?.versionHash} " +
            "live=${repo.currentSource()::class.simpleName} changed=$changed settings=${RepositoryBundleSettingsStore.saved}"
    }
    run {
        val repo = activeLegacyGraphql("migrated")
        val before = disk(1)
        val row = repo.dao.props!!
        val earlier = PatchBundleSnapshot(legacy, graphqlPin, true).apply { displayName = null; searchUpdate = false }
        val input = PatchBundleSnapshot(stable, graphqlPin, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(input, earlier) }
        val name = "Discovery GraphQL conflicting legacy and registry pins stay untouched"
        val ok = result.isSuccess && repo.creations == 0 && repo.callbacks == 0 && repo.attempts == 0 &&
            repo.dao.props == row && disk(1) == before &&
            RepositoryBundleSettingsStore.saved == RepositoryBundleSettings(useLatest = true) &&
            repo.currentSource() is ExternalGraphqlPatchBundle
        if (ok) println("PASS: $name")
        else failures += "$name result=$result creations=${repo.creations} callbacks=${repo.callbacks} " +
            "attempts=${repo.attempts} row=${repo.dao.props?.source}/${repo.dao.props?.versionHash} " +
            "live=${repo.currentSource()::class.simpleName} changed=${(before.keys + disk(1).keys).filter { before[it] != disk(1)[it] }}"
    }
    for ((targetKind, fault) in listOf(
        "stable" to "cancelCommit", "stable" to "duplicate", "stable" to "lost origin",
        "legacy" to "cancelCommit", "legacy" to "lost origin"
    )) {
        val targetEndpoint = if (targetKind == "stable") stable else legacy
        val repo = activeLegacyGraphql("migrated")
        val before = disk(1)
        val row = repo.dao.props!!
        val snapshot = PatchBundleSnapshot(targetEndpoint, graphqlPin, true).apply { displayName = null; searchUpdate = false }
        when (fault) {
            "cancelCommit" -> repo.dao.fail = "cancelCommit"
            "duplicate" -> repo.dao.restoreFault = "pin duplicate"
            "lost origin" -> repo.dao.restoreFault = "lost origin"
        }
        val callbacksBefore = repo.callbacks
        val result = runCatching { repo.importBackup(snapshot) }
        val changed = (before.keys + disk(1).keys).filter { before[it] != disk(1)[it] }
        val expectedChanged = if (fault == "lost origin") listOf(sidecar.FILE_NAME) else emptyList()
        val name = "Discovery GraphQL $targetKind pin $fault rollback"
        val ok = result.isFailure && repo.creations == 0 && repo.dao.props == row &&
            changed == expectedChanged &&
            RepositoryBundleSettingsStore.saved == RepositoryBundleSettings(useLatest = true) &&
            repo.currentSource() is ExternalGraphqlPatchBundle &&
            (fault != "duplicate" || (repo.dao.hasSibling && repo.dao.siblingRow.source == targetEndpoint))
        if (ok) println("PASS: $name")
        else failures += "$name result=$result changed=$changed row=${repo.dao.props?.source}/${repo.dao.props?.versionHash} " +
            "live=${repo.currentSource()::class.simpleName} settings=${RepositoryBundleSettingsStore.saved} " +
            "sibling=${repo.dao.siblingRow.source}/${repo.dao.hasSibling}"
        repo.dao.fail = ""
        repo.dao.restoreFault = ""
        repo.dao.hasSibling = false
        if (fault == "lost origin") {
            folder(1).resolve(sidecar.FILE_NAME).writeBytes(before.getValue(sidecar.FILE_NAME).toByteArray())
            sidecar.forget()
        }
        repo.existingDestination(false)
        val retry = runCatching { repo.importBackup(snapshot) }
        val retryLive = repo.currentSource()
        val retryRow = repo.dao.props!!
        val expectedSettings = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = graphqlPin)
        val retryName = "Discovery GraphQL $targetKind pin $fault retry"
        val retryOk = retry.isSuccess && repo.creations == 0 && repo.callbacks == callbacksBefore + 2 &&
            retryRow.source == targetEndpoint && retryRow.versionHash == graphqlPin.version &&
            retryLive is JsonPatchBundle && retryLive.endpoint == targetEndpoint &&
            retryLive.repositorySettings == expectedSettings && sidecar.read(1) != null
        if (retryOk) println("PASS: $retryName")
        else failures += "$retryName retry=$retry row=${retryRow.source}/${retryRow.versionHash} " +
            "live=${retryLive::class.simpleName}:${retryLive.endpoint} callbacks=${repo.callbacks} settings=${RepositoryBundleSettingsStore.saved}"
    }
}
suspend fun runPinnedLegacyJsonTests(scope: CoroutineScope, failures: MutableList<String>, legacy: String, stable: String, preview: String) {
    val sidecar = ExternalBundleMetadataStore
    val pinV2 = ReVancedAsset("v2", "https://github.com/group/patches/releases/download/v2/exact.rvp")
    val pinV3 = ReVancedAsset("v3", "https://github.com/group/patches/releases/download/v3/exact.rvp")
    val oldSettings = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = pinV2)
    val newSettings = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = pinV3)
    suspend fun activeLegacy(kind: String): Repository {
        writeLegacyGraphqlSidecar(kind, legacy, stable, preview)
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
        val repo = Repository(scope, legacy, stable)
        repo.existingDestination(false)
        check(repo.currentSource() is ExternalGraphqlPatchBundle) { "Expected legacy GraphQL source for $kind" }
        return repo
    }
    suspend fun pinned(kind: String, targetKind: String, pin: ReVancedAsset): Repository {
        val repo = activeLegacy(kind)
        val endpoint = if (targetKind == "stable") stable else legacy
        val snapshot = PatchBundleSnapshot(endpoint, pin, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        check(result.isSuccess) { "First pin failed for $kind -> $targetKind: $result" }
        repo.existingDestination(false)
        check(repo.currentSource() is JsonPatchBundle) { "Expected pinned JSON source for $kind -> $targetKind" }
        check(repo.currentSource().endpoint == endpoint && (repo.currentSource() as JsonPatchBundle).repositorySettings == RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = pin))
        return repo
    }
    fun archiveVersion(): String = ZipFile(folder(1).resolve("patches.jar")).use {
        it.getInputStream(it.getEntry("classes.dex")).readBytes().decodeToString()
    }
    for ((kind, targetKind) in listOf("plain" to "legacy", "migrated" to "legacy", "migrated" to "stable")) {
        val repo = pinned(kind, targetKind, pinV2)
        val endpoint = if (targetKind == "stable") stable else legacy
        val expectedSidecar = checkNotNull(sidecar.read(1))
        val beforeRow = repo.dao.props!!
        val beforeAttempts = repo.attempts
        val beforeCallbacks = repo.callbacks
        val snapshot = PatchBundleSnapshot(endpoint, pinV3, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery pinned $kind JSON $targetKind new pin"
        val row = repo.dao.props!!
        val live = repo.currentSource()
        val ok = result.isSuccess && repo.creations == 0 && repo.attempts == beforeAttempts + 1 &&
            repo.callbacks == beforeCallbacks + 1 && row.uid == 1 && row.source == endpoint &&
            row.versionHash == pinV3.version && archiveVersion() == pinV3.version &&
            live is JsonPatchBundle && live.endpoint == endpoint && live.repositorySettings == newSettings &&
            sidecar.read(1) == expectedSidecar && RepositoryBundleSettingsStore.saved == newSettings &&
            folder(1).resolve("installed_artifact_url").readText() == pinV3.downloadUrl &&
            row.displayName == beforeRow.displayName
        if (ok) println("PASS: $name")
        else failures += "$name result=$result attempts=${repo.attempts} callbacks=${repo.callbacks} creations=${repo.creations} " +
            "row=${row.source}/${row.versionHash} live=${live::class.simpleName}:${live.endpoint} " +
            "settings=${(live as? JsonPatchBundle)?.repositorySettings} sidecar=${sidecar.read(1)}"
        sidecar.forget()
        val cold = repo.reopen()
        val coldName = "$name cold reopen"
        if (cold is JsonPatchBundle && cold.endpoint == endpoint && cold.repositorySettings == newSettings &&
            sidecar.read(1) == expectedSidecar) println("PASS: $coldName")
        else failures += "$coldName cold=${cold::class.simpleName}:${cold.endpoint} " +
            "settings=${(cold as? JsonPatchBundle)?.repositorySettings} sidecar=${sidecar.read(1)}"
        val afterDisk = disk(1)
        val attemptsAfter = repo.attempts
        val callbacksAfter = repo.callbacks
        repo.existingDestination(false)
        val retry = runCatching { repo.importBackup(snapshot) }
        val retryLive = repo.currentSource()
        val retryName = "$name retry"
        val retryOk = retry.isSuccess && repo.creations == 0 && repo.attempts == attemptsAfter &&
            repo.callbacks == callbacksAfter && repo.dao.props == row &&
            disk(1)["patches.jar"] == afterDisk["patches.jar"] && sidecar.read(1) == expectedSidecar &&
            retryLive is JsonPatchBundle && retryLive.endpoint == endpoint &&
            retryLive.repositorySettings == newSettings
        if (retryOk) println("PASS: $retryName")
        else failures += "$retryName retry=$retry attempts=${repo.attempts} callbacks=${repo.callbacks} " +
            "sameRow=${repo.dao.props == row} changed=${(afterDisk.keys + disk(1).keys).filter { afterDisk[it] != disk(1)[it] }} " +
            "live=${retryLive::class.simpleName}:${retryLive.endpoint}"
    }
    run {
        val repo = pinned("plain", "legacy", pinV2)
        val expectedSidecar = checkNotNull(sidecar.read(1))
        val before = disk(1)
        val beforeRow = repo.dao.props!!
        val snapshot = PatchBundleSnapshot(legacy, pinV3, true).apply { displayName = null; searchUpdate = false }
        repo.dao.restoreFault = "lost origin"
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery pinned plain JSON lost origin rollback"
        val changed = (before.keys + disk(1).keys).filter { before[it] != disk(1)[it] }
        val live = repo.currentSource()
        val ok = result.isFailure && repo.creations == 0 && repo.dao.props == beforeRow &&
            changed == listOf(sidecar.FILE_NAME) && sidecar.read(1) == null &&
            RepositoryBundleSettingsStore.saved == oldSettings && live is JsonPatchBundle &&
            live.endpoint == legacy && live.repositorySettings == oldSettings
        if (ok) println("PASS: $name")
        else failures += "$name result=$result changed=$changed row=${repo.dao.props?.source}/${repo.dao.props?.versionHash} " +
            "live=${live::class.simpleName}:${live.endpoint} settings=${RepositoryBundleSettingsStore.saved}"
        folder(1).resolve(sidecar.FILE_NAME).writeBytes(before.getValue(sidecar.FILE_NAME).toByteArray())
        sidecar.forget()
        repo.dao.restoreFault = ""
        repo.existingDestination(false)
        val retry = runCatching { repo.importBackup(snapshot) }
        val retryLive = repo.currentSource()
        val retryOk = retry.isSuccess && repo.dao.props!!.versionHash == pinV3.version &&
            retryLive is JsonPatchBundle && retryLive.endpoint == legacy &&
            retryLive.repositorySettings == newSettings && sidecar.read(1) == expectedSidecar
        if (retryOk) println("PASS: $name retry")
        else failures += "$name retry=$retry row=${repo.dao.props?.versionHash} live=${retryLive::class.simpleName} settings=${RepositoryBundleSettingsStore.saved}"
    }
    run {
        val repo = pinned("migrated", "stable", pinV2)
        val expectedSidecar = checkNotNull(sidecar.read(1))
        val before = disk(1)
        val beforeRow = repo.dao.props!!
        val snapshot = PatchBundleSnapshot(stable, pinV3, true).apply { displayName = null; searchUpdate = false }
        repo.dao.fail = "cancelCommit"
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery pinned migrated JSON stable new pin cancelCommit rollback"
        val cancelled = result.exceptionOrNull() is CancellationException
        val live = repo.currentSource()
        val ok = cancelled && repo.dao.injections == 1 && repo.creations == 0 &&
            repo.dao.props == beforeRow && disk(1) == before && sidecar.read(1) == expectedSidecar &&
            RepositoryBundleSettingsStore.saved == oldSettings && live is JsonPatchBundle &&
            live.endpoint == stable && live.repositorySettings == oldSettings
        if (ok) println("PASS: $name")
        else failures += "$name result=$result injections=${repo.dao.injections} changed=${(before.keys + disk(1).keys).filter { before[it] != disk(1)[it] }} " +
            "row=${repo.dao.props?.versionHash} live=${live::class.simpleName}:${live.endpoint} settings=${RepositoryBundleSettingsStore.saved}"
        repo.dao.fail = ""
        repo.existingDestination(false)
        val retry = runCatching { repo.importBackup(snapshot) }
        val retryLive = repo.currentSource()
        val retryOk = retry.isSuccess && repo.dao.props!!.versionHash == pinV3.version &&
            retryLive is JsonPatchBundle && retryLive.endpoint == stable &&
            retryLive.repositorySettings == newSettings && sidecar.read(1) == expectedSidecar
        if (retryOk) println("PASS: $name retry")
        else failures += "$name retry=$retry row=${repo.dao.props?.versionHash} live=${retryLive::class.simpleName} settings=${RepositoryBundleSettingsStore.saved}"
    }
    run {
        val repo = pinned("migrated", "legacy", pinV2)
        val expectedSidecar = checkNotNull(sidecar.read(1))
        val beforeAttempts = repo.attempts
        val beforeCallbacks = repo.callbacks
        val snapshot = PatchBundleSnapshot(stable, pinV3, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery pinned migrated JSON legacy -> stable pin retains sidecar"
        val row = repo.dao.props!!
        val live = repo.currentSource()
        val ok = result.isSuccess && repo.creations == 0 && repo.attempts == beforeAttempts + 1 &&
            repo.callbacks == beforeCallbacks + 1 && row.uid == 1 && row.source == stable &&
            row.versionHash == pinV3.version && archiveVersion() == pinV3.version &&
            live is JsonPatchBundle && live.endpoint == stable && live.repositorySettings == newSettings &&
            sidecar.read(1) == expectedSidecar && RepositoryBundleSettingsStore.saved == newSettings &&
            sidecar.matchesMigration(1, 1, legacy, stable)
        if (ok) println("PASS: $name")
        else failures += "$name result=$result row=${row.source}/${row.versionHash} creations=${repo.creations} " +
            "attempts=${repo.attempts} callbacks=${repo.callbacks} live=${live::class.simpleName}:${live.endpoint} sidecar=${sidecar.read(1)}"
        val cold = repo.reopen()
        if (cold is JsonPatchBundle && cold.endpoint == stable && cold.repositorySettings == newSettings &&
            sidecar.read(1) == expectedSidecar) println("PASS: $name cold reopen")
        else failures += "$name cold reopen cold=${cold::class.simpleName}:${cold.endpoint} " +
            "settings=${(cold as? JsonPatchBundle)?.repositorySettings} sidecar=${sidecar.read(1)}"
    }
    for ((kind, targetKind) in listOf("plain" to "legacy", "migrated" to "legacy", "migrated" to "stable")) {
        for (fault in listOf("download", "cancel")) {
            val repo = pinned(kind, targetKind, pinV2)
            val endpoint = if (targetKind == "stable") stable else legacy
            val expectedSidecar = checkNotNull(sidecar.read(1))
            val before = disk(1)
            val beforeRow = repo.dao.props!!
            val snapshot = PatchBundleSnapshot(endpoint, pinV3, true).apply { displayName = null; searchUpdate = false }
            if (fault == "download") repo.downloadFailure = true else repo.cancelDownload = true
            val result = runCatching { repo.importBackup(snapshot) }
            val name = "Discovery pinned $kind JSON $targetKind $fault rollback"
            val cancelled = result.exceptionOrNull() is CancellationException
            val live = repo.currentSource()
            val ok = result.isFailure && (cancelled == (fault == "cancel")) && repo.creations == 0 &&
                repo.dao.props == beforeRow && disk(1) == before && sidecar.read(1) == expectedSidecar &&
                RepositoryBundleSettingsStore.saved == oldSettings && live is JsonPatchBundle &&
                live.endpoint == endpoint && live.repositorySettings == oldSettings
            if (ok) println("PASS: $name")
            else failures += "$name result=$result changed=${(before.keys + disk(1).keys).filter { before[it] != disk(1)[it] }} " +
                "row=${repo.dao.props?.source}/${repo.dao.props?.versionHash} live=${live::class.simpleName}:${live.endpoint} " +
                "settings=${RepositoryBundleSettingsStore.saved} sidecar=${sidecar.read(1)}"
            repo.downloadFailure = false
            repo.cancelDownload = false
            repo.existingDestination(false)
            val retry = runCatching { repo.importBackup(snapshot) }
            val retryName = "$name retry"
            val retryOk = retry.isSuccess && repo.dao.props!!.versionHash == pinV3.version &&
                repo.currentSource() is JsonPatchBundle && (repo.currentSource() as JsonPatchBundle).repositorySettings == newSettings &&
                sidecar.read(1) == expectedSidecar
            if (retryOk) println("PASS: $retryName")
            else failures += "$retryName retry=$retry row=${repo.dao.props?.versionHash} settings=${RepositoryBundleSettingsStore.saved}"
        }
    }
    run {
        val repo = pinned("plain", "legacy", pinV2)
        sidecar.write(1, checkNotNull(sidecar.read(1)).copy(sourceUrl = "https://gitlab.com/group/patches"))
        val foreign = checkNotNull(sidecar.read(1))
        val before = disk(1)
        val beforeRow = repo.dao.props!!
        val attempts = repo.attempts
        val callbacks = repo.callbacks
        val snapshot = PatchBundleSnapshot(legacy, pinV3, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery pinned plain JSON foreign sidecar rejected rollback"
        val live = repo.currentSource()
        val ok = result.isFailure && repo.attempts == attempts + 1 && repo.callbacks == callbacks && repo.creations == 0 &&
            repo.dao.props == beforeRow && RepositoryBundleSettingsStore.saved == oldSettings &&
            live is ExternalGraphqlPatchBundle && live.endpoint == legacy &&
            sidecar.read(1) == foreign && disk(1)["patches.jar"] == before["patches.jar"]
        if (ok) println("PASS: $name")
        else failures += "$name result=$result attempts=${repo.attempts} callbacks=${repo.callbacks} " +
            "settings=${RepositoryBundleSettingsStore.saved} live=${live::class.simpleName} sidecar=${sidecar.read(1)}"
    }
    run {
        val repo = pinned("migrated", "legacy", pinV2)
        val metadata = checkNotNull(sidecar.read(1)).copy(numericMigration = null)
        val staleLegacy = legacy.replace("/latest", "/LaTeSt")
        check(staleLegacy != legacy)
        sidecar.writeMigration(1, metadata, 1, staleLegacy, stable)
        val stale = checkNotNull(sidecar.read(1))
        val before = disk(1)
        val beforeRow = repo.dao.props!!
        val attempts = repo.attempts
        val callbacks = repo.callbacks
        val snapshot = PatchBundleSnapshot(legacy, pinV3, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery pinned migrated JSON stale sidecar rejected rollback"
        val live = repo.currentSource()
        val ok = result.isFailure && repo.attempts == attempts + 1 && repo.callbacks == callbacks && repo.creations == 0 &&
            repo.dao.props == beforeRow && RepositoryBundleSettingsStore.saved == oldSettings &&
            live is ExternalGraphqlPatchBundle && live.endpoint == legacy &&
            sidecar.read(1) == stale && disk(1)["patches.jar"] == before["patches.jar"]
        if (ok) println("PASS: $name")
        else failures += "$name result=$result attempts=${repo.attempts} callbacks=${repo.callbacks} " +
            "settings=${RepositoryBundleSettingsStore.saved} live=${live::class.simpleName} sidecar=${sidecar.read(1)}"
    }
    run {
        val repo = pinned("migrated", "stable", pinV2)
        val metadata = checkNotNull(sidecar.read(1)).copy(
            numericMigration = NumericDiscoveryMigration(1, "https://example.invalid/legacy", legacy)
        )
        sidecar.write(1, metadata)
        val unproven = checkNotNull(sidecar.read(1))
        check(unproven.numericMigration == null) { "Expected unproven sidecar" }
        val before = disk(1)
        val beforeRow = repo.dao.props!!
        val attempts = repo.attempts
        val callbacks = repo.callbacks
        val snapshot = PatchBundleSnapshot(stable, pinV3, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery pinned migrated JSON unproven sidecar rejected rollback"
        val live = repo.currentSource()
        val ok = result.isFailure && repo.attempts == attempts + 1 && repo.callbacks == callbacks && repo.creations == 0 &&
            repo.dao.props == beforeRow && RepositoryBundleSettingsStore.saved == oldSettings &&
            live is ExternalGraphqlPatchBundle && live.endpoint == stable &&
            sidecar.read(1) == unproven && disk(1)["patches.jar"] == before["patches.jar"]
        if (ok) println("PASS: $name")
        else failures += "$name result=$result attempts=${repo.attempts} callbacks=${repo.callbacks} " +
            "settings=${RepositoryBundleSettingsStore.saved} live=${live::class.simpleName} sidecar=${sidecar.read(1)}"
    }
    run {
        val repo = pinned("migrated", "stable", pinV2)
        val snapshot = PatchBundleSnapshot(legacy, pinV3, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery pinned migrated JSON stable -> legacy reversal deletes sidecar"
        val row = repo.dao.props!!
        val live = repo.currentSource()
        val ok = result.isSuccess && repo.creations == 0 && row.uid == 1 && row.source == legacy &&
            row.versionHash == pinV3.version && archiveVersion() == pinV3.version &&
            sidecar.read(1) == null && !sidecar.matchesMigration(1, 1, legacy, stable) &&
            live is JsonPatchBundle && live.endpoint == legacy && live.repositorySettings == newSettings &&
            RepositoryBundleSettingsStore.saved == newSettings
        if (ok) println("PASS: $name")
        else failures += "$name result=$result row=${row.source}/${row.versionHash} live=${live::class.simpleName}:${live.endpoint} " +
            "settings=${RepositoryBundleSettingsStore.saved} sidecar=${sidecar.read(1)}"
        val cold = repo.reopen()
        if (cold is JsonPatchBundle && cold.endpoint == legacy && cold.repositorySettings == newSettings &&
            sidecar.read(1) == null) println("PASS: $name cold reopen")
        else failures += "$name cold reopen cold=${cold::class.simpleName}:${cold.endpoint}"
    }
    run {
        val repo = pinned("plain", "legacy", pinV2)
        val expectedSidecar = checkNotNull(sidecar.read(1))
        val before = disk(1)
        val beforeRow = repo.dao.props!!
        val attempts = repo.attempts
        val callbacks = repo.callbacks
        val snapshot = PatchBundleSnapshot(legacy, null, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val name = "Discovery pinned plain JSON rejects unpinned retired write"
        val live = repo.currentSource()
        val ok = result.isFailure && repo.attempts == attempts + 1 && repo.callbacks == callbacks && repo.creations == 0 &&
            repo.dao.props == beforeRow && disk(1) == before && sidecar.read(1) == expectedSidecar &&
            RepositoryBundleSettingsStore.saved == oldSettings && live is JsonPatchBundle &&
            live.endpoint == legacy && live.repositorySettings == oldSettings
        if (ok) println("PASS: $name")
        else failures += "$name result=$result attempts=${repo.attempts} callbacks=${repo.callbacks} " +
            "changed=${(before.keys + disk(1).keys).filter { before[it] != disk(1)[it] }} " +
            "settings=${RepositoryBundleSettingsStore.saved} live=${live::class.simpleName}"
    }
}
suspend fun runNewSourceImportHistoryTests(scope: CoroutineScope, failures: MutableList<String>) {
    for ((label, backup, freshPublic) in listOf(
        Triple("non-public", listOf(
            PatchBundleChangelogEntry("v7", "Stale normal backup", 1L,
                "https://example.org/releases/tag/v7", hasReleaseBody = true, gitLabNotesPublic = false),
            PatchBundleChangelogEntry("v5", "Older normal backup", 5L,
                "https://example.org/releases/tag/v5", hasReleaseBody = true, gitLabNotesPublic = false)
        ), null),
        Triple("all-public", listOf(
            PatchBundleChangelogEntry("v7", "Stale public backup", 1L,
                "https://example.org/releases/tag/v7", hasReleaseBody = true, gitLabNotesPublic = true),
            PatchBundleChangelogEntry("v5", "Older public backup", 5L,
                "https://example.org/releases/tag/v5", hasReleaseBody = true, gitLabNotesPublic = true)
        ), true)
    )) {
        val endpoint = "https://example.org/patches-$label.json"
        folder(1).deleteRecursively()
        folder(1).mkdirs()
        ExternalBundleMetadataStore.clear(1)
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
        RepositoryBundleSettingsStore.siblingSaved = RepositoryBundleSettings()
        val repo = Repository(scope).apply {
            importing = false
            downloadOnCreate = true
            this.freshPublic = freshPublic
            downloadedVersion = "v7"
        }
        val snapshot = PatchBundleSnapshot(endpoint, null, true, backup).apply {
            displayName = null
            searchUpdate = false
        }
        val result = runCatching { repo.importBackup(snapshot) }
        val identity = repo.currentSource().changelogHistoryIdentity()
        val history = BundleChangelogStore(folder(1)).read(identity)
        val descriptions = history.map { it.description }
        val expected = if (freshPublic == true) listOf("downloaded", "Older public backup")
            else listOf("downloaded", "Older normal backup")
        val record = folder(1).resolve("changelog_history.json").let { if (it.isFile) it.readText() else "" }
        val importedMarker = buildString {
            append('"'); append("importedVersion"); append('"'); append(':'); append('"'); append("v7"); append('"')
        }
        val ok = result.isSuccess && repo.creations == 1 && descriptions == expected &&
            record.contains(importedMarker)
        if (ok) println("PASS: Discovery new-source import keeps fresh release with $label backup")
        else failures += "Discovery new-source import keeps fresh release with $label backup result=$result " +
            "creations=${repo.creations} descriptions=$descriptions record=${record.take(400)} history=$history"
        val stateBefore = repo.dao.props
        val retried = runCatching { repo.importBackup(snapshot) }
        val afterRetry = BundleChangelogStore(folder(1)).read(identity)
        val retryOk = retried.isSuccess && repo.creations == 1 && afterRetry == history &&
            repo.dao.props == stateBefore
        if (retryOk) println("PASS: Discovery new-source import $label retry")
        else failures += "Discovery new-source import $label retry retried=$retried creations=${repo.creations} " +
            "history=$afterRetry row=${repo.dao.props}/${stateBefore}"
    }
}
suspend fun runReverseMigrationHistoryTests(scope: CoroutineScope, failures: MutableList<String>, legacy: String, stable: String) {
    val previousIdentities = productionHistoryIdentities
    productionHistoryIdentities = true
    try {
    val sidecar = ExternalBundleMetadataStore
    fun legacyJsonIdentity(settings: RepositoryBundleSettings) =
        JsonPatchBundle(1, legacy, settings).changelogHistoryIdentity()
    for ((label, backup) in listOf(
        "empty snapshot" to emptyList<PatchBundleChangelogEntry>(),
        "backup history" to listOf(PatchBundleChangelogEntry("v1", "Backup history", 1L,
            "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true))
    )) {
        seed(1)
        sidecar.clear(1)
        sidecar.writeMigration(1, Metadata("https://github.com/group/patches", "hydrated", isPrerelease = false),
            1, legacy, stable)
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
        val repo = Repository(scope, stable, stable)
        repo.existingDestination(false)
        val discoveryIdentity = repo.currentSource().changelogHistoryIdentity()
        val discovery = PatchBundleChangelogEntry("v5", "Discovery history", 5L,
            "https://github.com/group/patches/releases/tag/v5", hasReleaseBody = true)
        BundleChangelogStore(folder(1)).write(discoveryIdentity, listOf(discovery))
        val pin = ReVancedAsset("v3", "https://github.com/group/patches/releases/download/v3/exact.rvp")
        val settings = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = pin)
        val snapshot = PatchBundleSnapshot(legacy, pin, true, backup).apply {
            displayName = null
            searchUpdate = false
        }
        val result = runCatching { repo.importBackup(snapshot) }
        val live = repo.currentSource()
        val identity = live.changelogHistoryIdentity()
        val history = BundleChangelogStore(folder(1)).read(identity)
        val expectedDescriptions = listOf("Discovery history", "downloaded") +
            if (backup.isEmpty()) emptyList() else listOf("Backup history")
        val ok = result.isSuccess && live is JsonPatchBundle && live.endpoint == legacy &&
            sidecar.read(1) == null && identity == legacyJsonIdentity(settings) &&
            history.map { it.description } == expectedDescriptions
        if (ok) println("PASS: Discovery reverse migration keeps history for $label")
        else failures += "Discovery reverse migration keeps history for $label result=$result " +
            "live=${live::class.simpleName}:${live.endpoint} sidecar=${sidecar.read(1)} " +
            "identity=$identity expectedIdentity=${legacyJsonIdentity(settings)} history=$history"
        val row = repo.dao.props!!
        val retried = runCatching { repo.importBackup(snapshot) }
        val afterRetry = BundleChangelogStore(folder(1)).read(repo.currentSource().changelogHistoryIdentity())
        val retryOk = retried.isSuccess && afterRetry == history && repo.dao.props == row &&
            repo.currentSource().endpoint == live.endpoint
        if (retryOk) println("PASS: Discovery reverse migration $label retry")
        else failures += "Discovery reverse migration $label retry retried=$retried row=${repo.dao.props}/${row} " +
            "history=$afterRetry"
        val stale = PatchBundleChangelogEntry("v9", "Stale old writer", 90L,
            "https://github.com/group/patches/releases/tag/v9", hasReleaseBody = true)
        BundleChangelogStore(folder(1)).write(discoveryIdentity, listOf(stale))
        val afterStale = BundleChangelogStore(folder(1)).read(identity)
        if (afterStale == history) println("PASS: Discovery reverse migration old writer retired for $label")
        else failures += "Discovery reverse migration old writer retired for $label after=${afterStale.map { it.version to it.description }} expected=${history.map { it.version to it.description }}"
        BundleChangelogStore(folder(1)).write(discoveryIdentity, emptyList())
        val afterEmpty = BundleChangelogStore(folder(1)).read(identity)
        if (afterEmpty == history) println("PASS: Discovery reverse migration empty old write blocked for $label")
        else failures += "Discovery reverse migration empty old write blocked for $label after=${afterEmpty.map { it.version to it.description }}"
        val fresh = PatchBundleChangelogEntry("v7", "Fresh legacy history", 70L,
            "https://github.com/group/patches/releases/tag/v7", hasReleaseBody = true)
        val merged = mergePatchBundleChangelogs(BundleChangelogStore(folder(1)).read(identity), listOf(fresh), 20)
        BundleChangelogStore(folder(1)).write(identity, merged)
        val afterFresh = BundleChangelogStore(folder(1)).read(identity)
        if (afterFresh == listOf(fresh) + history) println("PASS: Discovery reverse migration target write works for $label")
        else failures += "Discovery reverse migration target write works for $label after=${afterFresh.map { it.version to it.description }}"
    }
    for (fault in listOf("cancelCommit", "commit")) {
        seed(1)
        sidecar.clear(1)
        sidecar.writeMigration(1, Metadata("https://github.com/group/patches", "hydrated", isPrerelease = false),
            1, legacy, stable)
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
        val repo = Repository(scope, stable, stable)
        repo.existingDestination(false)
        val discoveryIdentity = repo.currentSource().changelogHistoryIdentity()
        val discovery = PatchBundleChangelogEntry("v5", "Discovery history", 5L,
            "https://github.com/group/patches/releases/tag/v5", hasReleaseBody = true)
        BundleChangelogStore(folder(1)).write(discoveryIdentity, listOf(discovery))
        val before = disk(1)
        val pin = ReVancedAsset("v3", "https://github.com/group/patches/releases/download/v3/exact.rvp")
        val settings = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = pin)
        val newIdentity = JsonPatchBundle(1, legacy, settings).changelogHistoryIdentity()
        repo.dao.fail = fault
        val snapshot = PatchBundleSnapshot(legacy, pin, true, emptyList()).apply {
            displayName = null
            searchUpdate = false
        }
        val result = runCatching { repo.importBackup(snapshot) }
        repo.dao.fail = ""
        val row = repo.dao.props!!
        val store = BundleChangelogStore(folder(1))
        val ok = result.isFailure && row.source == stable && row.versionHash == "v1" && disk(1) == before &&
            sidecar.read(1) != null && sidecar.matchesMigration(1, 1, legacy, stable) &&
            store.read(discoveryIdentity) == listOf(discovery) && store.read(newIdentity).isEmpty()
        if (ok) println("PASS: Discovery reverse migration $fault rollback keeps Discovery history")
        else failures += "Discovery reverse migration $fault rollback result=$result " +
            "row=${row.source}/${row.versionHash} changed=${(before.keys + disk(1).keys).filter { before[it] != disk(1)[it] }} " +
            "sidecar=${sidecar.read(1)} old=${store.read(discoveryIdentity)} new=${store.read(newIdentity)}"
        repo.existingDestination(false)
        val retry = runCatching { repo.importBackup(snapshot) }
        val retryLive = repo.currentSource()
        val retryHistory = BundleChangelogStore(folder(1)).read(retryLive.changelogHistoryIdentity())
        val retryOk = retry.isSuccess && retryLive is JsonPatchBundle && retryLive.endpoint == legacy &&
            retryHistory.map { it.description } == listOf("Discovery history", "downloaded")
        if (retryOk) println("PASS: Discovery reverse migration $fault retry")
        else failures += "Discovery reverse migration $fault retry retried=$retry " +
            "live=${retryLive::class.simpleName}:${retryLive.endpoint} history=$retryHistory"
    }
    } finally {
        productionHistoryIdentities = previousIdentities
    }
}
suspend fun runNumericReverseMigrationHistoryTests(scope: CoroutineScope, failures: MutableList<String>, stable: String) {
    val previousIdentities = productionHistoryIdentities
    productionHistoryIdentities = true
    try {
        for (path in listOf("/api/v1/bundle/42", "/bundles/id?id=42")) {
            val legacy = "https://${ExternalBundlesEndpoints.DEV_HOST}$path"
            for ((label, backup) in listOf(
                "empty snapshot" to emptyList<PatchBundleChangelogEntry>(),
                "backup history" to listOf(PatchBundleChangelogEntry("v1", "Backup history", 1L,
                    "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true))
            )) {
                seed(1)
                ExternalBundleMetadataStore.clear(1)
                ExternalBundleMetadataStore.writeMigration(1,
                    Metadata("https://github.com/group/patches", "hydrated", isPrerelease = false, bundleId = 123),
                    1, legacy, stable)
                RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
                val repo = Repository(scope, stable, stable)
                repo.existingDestination(false)
                val ownerIdentity = repo.currentSource().changelogHistoryIdentity()
                check(ownerIdentity.contains("|history|owner=")) { "Expected owner identity: $ownerIdentity" }
                val discoveryRows = listOf(
                    PatchBundleChangelogEntry("v8", "Backfill history", 8L, pageUrl = null, hasReleaseBody = true),
                    PatchBundleChangelogEntry("v7", "GitHub page history", 7L,
                        "https://github.com/group/patches/releases/tag/v7", hasReleaseBody = true),
                    PatchBundleChangelogEntry("v6", "Summary history", 6L,
                        "https://github.com/group/patches", hasReleaseBody = false),
                    PatchBundleChangelogEntry("v5", "Mirror history", 5L,
                        "https://github.com/mirror/files/releases/tag/v5", hasReleaseBody = true)
                )
                BundleChangelogStore(folder(1)).write(ownerIdentity, discoveryRows)
                val initial = BundleChangelogStore(folder(1)).read(ownerIdentity)
                check(initial == discoveryRows.take(3)) { "Expected publisher-filtered discovery rows: $initial" }
                val pin = ReVancedAsset("v3", "https://github.com/group/patches/releases/download/v3/exact.rvp")
                val snapshot = PatchBundleSnapshot(legacy, pin, true, backup).apply {
                    displayName = null
                    searchUpdate = false
                }
                val result = runCatching { repo.importBackup(snapshot) }
                val live = repo.currentSource()
                val targetIdentity = live.changelogHistoryIdentity()
                val history = BundleChangelogStore(folder(1)).read(targetIdentity)
                val descriptions = history.map { it.description }
                val expectedDescriptions = listOf("Backfill history", "GitHub page history", "Summary history",
                    "downloaded") + if (backup.isEmpty()) emptyList() else listOf("Backup history")
                val ok = result.isSuccess && live is JsonPatchBundle && live.endpoint == legacy &&
                    targetIdentity == "$legacy|history|channel=RELEASE" &&
                    ExternalBundleMetadataStore.read(1) == null &&
                    descriptions == expectedDescriptions
                if (ok) println("PASS: Discovery numeric reverse migration keeps history for $path $label")
                else {
                    failures += "Discovery numeric reverse migration keeps history for $path $label " +
                        "result=$result live=${live::class.simpleName}:${live.endpoint} " +
                        "target=$targetIdentity sidecar=${ExternalBundleMetadataStore.read(1)} " +
                        "descriptions=$descriptions expected=$expectedDescriptions"
                    continue
                }
                val row = repo.dao.props!!
                val retried = runCatching { repo.importBackup(snapshot) }
                val afterRetry = BundleChangelogStore(folder(1)).read(repo.currentSource().changelogHistoryIdentity())
                val retryOk = retried.isSuccess && afterRetry == history && repo.dao.props == row
                if (retryOk) println("PASS: Discovery numeric reverse migration $path $label retry")
                else failures += "Discovery numeric reverse migration $path $label retry retried=$retried " +
                    "row=${repo.dao.props} after=$afterRetry history=$history"

                val listed = runCatching { repo.getChangelogHistory(live) }
                val listedRows = listed.getOrNull().orEmpty()
                val listedOk = listed.isSuccess &&
                    listedRows.any { it.description == "Backfill history" } &&
                    listedRows.any { it.description == "GitHub page history" } &&
                    listedRows.any { it.description == "Summary history" } &&
                    listedRows.none { it.description == "Mirror history" }
                if (listedOk) println("PASS: Discovery numeric reverse migration $path $label history read keeps rows")
                else failures += "Discovery numeric reverse migration $path $label history read listed=$listed " +
                    "rows=${listedRows.map { it.version to it.description }}"

                val recorded = runCatching { repo.recordChangelog(live, "v9", targetIdentity) }
                val withRecorded = BundleChangelogStore(folder(1)).read(targetIdentity)
                val recordedOk = recorded.isSuccess && withRecorded.any { it.version == "v9" } &&
                    withRecorded.any { it.description == "Backfill history" } &&
                    withRecorded.any { it.description == "GitHub page history" } &&
                    withRecorded.any { it.description == "Summary history" } &&
                    withRecorded.none { it.description == "Mirror history" }
                if (recordedOk) println("PASS: Discovery numeric reverse migration $path $label recordChangelog keeps history")
                else failures += "Discovery numeric reverse migration $path $label recordChangelog " +
                    "recorded=$recorded histories=${withRecorded.map { it.version to it.description }}"

                val restoredEntry = PatchBundleChangelogEntry("v1", "Restored history", 1L,
                    "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true)
                val restored = runCatching { repo.restoreChangelogHistory(live, listOf(restoredEntry)) }
                val afterRestore = BundleChangelogStore(folder(1)).read(targetIdentity)
                val reopened = BundleChangelogStore(folder(1)).read(targetIdentity)
                val restoreOk = restored.getOrNull() == true &&
                    afterRestore.any { it.description == "Restored history" } &&
                    afterRestore.any { it.description == "Backfill history" } &&
                    afterRestore.any { it.description == "GitHub page history" } &&
                    afterRestore.any { it.description == "Summary history" } &&
                    afterRestore.none { it.description == "Mirror history" } &&
                    reopened == afterRestore
                if (restoreOk) println("PASS: Discovery numeric reverse migration $path $label restore and cold reopen keep history")
                else failures += "Discovery numeric reverse migration $path $label restore restored=$restored " +
                    "after=${afterRestore.map { it.version to it.description }} reopened=$reopened"
            }
        }
    } finally {
        productionHistoryIdentities = previousIdentities
    }
}
suspend fun runPinnedJsonNumericReverseMigrationHistoryTests(scope: CoroutineScope, failures: MutableList<String>) {
    val previousIdentities = productionHistoryIdentities
    productionHistoryIdentities = true
    try {
        for (path in listOf("/api/v1/bundle/42", "/bundles/id?id=42")) {
            val numericLegacy = "https://${ExternalBundlesEndpoints.DEV_HOST}$path"
            val registry = discoveryRegistryMigration(
                checkNotNull(legacyDiscoveryEndpoint(numericLegacy)),
                sourceUrl = "https://github.com/group/patches",
                isPrerelease = false
            )!!.endpoint
            for ((label, backup) in listOf(
                "empty snapshot" to emptyList<PatchBundleChangelogEntry>(),
                "backup history" to listOf(PatchBundleChangelogEntry("v1", "Backup history", 1L,
                    "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true))
            )) {
                seed(1)
                ExternalBundleMetadataStore.clear(1)
                ExternalBundleMetadataStore.writeMigration(1,
                    Metadata("https://github.com/group/patches", "hydrated", isPrerelease = false, bundleId = 123),
                    1, numericLegacy, registry)
                val installedPin = ReVancedAsset("v2", "https://github.com/group/patches/releases/download/v2/exact.rvp")
                RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useSpecificVersion = true,
                    selectedVersion = installedPin)
                val repo = Repository(scope, registry, registry)
                repo.existingDestination(false)
                val previousSource = repo.currentSource()
                check(previousSource is JsonPatchBundle && previousSource.endpoint == registry) {
                    "Expected pinned JsonPatchBundle at $registry: ${previousSource::class.simpleName}:${previousSource.endpoint}"
                }
                val previousIdentity = previousSource.changelogHistoryIdentity()
                check(previousIdentity == "$registry|history|channel=RELEASE") {
                    "Expected channel-scoped JSON identity: $previousIdentity"
                }
                val discoveryRows = listOf(
                    PatchBundleChangelogEntry("v8", "Backfill history", 8L, pageUrl = null, hasReleaseBody = true),
                    PatchBundleChangelogEntry("v7", "GitHub page history", 7L,
                        "https://github.com/group/patches/releases/tag/v7", hasReleaseBody = true),
                    PatchBundleChangelogEntry("v6", "Summary history", 6L,
                        "https://github.com/group/patches", hasReleaseBody = false),
                    PatchBundleChangelogEntry("v5", "Mirror history", 5L,
                        "https://github.com/mirror/files/releases/tag/v5", hasReleaseBody = true)
                )
                BundleChangelogStore(folder(1)).write(previousIdentity, discoveryRows)
                val initial = BundleChangelogStore(folder(1)).read(previousIdentity)
                if (initial != discoveryRows.take(3)) {
                    failures += "Discovery pinned JSON numeric sidecar bundleId drift $path $label initial=$initial expected=${discoveryRows.take(3)}"
                    continue
                }
                val nextPin = ReVancedAsset("v3", "https://github.com/group/patches/releases/download/v3/exact.rvp")
                val snapshot = PatchBundleSnapshot(numericLegacy, nextPin, true, backup).apply {
                    displayName = null
                    searchUpdate = false
                }
                val result = runCatching { repo.importBackup(snapshot) }
                val live = repo.currentSource()
                val targetIdentity = live.changelogHistoryIdentity()
                val history = BundleChangelogStore(folder(1)).read(targetIdentity)
                val descriptions = history.map { it.description }
                val expectedDescriptions = listOf("Backfill history", "GitHub page history", "Summary history",
                    "downloaded") + if (backup.isEmpty()) emptyList() else listOf("Backup history")
                val ok = result.isSuccess && live is JsonPatchBundle && live.endpoint == numericLegacy &&
                    targetIdentity == "$numericLegacy|history|channel=RELEASE" &&
                    ExternalBundleMetadataStore.read(1) == null &&
                    descriptions == expectedDescriptions
                if (ok) println("PASS: Discovery pinned JSON numeric reverse migration $path $label")
                else {
                    failures += "Discovery pinned JSON numeric reverse migration $path $label " +
                        "result=$result live=${live::class.simpleName}:${live.endpoint} " +
                        "target=$targetIdentity sidecar=${ExternalBundleMetadataStore.read(1)} " +
                        "descriptions=$descriptions expected=$expectedDescriptions"
                    continue
                }
                val row = repo.dao.props!!
                val retried = runCatching { repo.importBackup(snapshot) }
                val afterRetry = BundleChangelogStore(folder(1)).read(repo.currentSource().changelogHistoryIdentity())
                val retryOk = retried.isSuccess && afterRetry == history && repo.dao.props == row
                if (retryOk) println("PASS: Discovery pinned JSON numeric reverse migration $path $label retry")
                else failures += "Discovery pinned JSON numeric reverse migration $path $label retry retried=$retried " +
                    "row=${repo.dao.props} after=$afterRetry"

                val stale = PatchBundleChangelogEntry("v4", "Stale old channel", 4L,
                    "https://github.com/group/patches/releases/tag/v4", hasReleaseBody = true)
                BundleChangelogStore(folder(1)).write(previousIdentity, listOf(stale))
                val afterOld = BundleChangelogStore(folder(1)).read(targetIdentity)
                val oldOk = afterOld == history
                if (oldOk) println("PASS: Discovery pinned JSON numeric reverse old channel retired $path $label")
                else failures += "Discovery pinned JSON numeric reverse old channel retired $path $label " +
                    "after=${afterOld.map { it.version to it.description }}"

                val listed = runCatching { repo.getChangelogHistory(live) }
                val listedRows = listed.getOrNull().orEmpty()
                val listedOk = listed.isSuccess &&
                    listedRows.any { it.description == "Backfill history" } &&
                    listedRows.any { it.description == "GitHub page history" } &&
                    listedRows.any { it.description == "Summary history" } &&
                    listedRows.none { it.description == "Mirror history" }
                if (listedOk) println("PASS: Discovery pinned JSON numeric reverse history read keeps rows $path $label")
                else failures += "Discovery pinned JSON numeric reverse history read $path $label listed=$listed " +
                    "rows=${listedRows.map { it.version to it.description }}"

                val recorded = runCatching { repo.recordChangelog(live, "v9", targetIdentity) }
                val withRecorded = BundleChangelogStore(folder(1)).read(targetIdentity)
                val recordedOk = recorded.isSuccess && withRecorded.any { it.version == "v9" } &&
                    withRecorded.any { it.description == "Backfill history" } &&
                    withRecorded.any { it.description == "GitHub page history" } &&
                    withRecorded.any { it.description == "Summary history" } &&
                    withRecorded.none { it.description == "Mirror history" }
                if (recordedOk) println("PASS: Discovery pinned JSON numeric reverse recordChangelog keeps history $path $label")
                else failures += "Discovery pinned JSON numeric reverse recordChangelog $path $label recorded=$recorded " +
                    "histories=${withRecorded.map { it.version to it.description }}"

                val restoredEntry = PatchBundleChangelogEntry("v1", "Restored history", 1L,
                    "https://github.com/group/patches/releases/tag/v1", hasReleaseBody = true)
                val restored = runCatching { repo.restoreChangelogHistory(live, listOf(restoredEntry)) }
                val afterRestore = BundleChangelogStore(folder(1)).read(targetIdentity)
                val reopened = BundleChangelogStore(folder(1)).read(targetIdentity)
                val restoreOk = restored.getOrNull() == true &&
                    afterRestore.any { it.description == "Restored history" } &&
                    afterRestore.any { it.description == "Backfill history" } &&
                    afterRestore.any { it.description == "GitHub page history" } &&
                    afterRestore.any { it.description == "Summary history" } &&
                    afterRestore.none { it.description == "Mirror history" } &&
                    reopened == afterRestore
                if (restoreOk) println("PASS: Discovery pinned JSON numeric reverse restore and cold reopen $path $label")
                else failures += "Discovery pinned JSON numeric reverse restore $path $label restored=$restored " +
                    "after=${afterRestore.map { it.version to it.description }} reopened=$reopened"
            }
        }
    } finally {
        productionHistoryIdentities = previousIdentities
    }
    runPinnedJsonNamedReverseMigrationHistoryTests(scope, failures)
}
suspend fun runPinnedJsonNamedReverseMigrationHistoryTests(scope: CoroutineScope, failures: MutableList<String>) {
    val previousIdentities = productionHistoryIdentities
    productionHistoryIdentities = true
    try {
        for (namedLegacy in listOf(
            "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle/group/patches/latest",
            "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v2/bundle/group/patches/latest?channel=stable"
        )) {
            val registry = discoveryRegistryMigration(
                checkNotNull(legacyDiscoveryEndpoint(namedLegacy)),
                sourceUrl = "https://github.com/group/patches",
                isPrerelease = false
            )!!.endpoint
            seed(1)
            ExternalBundleMetadataStore.clear(1)
            ExternalBundleMetadataStore.writeMigration(1,
                Metadata("https://github.com/group/patches", "hydrated", isPrerelease = false, bundleId = 123),
                1, namedLegacy, registry)
            val installedPin = ReVancedAsset("v2", "https://github.com/group/patches/releases/download/v2/exact.rvp")
            RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useSpecificVersion = true,
                selectedVersion = installedPin)
            val repo = Repository(scope, registry, registry)
            repo.existingDestination(false)
            val previousSource = repo.currentSource()
            check(previousSource is JsonPatchBundle && previousSource.endpoint == registry) {
                "Expected pinned JsonPatchBundle at $registry: ${previousSource::class.simpleName}:${previousSource.endpoint}"
            }
            val previousIdentity = previousSource.changelogHistoryIdentity()
            check(previousIdentity == "$registry|history|channel=RELEASE") {
                "Expected channel-scoped JSON identity: $previousIdentity"
            }
            val discoveryRows = listOf(
                PatchBundleChangelogEntry("v8", "Backfill history", 8L, pageUrl = null, hasReleaseBody = true),
                PatchBundleChangelogEntry("v7", "GitHub page history", 7L,
                    "https://github.com/group/patches/releases/tag/v7", hasReleaseBody = true),
                PatchBundleChangelogEntry("v6", "Summary history", 6L,
                    "https://github.com/group/patches", hasReleaseBody = false),
                PatchBundleChangelogEntry("v5", "Mirror history", 5L,
                    "https://github.com/mirror/files/releases/tag/v5", hasReleaseBody = true)
            )
            BundleChangelogStore(folder(1)).write(previousIdentity, discoveryRows)
            val initial = BundleChangelogStore(folder(1)).read(previousIdentity)
            if (initial != discoveryRows.take(3)) {
                failures += "Discovery pinned JSON named reverse migration $namedLegacy initial=$initial expected=${discoveryRows.take(3)}"
                continue
            }
            val nextPin = ReVancedAsset("v3", "https://github.com/group/patches/releases/download/v3/exact.rvp")
            val snapshot = PatchBundleSnapshot(namedLegacy, nextPin, true, emptyList()).apply {
                displayName = null
                searchUpdate = false
            }
            val result = runCatching { repo.importBackup(snapshot) }
            val live = repo.currentSource()
            val targetIdentity = live.changelogHistoryIdentity()
            val history = BundleChangelogStore(folder(1)).read(targetIdentity)
            val descriptions = history.map { it.description }
            val expectedDescriptions = listOf("Backfill history", "GitHub page history", "Summary history", "downloaded")
            val ok = result.isSuccess && live is JsonPatchBundle && live.endpoint == namedLegacy &&
                targetIdentity == "$namedLegacy|history|channel=RELEASE" &&
                ExternalBundleMetadataStore.read(1) == null && descriptions == expectedDescriptions
            if (ok) println("PASS: Discovery pinned JSON named reverse migration $namedLegacy")
            else {
                failures += "Discovery pinned JSON named reverse migration $namedLegacy " +
                    "result=$result live=${live::class.simpleName}:${live.endpoint} target=$targetIdentity " +
                    "sidecar=${ExternalBundleMetadataStore.read(1)} descriptions=$descriptions expected=$expectedDescriptions"
                continue
            }
            val stale = PatchBundleChangelogEntry("v4", "Stale old channel", 4L,
                "https://github.com/group/patches/releases/tag/v4", hasReleaseBody = true)
            BundleChangelogStore(folder(1)).write(previousIdentity, listOf(stale))
            val afterStale = BundleChangelogStore(folder(1)).read(targetIdentity)
            if (afterStale == history) println("PASS: Discovery pinned JSON named reverse old channel retired $namedLegacy")
            else failures += "Discovery pinned JSON named reverse old channel retired $namedLegacy after=${afterStale.map { it.version to it.description }}"
            BundleChangelogStore(folder(1)).write(previousIdentity, emptyList())
            val afterEmpty = BundleChangelogStore(folder(1)).read(targetIdentity)
            if (afterEmpty == history) println("PASS: Discovery pinned JSON named reverse empty old write blocked $namedLegacy")
            else failures += "Discovery pinned JSON named reverse empty old write blocked $namedLegacy after=${afterEmpty.map { it.version to it.description }}"
            val fresh = PatchBundleChangelogEntry("v9", "Fresh named target history", 90L,
                "https://github.com/group/patches/releases/tag/v9", hasReleaseBody = true)
            val merged = mergePatchBundleChangelogs(BundleChangelogStore(folder(1)).read(targetIdentity), listOf(fresh), 20)
            BundleChangelogStore(folder(1)).write(targetIdentity, merged)
            val afterFresh = BundleChangelogStore(folder(1)).read(targetIdentity)
            if (afterFresh == listOf(fresh) + history) println("PASS: Discovery pinned JSON named reverse target write works $namedLegacy")
            else failures += "Discovery pinned JSON named reverse target write works $namedLegacy after=${afterFresh.map { it.version to it.description }}"
        }
    } finally {
        productionHistoryIdentities = previousIdentities
    }
}
suspend fun runReverseMigrationHistoryHandoffRaceTest(scope: CoroutineScope, failures: MutableList<String>, legacy: String, stable: String) {
    val previousIdentities = productionHistoryIdentities
    productionHistoryIdentities = true
    try {
        seed(1)
        ExternalBundleMetadataStore.clear(1)
        ExternalBundleMetadataStore.writeMigration(1,
            Metadata("https://github.com/group/patches", "hydrated", isPrerelease = false, bundleId = 123),
            1, legacy, stable)
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
        val repo = Repository(scope, stable, stable)
        repo.existingDestination(false)
        val ownerSource = repo.currentSource()
        val ownerIdentity = ownerSource.changelogHistoryIdentity()
        check(ownerIdentity.contains("|history|owner=")) { "Expected owner identity: $ownerIdentity" }
        val discovery = PatchBundleChangelogEntry("v5", "Discovery history", 5L,
            "https://github.com/group/patches/releases/tag/v5", hasReleaseBody = true)
        BundleChangelogStore(folder(1)).write(ownerIdentity, listOf(discovery))
        check(BundleChangelogStore(folder(1)).read(ownerIdentity) == listOf(discovery))
        val pin = ReVancedAsset("v3", "https://github.com/group/patches/releases/download/v3/exact.rvp")
        val snapshot = PatchBundleSnapshot(legacy, pin, true, emptyList()).apply {
            displayName = null
            searchUpdate = false
        }
        val targetIdentity = "$legacy|history|channel=RELEASE"
        val oldMark = "\\"identity\\":\\"" + ownerIdentity + "\\""
        val targetMark = "\\"identity\\":\\"" + targetIdentity + "\\""
        val oldPaused = java.util.concurrent.CountDownLatch(1)
        val releaseOld = java.util.concurrent.CountDownLatch(1)
        val handoffWritten = java.util.concurrent.CountDownLatch(1)
        val paused = java.util.concurrent.atomic.AtomicBoolean(false)
        historyWriteHook = { file, text ->
            if (file.name == "changelog_history.json") {
                if (text.contains(oldMark) && paused.compareAndSet(false, true)) {
                    oldPaused.countDown()
                    check(releaseOld.await(15, java.util.concurrent.TimeUnit.SECONDS))
                }
                if (text.contains(targetMark)) handoffWritten.countDown()
            }
        }
        val oldWriter = scope.async(Dispatchers.Default) {
            repo.recordChangelog(ownerSource, "v4", ownerIdentity)
        }
        check(kotlinx.coroutines.withContext(Dispatchers.Default) {
            oldPaused.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }) { "Old history writer did not reach disk write" }
        val migration = scope.async(Dispatchers.Default) {
            runCatching { repo.importBackup(snapshot) }
        }
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            handoffWritten.await(2, java.util.concurrent.TimeUnit.SECONDS)
        }
        releaseOld.countDown()
        val oldResult = runCatching {
            kotlinx.coroutines.withTimeoutOrNull(15_000) { oldWriter.await() }
        }
        val migrationResult = runCatching {
            kotlinx.coroutines.withTimeoutOrNull(15_000) { migration.await() }
        }
        val live = repo.currentSource()
        val history = BundleChangelogStore(folder(1)).read(targetIdentity)
        val versions = history.map { it.version }.toSet()
        val ok = oldResult.getOrNull() != null &&
            migrationResult.getOrNull()?.getOrNull() != null &&
            live is JsonPatchBundle && live.endpoint == legacy &&
            ExternalBundleMetadataStore.read(1) == null &&
            "v5" in versions && "v4" in versions &&
            history.any { it.description == "Discovery history" } &&
            history.any { it.version == "v4" && it.description == "downloaded" }
        if (ok) println("PASS: Discovery reverse migration handoff serializes concurrent history writes")
        else failures += "Discovery reverse migration handoff serializes concurrent history writes " +
            "old=$oldResult migration=$migrationResult live=${live::class.simpleName}:${live.endpoint} " +
            "sidecar=${ExternalBundleMetadataStore.read(1)} " +
            "history=${history.map { it.version to it.description }}"
        if (ok) {
            val stale = PatchBundleChangelogEntry("v6", "Stale old owner", 60L,
                "https://github.com/group/patches/releases/tag/v6", hasReleaseBody = true)
            BundleChangelogStore(folder(1)).write(ownerIdentity, listOf(stale))
            val afterStale = BundleChangelogStore(folder(1)).read(targetIdentity)
            if (afterStale == history) println("PASS: Discovery reverse migration race old owner retired")
            else failures += "Discovery reverse migration race old owner retired after=${afterStale.map { it.version to it.description }}"
            BundleChangelogStore(folder(1)).write(ownerIdentity, emptyList())
            val afterEmpty = BundleChangelogStore(folder(1)).read(targetIdentity)
            if (afterEmpty == history) println("PASS: Discovery reverse migration race empty owner write blocked")
            else failures += "Discovery reverse migration race empty owner write blocked after=${afterEmpty.map { it.version to it.description }}"
        }
    } finally {
        historyWriteHook = null
        productionHistoryIdentities = previousIdentities
    }
}
fun main() = runBlocking {
    fun Repository() = Repository(this)
    val old = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v1/bundle"
    val named = RemotePatchBundle(1, "$old/group/patches.git/latest")
    val numeric = RemotePatchBundle(1, "$old/42")
    val saved = "https://gitlab.com/group/patches"
    for (host in listOf("mirror.example", "github.com", "gitlab.com")) {
        val metadata = Metadata(null, "https://$host/group/patches/releases/download/v1/bundle.rvp")
        check(settingsSource(named, metadata) == "https://github.com/group/patches.git")
        check(settingsSource(numeric, metadata) == null)
        check(settingsSource(named, metadata.copy(sourceUrl = saved)) == saved)
        check(settingsSource(numeric, metadata.copy(sourceUrl = saved)) == saved)
    }
    val staleMetadata = Metadata("https://github.com/stale/page", "https://example.org/file.rvp", ownerName = "example")
    check(settingsSource(numeric, staleMetadata) == null) { "Conflicting numeric settings must not select stale/page" }
    check(settingsSource(numeric, staleMetadata.copy(sourceUrl = "https://github.com/Example/Patches.git")) != null)
    println("PASS: Numeric picker refuses conflicting saved source but accepts GitHub aliases")
    for (success in listOf(false, true)) {
        ExternalBundleMetadataStore.metadata = "old"
        val repo = Repository().apply { this.success = success }
        val change = async { repo.change() }
        repo.started.await()
        check(repo.dao.props!!.source == originalUrl)
        repo.finish.complete(Unit)
        check(change.await() == success && !repo.usedMeteredConsent)
        check(repo.dao.props!!.source == if (success) targetUrl else originalUrl)
        check(ExternalBundleMetadataStore.metadata == if (success) "candidate" else "old")
    }
    for (cancel in listOf(false, true)) {
        ExternalBundleMetadataStore.metadata = "old"
        val repo = Repository().apply { this.cancel = cancel }
        val change = async { runCatching { repo.change() } }
        repo.started.await()
        ExternalBundleMetadataStore.metadata = "active refresh"
        repo.finish.complete(Unit)
        val result = change.await()
        if (cancel) check(result.exceptionOrNull() is CancellationException) else check(!result.getOrThrow())
        check(ExternalBundleMetadataStore.metadata == "active refresh") { "Failed selection undid an active refresh" }
    }
    val failures = mutableListOf<String>()
    for (fault in listOf("once", "cancel", "newer", "persistent", "rollback")) {
        val name = "Discovery post-commit reload $fault"
        ExternalBundleMetadataStore.metadata = "active"
        val repo = Repository(this, originalUrl, "picker").apply {
            success = true
            finish.complete(Unit)
            dao.reloadFault = fault
            if (fault == "rollback") dao.fail = "commit"
        }
        val screen = Settings(repo.currentSource(), repo)
        screen.compose()
        val result = runCatching { withTimeout(5000) { repo.changeToPreview() } }
        if (fault == "cancel") check(result.exceptionOrNull() is CancellationException &&
            result.exceptionOrNull()?.message == "reload")
        else check(!result.getOrThrow() && repo.lastResult?.error == if (fault == "rollback") "commit" else "reload")
        check(repo.untouched() && repo.dao.upserts == 1)
        val expected = when (fault) { "rollback" -> originalUrl; "newer" -> "other"; else -> targetUrl }
        check(repo.dao.props!!.source == expected)
        check(ExternalBundleMetadataStore.metadata == if (fault == "rollback") "active" else "candidate")
        val calls = repo.dao.reloadCalls
        val live = repo.currentEndpoint()
        if (fault == "persistent") {
            repo.dao.reloadFault = ""
            check(!repo.changeToPreview() && repo.dao.upserts == 1)
        }
        val recovered = when (fault) {
            "rollback" -> calls == 0 && live == originalUrl && repo.dao.injections == 1
            "persistent" -> calls == 2 && repo.currentEndpoint() == targetUrl
            else -> calls == 2 && live == expected
        }
        if (!recovered) {
            failures += "$name calls=$calls live=$live row=$expected"
            continue
        }
        if (fault != "newer") {
            repo.dao.reloadFault = ""
            repo.dao.fail = ""
            screen.source = repo.currentSource()
            screen.compose()
            withTimeout(5000) { screen.submit(false) }
            check(repo.published() && repo.currentEndpoint() == repo.dao.props!!.source &&
                repo.currentEndpoint() == if (fault == "rollback") targetUrl else originalUrl)
        }
        println("PASS: $name")
    }
    // The sidecar is already present, but Room still contains the original manifest URL.
    ExternalBundleMetadataStore.metadata = "example"
    val legacyPath = "$old/example/patches"
    val registry = originalUrl.replace("group", "example")
    for ((label, endpoint, version) in listOf(
        Triple("legacy pin", "$legacyPath/dev%2Fbuild", "dev/build"),
        Triple("clone alias", "$legacyPath.git/dev+build", "dev+build"),
        Triple("path wins", "$legacyPath/dev%2Fbuild?version=other", "dev/build"),
        Triple("registry pin", registry.replace("version=latest", "version=dev%2Fbuild"), "dev/build"),
        Triple("legacy stable", "$legacyPath/LaTeSt", null),
        Triple("legacy preview", "$legacyPath/latest?prerelease=true", null),
        Triple("registry latest", registry.replace("channel=stable", "channel=any"), null)
    )) {
        val repo = Repository(this, endpoint, "picker")
        val screen = Settings(repo.currentSource(), repo)
        screen.compose()
        val name = "Discovery displayed selection $label"
        val shown = screen.displayed()
        val exact = version != null
        val latest = label == "registry latest"
        if (shown == listOf(label == "legacy preview", !exact && !latest, latest, !exact, exact, true, version)) {
            println("PASS: $name")
        } else failures += "$name displayed=$shown"
    }

    for (fault in listOf("committed", "cancelAfterCommit", "deferred", "newer")) {
        val name = "Discovery settings reconcile $fault before retry"
        ExternalBundleMetadataStore.metadata = "active"
        val repo = Repository(this, originalUrl, "picker").apply {
            success = true
            finish.complete(Unit)
            dao.fail = if (fault == "cancelAfterCommit") fault else "committed"
            if (fault == "deferred") dao.readFaults = 2
            if (fault == "newer") dao.renameAt = "afterCommit"
        }
        val screen = Settings(repo.currentSource(), repo)
        screen.compose()
        val result = runCatching { repo.changeToPreview() }
        if (fault == "cancelAfterCommit") check(result.exceptionOrNull() is CancellationException)
        else check(!result.getOrThrow() && repo.lastResult?.error == "committed")
        check(repo.dao.injections == 1 && repo.untouched())
        val expected = if (fault == "newer") "other" else targetUrl
        check(repo.dao.props!!.source == expected)
        repo.dao.fail = ""
        if (fault == "deferred") {
            check(repo.dao.failedReads == 2 && repo.currentEndpoint() == originalUrl)
            check(!repo.changeToPreview()) // Reject stale consent, but refresh the live selection.
        }
        val reconciled = repo.currentEndpoint() == expected
        if (fault != "newer") {
            screen.source = repo.currentSource()
            screen.compose()
            screen.submit(false)
        }
        if (reconciled && (if (fault == "newer") repo.dao.upserts == 1 else
                repo.published() && repo.dao.props!!.source == originalUrl && repo.currentEndpoint() == originalUrl)) {
            println("PASS: $name")
        } else failures += "$name live=${repo.currentEndpoint()} row=${repo.dao.props!!.source}"
    }
    for (pin in listOf(false, true)) {
        val store = ExternalBundleMetadataStore
        store.metadata = "old"
        val repo = Repository(this, numeric.endpoint, "picker").apply { success = true; finish.complete(Unit) }
        val screen = Settings(numeric, repo)
        screen.compose()
        // History replaced the sidecar while the same numeric row stayed on screen.
        store.metadata = "foreign"
        screen.submit(pin)
        val name = "Discovery retained settings reject stale publisher and retry pin=$pin"
        if (repo.started.isCompleted || store.metadata != "foreign" || repo.dao.props!!.source != numeric.endpoint) {
            failures += "$name: stale selection reached download"
            continue
        }
        screen.compose()
        screen.submit(pin)
        val expected = ExternalBundlesEndpoints.latestBundleUrl(ExternalBundlesEndpoints.REGISTRY_HOST,
            saved, if (pin) null else true)!!.replace("version=latest", if (pin) "version=v1" else "version=latest")
        if (repo.published() && repo.dao.props!!.source == expected) println("PASS: $name")
        else failures += "$name: retry did not use the new publisher"
    }
    for (path in listOf("/api/v3/bundle", "/API/V3/BUNDLE")) {
        val endpoint = "https://${ExternalBundlesEndpoints.REGISTRY_HOST}$path?version=latest&channel=stable"
        val bundle = RemotePatchBundle(1, endpoint)
        val metadata = Metadata(null, "https://github.com/mirror/files/releases/download/v1/test.rvp", ownerName = "example")
        val matching = metadata.copy(sourceUrl = saved, ownerName = "group")
        check(hydrationSource(bundle, matching) == saved && settingsSource(bundle, matching) == saved)
        val conflicting = metadata.copy(sourceUrl = "https://github.com/stale/page")
        for ((action, result) in listOf("settings" to settingsSource(bundle, conflicting),
                "hydration" to hydrationSource(bundle, conflicting))) {
            val name = "Discovery $action refuses a conflicting saved publisher $path"
            if (result == null) println("PASS: $name") else failures += "$name selected $result"
        }
        check(hydrationSource(RemotePatchBundle(1, "$endpoint&source_url=$saved"), metadata) == saved)
        check(settingsSource(bundle, metadata) == null)
        val target = hydrationSource(bundle, metadata)
        if (target == null) println("PASS: Discovery hydration rejects artifact publisher $path")
        else failures += "hydration $path selected $target"
    }
    for ((fault, writer) in listOf("commit" to "", "committed" to "", "cancelCommit" to "",
        "commit" to "rollback", "commit" to "newer")) {
        ExternalBundleMetadataStore.metadata = "active"
        val repo = Repository().apply {
            success = true; finish.complete(Unit); dao.fail = fault; dao.renameAt = writer; dao.readFaults = 1
        }
        val result = runCatching { repo.change() }
        check(repo.dao.injections == 1 && repo.dao.failedReads == 1 && repo.untouched() && repo.clears == 0)
        if (fault == "cancelCommit") check(result.exceptionOrNull() is CancellationException)
        else check(!result.getOrThrow() && repo.lastResult?.error == fault)
        val row = repo.dao.props!!
        check(row.source == if (fault == "committed") targetUrl else originalUrl)
        if (writer.isNotEmpty()) check(row.displayName == "Renamed")
        if (writer == "newer") check(row.versionHash == "v3")
        val expected = if (fault == "committed" || writer == "newer") "candidate" else "active"
        val name = "Discovery durable read after $fault writer=${writer.ifEmpty { "original" }}"
        if (repo.dao.reads == 5 && ExternalBundleMetadataStore.metadata == expected) println("PASS: $name")
        else failures += "$name reads=${repo.dao.reads} metadata=${ExternalBundleMetadataStore.metadata}"
    }
    val edits = mapOf<String, (PatchBundleEntity) -> PatchBundleEntity>(
        "" to { it },
        "rename" to { it.copy(displayName = "Renamed") },
        "reorder" to { it.copy(sortOrder = 42) },
        "disable" to { it.copy(enabled = false) },
        "auto" to { it.copy(autoUpdate = false) },
        "search" to { it.copy(searchUpdate = false) },
        "notify" to { it.copy(lastNotifiedVersion = "v4") },
        "newer version" to { it.copy(versionHash = "v3") },
        "newer source" to { it.copy(source = "other") },
        "newer commit" to { it.copy(updatedAt = 42L) }
    )
    for (fault in listOf("commit", "committed")) for ((edit, applyEdit) in edits) {
        ExternalBundleMetadataStore.metadata = "active"
        val repo = Repository().apply {
            success = true; finish.complete(Unit); dao.fail = fault; dao.readFaults = 2
        }
        check(!repo.change() && repo.lastResult?.error == fault)
        check(repo.dao.injections == 1 && ExternalBundleMetadataStore.metadata == "candidate")
        repo.dao.fail = ""
        check(repo.dao.failedReads == 2)
        val durable = repo.dao.props!!
        check(durable.source == if (fault == "committed") targetUrl else originalUrl)
        val edited = applyEdit(durable)
        check(edit.isEmpty() || edited != durable)
        repo.dao.props = edited
        repo.dao.readFaults = 0
        repo.success = false
        val reads = repo.dao.reads
        check(!repo.change())
        val expected = if (fault == "committed" || edit.startsWith("newer")) "candidate" else "active"
        val name = "Discovery pending recovery after $fault $edit".trimEnd()
        check(repo.dao.props == edited && repo.dao.reads == reads + 2)
        if (ExternalBundleMetadataStore.metadata == expected) {
            println("PASS: $name")
        } else failures += "$name failedReads=${repo.dao.failedReads} metadata=${ExternalBundleMetadataStore.metadata}"
    }
    for (outcome in listOf("rollback", "committed", "newer")) for (field in listOf("createdAt", "updatedAt")) {
        ExternalBundleMetadataStore.metadata = "active"
        val repo = Repository().apply {
            success = true; finish.complete(Unit); dao.readFaults = 2
            dao.fail = if (outcome == "committed") "committed" else "commit"
            dao.props = dao.props!!.copy(createdAt = 10L, updatedAt = 20L)
        }
        val dao = repo.dao
        check(!repo.change() && repo.lastResult?.error == dao.fail)
        check(dao.injections == 1 && dao.failedReads == 2 && dao.upserts == 1)
        check(ExternalBundleMetadataStore.metadata == "candidate")
        dao.fail = ""
        check(dao.props!!.source == if (outcome == "committed") targetUrl else originalUrl)
        if (outcome == "newer") {
            // A second publication can reuse the same endpoint, name and version.
            dao.upsert(dao.props!!.copy(updatedAt = 42L))
            ExternalBundleMetadataStore.metadata = "replacement"
        }
        val current = dao.props!!.copy(displayName = "Renamed", autoUpdate = false, sortOrder = 3)
        dao.props = current
        val writes = dao.upserts
        val source = RemotePatchBundle(current.uid, current.source)
        val created = 100L.takeIf { field == "createdAt" }
        val updated = 200L.takeIf { field == "updatedAt" }
        val name = "Discovery timestamp restore $field after $outcome"
        dao.readFaults++
        repo.updateTimestamps(source, created, updated)
        check(dao.failedReads == 3 && dao.upserts == writes && dao.props == current)
        check(ExternalBundleMetadataStore.metadata == if (outcome == "newer") "replacement" else "candidate")
        println("PASS: $name unreadable")
        repo.updateTimestamps(source, created, updated)
        check(dao.upserts == writes + 1 && dao.props == current.copy(
            createdAt = created ?: current.createdAt, updatedAt = updated ?: current.updatedAt))
        val atWrite = ExternalBundleMetadataStore.metadata
        repo.success = false
        check(!repo.change())
        val expected = when (outcome) {
            "rollback" -> "active"
            "newer" -> "replacement"
            else -> "candidate"
        }
        if (atWrite == expected && ExternalBundleMetadataStore.metadata == expected) println("PASS: $name")
        else failures += "$name atWrite=$atWrite afterRetry=${ExternalBundleMetadataStore.metadata}"
    }
    val legacy = "$old/group/patches/latest"
    val stable = discoveryRegistryMigration(legacyDiscoveryEndpoint(legacy)!!)!!.endpoint
    val preview = stable.replace("channel=stable", "channel=prerelease")
    check(preview != stable)
    val sidecar = ExternalBundleMetadataStore
    seed(1)
    val mapper = Repository()
    sidecar.clear(1)
    sidecar.writeMigration(1, Metadata("https://github.com/group/patches", "hydrated"), 1, legacy, stable)
    val migrated = ExternalGraphqlPatchBundle(1, stable)
    fun mapped(vararg sources: RemotePatchBundle, backup: List<String> = listOf(legacy)): Boolean {
        val initialSources = sources.toList()
        val candidates = backup.map { PatchBundleSnapshot(it, null, false) }
        val patchBundleRepository = mapper
        // INDEX
        return endpointToSource[legacy] != null && legacy !in conflicts
    }
    for ((label, rows) in listOf(
        "verified" to listOf(migrated),
        "reused UID" to listOf(ExternalGraphqlPatchBundle(2, stable)),
        "channel" to listOf(ExternalGraphqlPatchBundle(1, preview)),
        "publisher" to listOf(ExternalGraphqlPatchBundle(1, stable.replace("github.com", "gitlab.com"))),
        "tag" to listOf(ExternalGraphqlPatchBundle(1, stable.replace("version=latest", "version=v1"))),
        "ambiguous target" to listOf(migrated, ExternalGraphqlPatchBundle(2, stable)),
        "ambiguous origin" to listOf(migrated, JsonPatchBundle(2, legacy, RepositoryBundleSettings()))
    )) {
        val name = "Discovery restore alias $label"
        if (mapped(*rows.toTypedArray()) == (label == "verified")) println("PASS: $name") else failures += name
    }
    check(!mapped(migrated, backup = listOf(legacy, stable)))
    println("PASS: Discovery restore alias conflicting backup")
    runLegacyGraphqlBindingTests(this, failures, legacy, stable, preview)
    val ordinary = BundleChangelogStore(folder(1))
    val savedNotes = listOf(PatchBundleChangelogEntry("v1", "backup"))
    ordinary.write(stable, listOf(PatchBundleChangelogEntry("v7", "local")))
    check(ordinary.restore(stable, savedNotes, 10) && BundleChangelogStore(folder(1)).read(stable) == savedNotes)
    println("PASS: Discovery ordinary restore replaces local history")
    for (scenario in listOf("pin", "unpin", "partial", "partial empty")) {
        seed(1)
        seed(2)
        sidecar.clear(1)
        val partial = scenario.startsWith("partial")
        val pin = scenario == "pin"
        RepositoryBundleSettingsStore.saved = if (pin) RepositoryBundleSettings() else
            RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = ReVancedAsset("v6"))
        RepositoryBundleSettingsStore.siblingSaved = RepositoryBundleSettings()
        val repo = Repository(this, legacy, stable)
        repo.downloadedVersion = "v2"
        repo.emptyHydration = scenario.endsWith("empty")
        repo.existingDestination(partial)
        val input = PatchBundleSnapshot(legacy, if (pin) ReVancedAsset("v2") else null, false).apply { searchUpdate = false }
        val sibling = if (!partial) null else PatchBundleSnapshot("sibling", ReVancedAsset("v3"), true).apply {
            displayName = null
            searchUpdate = false
        }
        if (partial) repo.dao.restoreFault = "second source"
        val result = runCatching { repo.importBackup(input, sibling) }
        check(result.isFailure == partial && repo.dao.injections == (if (partial) 1 else 0)) { "$scenario: $result" }
        val first = repo.dao.props!!
        check(first.source == (if (pin) legacy else stable) && first.versionHash == "v2" && repo.records == 1)
        val expected = listOf(PatchBundleChangelogEntry("v2", "downloaded"), PatchBundleChangelogEntry("v1", "saved notes"))
        suspend fun export() = repo.getChangelogHistory(repo.reopen())
        val before = export()
        val name = "Discovery $scenario cold export"
        if (!first.enabled && first.displayName == "Restored" && before == expected && repo.ordered == listOf(1)) {
            println("PASS: $name")
        } else failures += "$name enabled=${first.enabled} display=${first.displayName} order=${repo.ordered} notes=$before"
        repo.dao.restoreFault = ""
        repo.existingDestination(partial)
        val retry = runCatching { repo.importBackup(input, sibling) }
        val after = export()
        val retryName = "Discovery $scenario retry"
        if (retry.isSuccess && repo.creations == 0 && repo.dao.props == first && after == expected &&
            repo.ordered == (if (partial) listOf(2, 1) else listOf(1)) && (!partial || repo.dao.siblingRow.versionHash == "v3")) {
            println("PASS: $retryName")
        } else failures += "$retryName result=$retry creations=${repo.creations} order=${repo.ordered} " +
            "notes=$after unchanged=${repo.dao.props == first} sibling=${repo.dao.siblingRow.versionHash}"
    }
    // Migrate outside import as well. A failed marker write must leave Room on the legacy URL.
    seed(1)
    sidecar.clear(1)
    RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useLatest = true)
    val offline = Repository(this, legacy, stable).apply { emptyHydration = true }
    offline.existingDestination(false)
    val blockedMarker = folder(1).resolve(sidecar.FILE_NAME)
    check(blockedMarker.mkdir())
    offline.migrate()
    val stayed = offline.dao.props!!.source == legacy && offline.currentEndpoint() == legacy
    check(blockedMarker.delete())
    offline.migrate()
    sidecar.forget()
    val reopened = offline.reopen()
    val offlineName = "Discovery empty migration retry after blocked marker"
    if (stayed && reopened is JsonPatchBundle && reopened.endpoint == stable && mapped(reopened) &&
        !mapped(JsonPatchBundle(1, preview, RepositoryBundleSettings())) &&
        !mapped(JsonPatchBundle(1, stable.replace("version=latest", "version=v1"), RepositoryBundleSettings())) &&
        !mapped(JsonPatchBundle(2, stable, RepositoryBundleSettings()))) println("PASS: $offlineName")
    else failures += "$offlineName stayed=$stayed endpoint=${reopened.endpoint}"
    for (scenario in listOf("pin", "hydrate", "rollback", "replacement", "duplicate", "ordinary", "other origin", "lost origin")) {
        seed(1)
        sidecar.clear(1)
        val name = "Discovery empty migration cold $scenario"
        if (scenario == "ordinary") {
            if (!mapped(JsonPatchBundle(1, stable, RepositoryBundleSettings()))) println("PASS: $name")
            else failures += name
            continue
        }
        val origin = if (scenario == "other origin") legacy.replace("latest", "LaTeSt") else legacy
        check(discoveryRegistryMigration(legacyDiscoveryEndpoint(origin)!!)!!.endpoint == stable)
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = ReVancedAsset("v6"))
        val repo = Repository(this, origin, stable)
        repo.emptyHydration = true
        repo.existingDestination(false)
        val unpin = PatchBundleSnapshot(origin, null, true).apply { displayName = null; searchUpdate = false }
        repo.importBackup(unpin)
        fun cold() {
            sidecar.forget()
            check(repo.reopen().endpoint == repo.dao.props!!.source)
        }
        cold()
        check(repo.reopen() is JsonPatchBundle && repo.dao.props!!.source == stable && sidecar.metadata == null)
        repo.existingDestination(false)
        if (scenario == "other origin") {
            if (!mapped(repo.reopen())) println("PASS: $name") else failures += name
            continue
        }
        repo.emptyHydration = false
        val hydrate = scenario == "hydrate"
        if (hydrate) {
            repo.migrate()
            cold()
            check(repo.reopen() is ExternalGraphqlPatchBundle && sidecar.metadata == "hydrated")
            repo.existingDestination(false)
        }
        val pin = ReVancedAsset("v2", "https://github.com/group/patches/releases/download/v2/exact.rvp")
        val input = if (hydrate) unpin else PatchBundleSnapshot(legacy, pin, true).apply { displayName = null; searchUpdate = false }
        val before = disk(1)
        val row = repo.dao.props!!
        if (scenario == "rollback") repo.dao.fail = "cancelCommit"
        if (scenario == "lost origin") repo.dao.restoreFault = scenario
        if (scenario == "duplicate") repo.dao.restoreFault = "pin duplicate"
        if (scenario == "replacement") repo.dao.restoreFault = "unpin staged replacement"
        val result = runCatching { repo.importBackup(input) }
        if (scenario == "lost origin") {
            if (result.isFailure && repo.callbacks == 2 && repo.dao.props == row && repo.creations == 0 &&
                disk(1) == before - sidecar.FILE_NAME && !mapped(repo.reopen())) println("PASS: $name")
            else failures += "$name callbacks=${repo.callbacks} result=$result"
            continue
        }
        if (scenario == "replacement" || scenario == "duplicate") {
            val safe = if (scenario == "replacement") sidecar.metadata == "foreign" else
                repo.dao.hasSibling && repo.dao.siblingRow.source == legacy && disk(1) == before
            if (result.isFailure && repo.callbacks == 2 && repo.dao.props == row && safe && repo.creations == 0) println("PASS: $name")
            else failures += "$name safe=$safe result=$result"
            continue
        }
        if (scenario == "rollback") {
            cold()
            if (result.isSuccess || repo.dao.injections != 1 || disk(1) != before || repo.dao.props != row || !mapped(repo.reopen())) {
                failures += "$name result=$result injections=${repo.dao.injections}"
                continue
            }
            repo.dao.fail = ""
            repo.existingDestination(false)
            repo.importBackup(input)
        }
        cold()
        repo.existingDestination(false)
        val first = repo.dao.props!!
        val attempts = repo.attempts
        val retry = runCatching { repo.importBackup(input) }
        val after = repo.reopen()
        val valid = if (hydrate) after is ExternalGraphqlPatchBundle && first == row && mapped(after)
            else after is JsonPatchBundle && after.endpoint == legacy && after.selectedVersion == pin && first.versionHash == pin.version &&
                folder(1).resolve("installed_artifact_url").readText() == pin.downloadUrl && !sidecar.matchesMigration(1, 1, legacy, stable)
        if (valid && (result.isSuccess || scenario == "rollback") && retry.isSuccess && repo.creations == 0 &&
            repo.dao.props == first && repo.attempts == attempts && repo.ordered == listOf(1)) println("PASS: $name")
        else failures += "$name valid=$valid creations=${repo.creations} retry=$retry endpoint=${first.source}"
    }
    for (fault in listOf("success", "download", "commit", "replacement", "duplicate", "changed")) {
        seed(1)
        sidecar.clear(1)
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = ReVancedAsset("v6"))
        val repo = Repository(this, legacy, stable)
        repo.existingDestination(false)
        val unpin = PatchBundleSnapshot(legacy, null, true).apply { displayName = null; searchUpdate = false }
        repo.importBackup(unpin)
        check(repo.reopen() is ExternalGraphqlPatchBundle && sidecar.matchesMigration(1, 1, legacy, stable))
        // Rebuild the source from the durable row and sidecar before importing the older export.
        repo.existingDestination(false)
        val migratedSource = repo.currentSource()
        val previous = repo.dao.props!!
        val before = disk(1)
        val pin = ReVancedAsset("v2", "https://github.com/group/patches/releases/download/v2/exact.rvp")
        val snapshot = PatchBundleSnapshot(legacy, pin, true).apply { displayName = null; searchUpdate = false }
        repo.downloadedVersion = pin.version
        if (fault == "duplicate" || fault == "changed") repo.dao.restoreFault = "pin $fault"
        repo.downloadFailure = fault == "download"
        repo.dao.fail = if (fault == "commit") "cancelCommit" else ""
        val attempts = repo.attempts
        val result = runCatching { repo.importBackup(snapshot, stale = fault == "replacement") }
        val name = "Discovery migrated JSON pin $fault"
        if (fault == "replacement") {
            if (result.isFailure && repo.dao.props!!.source == "replacement" && repo.creations == 0 &&
                RepositoryBundleSettingsStore.saved.useLatest && repo.callbacks == 1) println("PASS: $name")
            else failures += "$name result=$result"
            continue
        }
        if (fault == "duplicate" || fault == "changed") {
            val unchanged = if (fault == "duplicate") repo.dao.hasSibling && repo.dao.siblingRow.source == legacy && disk(1) == before
                else sidecar.metadata == "newer" && disk(1) - sidecar.FILE_NAME == before - sidecar.FILE_NAME
            if (result.isFailure && repo.callbacks == 2 && repo.dao.props == previous && repo.creations == 0 &&
                unchanged && repo.reopen() is ExternalGraphqlPatchBundle) println("PASS: $name")
            else failures += "$name result=$result callbacks=${repo.callbacks} unchanged=$unchanged"
            continue
        }
        if (fault != "success") {
            if (result.isSuccess || repo.attempts != attempts + 1 || repo.dao.props != previous || disk(1) != before ||
                repo.dao.injections != (if (fault == "commit") 1 else 0) || repo.reopen() !is ExternalGraphqlPatchBundle ||
                !sidecar.matchesMigration(1, 1, legacy, stable)) {
                failures += "$name result=$result attempts=${repo.attempts - attempts} injected=${repo.dao.injections}"
                continue
            }
            repo.downloadFailure = false
            repo.dao.fail = ""
            repo.importBackup(snapshot)
        }
        val cold = repo.reopen()
        val version = ZipFile(folder(1).resolve("patches.jar")).use { it.getInputStream(it.getEntry("classes.dex")).readBytes().decodeToString() }
        if ((fault != "success" || result.isSuccess) && repo.creations == 0 && repo.dao.props!!.uid == 1 &&
            repo.dao.props!!.source == legacy && repo.dao.props!!.versionHash == pin.version && version == pin.version &&
            (repo.selected as? JsonPatchBundle)?.selectedVersion == pin && cold is JsonPatchBundle && cold.selectedVersion == pin &&
            (repo.currentSource() as? JsonPatchBundle)?.selectedVersion == pin && cold.useSpecificVersion && sidecar.metadata == null &&
            folder(1).resolve("installed_artifact_url").readText() == pin.downloadUrl && !migratedSource.ownsDiscoveryMetadata() &&
            !sidecar.matchesMigration(1, 1, legacy, stable) && repo.restored == (1 to legacy)) println("PASS: $name")
        else failures += "$name result=$result version=$version cold=${cold::class.simpleName} selected=${repo.selected?.endpoint}"
    }
    runLegacyGraphqlImportTests(this, failures, legacy, stable, preview)
    runPinnedLegacyJsonTests(this, failures, legacy, stable, preview)
    for (fault in listOf("rollback", "late", "newer", "existing")) {
        seed(1)
        sidecar.clear(1)
        val existing = fault == "existing"
        if (existing) sidecar.metadata = "active"
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = ReVancedAsset("v6"))
        val before = disk(1)
        val repo = Repository(this, if (existing) stable else legacy, preview)
        val dao = repo.dao
        dao.readFaults = 100
        if (existing) {
            repo.success = true
            repo.finish.complete(Unit)
            dao.fail = "commit"
            check(!repo.change())
        } else {
            repo.existingDestination(false)
            dao.restoreFault = if (fault == "late") "unpin unresolved late" else "unpin unresolved commit reads"
            val input = PatchBundleSnapshot(legacy, null, true).apply { displayName = null; searchUpdate = false }
            check(runCatching { repo.importBackup(input) }.isFailure)
        }
        check(repo.pending() && dao.injections == 1)
        val dir = folder(1)
        val published = checkNotNull(sidecar.read(dir))
        sidecar.updateIcons(dir, published, "fresh", "avatar")
        val refreshed = checkNotNull(sidecar.read(dir))
        check(refreshed.iconUrl == "fresh" && refreshed.ownerAvatarUrl == "avatar")
        if (fault == "newer") sidecar.write(dir, refreshed.copy(downloadUrl = "other"))
        dao.readFaults = 0
        dao.restoreFault = ""
        dao.fail = ""
        repo.recover()
        val cold = repo.reopen()
        val latest = sidecar.read(dir)
        val ok = when (fault) {
            "rollback" -> disk(1) == before && latest == null && !sidecar.matchesMigration(1, 1, legacy, stable) &&
                cold is JsonPatchBundle && cold.selectedVersion?.version == "v6" && repo.currentSource() is JsonPatchBundle
            "late" -> latest == refreshed && cold is ExternalGraphqlPatchBundle && dao.props!!.versionHash == "v7" &&
                sidecar.matchesMigration(1, 1, legacy, stable) && !RepositoryBundleSettingsStore.saved.useSpecificVersion
            "existing" -> latest?.downloadUrl == "active" && latest.iconUrl == "fresh" && latest.ownerAvatarUrl == "avatar"
            else -> latest == refreshed.copy(downloadUrl = "other")
        }
        val name = "Discovery deferred icon $fault"
        if (ok && !repo.pending()) println("PASS: $name") else failures += "$name cold=${cold::class.simpleName} metadata=${latest?.downloadUrl}"
    }
    sidecar.clear(1)
    for (scenario in listOf("unpin migration failure", "unpin migration cancel", "unpin pending",
                            "unpin commit reads", "unpin commit reads cancel", "unpin unresolved commit reads",
                            "unpin unresolved late", "unpin late", "unpin newer writer", "unpin staged replacement")) {
        seed(1)
        val previous = RepositoryBundleSettings(useSpecificVersion = true, selectedVersion = ReVancedAsset("v6"))
        RepositoryBundleSettingsStore.saved = previous
        val before = disk(1)
        val repo = Repository(this, legacy, stable)
        repo.existingDestination(false)
        val dao = repo.dao
        val unresolved = scenario.contains("unresolved")
        val late = scenario.endsWith("late")
        val replacement = scenario.endsWith("replacement")
        val newer = scenario.endsWith("writer") || replacement
        dao.restoreFault = scenario
        dao.readFaults = if (unresolved) 100 else if (scenario.contains("reads") || late) 2 else 0
        repo.downloadFailure = scenario.endsWith("pending")
        val snapshot = PatchBundleSnapshot(legacy, null, true).apply { displayName = null; searchUpdate = false }
        val result = runCatching { repo.importBackup(snapshot) }
        val backup = folder(1).listFiles()!!.singleOrNull { it.extension == "bak" }
        val held = repo.pending() && backup?.readBytes()?.toList() == before.getValue("patches.jar") &&
            sidecar.metadata == "hydrated" && !RepositoryBundleSettingsStore.saved.useSpecificVersion
        val reads = dao.failedReads
        val after = disk(1)
        val fresh = repo.reopen()
        val rejected = result.isFailure && (result.exceptionOrNull() is CancellationException) == (late || scenario.endsWith("cancel"))
        val reached = when {
            repo.downloadFailure -> repo.observed == Triple(legacy, previous, null)
            replacement -> repo.callbacks == 1 && dao.injections == 0
            else -> dao.injections == 1
        }
        val evidence = "reads=$reads held=$held injected=${dao.injections} row=${dao.props!!.source} " +
            "live=${repo.currentSource()::class.simpleName} cold=${fresh::class.simpleName} pin=${RepositoryBundleSettingsStore.saved.selectedVersion} " +
            "sidecar=${sidecar.metadata} changed=${(before.keys + after.keys).filter { before[it] != after[it] }} result=$result"
        dao.readFaults = 0
        dao.restoreFault = ""
        repo.downloadFailure = false
        if (held) repo.recover()
        val cold = repo.reopen()
        val live = repo.currentSource()
        val dir = folder(1)
        fun archiveVersion() = ZipFile(dir.resolve("patches.jar")).use {
            it.getInputStream(it.getEntry("classes.dex")).readBytes().decodeToString()
        }
        val version = archiveVersion()
        val restored = disk(1) == before && dao.props!!.source == legacy && dao.props!!.versionHash == "v1" &&
            live is JsonPatchBundle && live.repositorySettings == previous && cold is JsonPatchBundle && cold.repositorySettings == previous
        val ok = rejected && reached && !repo.pending() && dir.listFiles()!!.none { it.extension in listOf("tmp", "bak") } &&
            (if (unresolved) held else backup == null) &&
            (!(scenario.contains("reads") || late) || (reads == 2 && dao.fallbackReads > 0)) && when {
                newer -> version == (if (replacement) "v1" else "v9") && sidecar.metadata == "foreign" &&
                    RepositoryBundleSettingsStore.saved.useLatest && dir.resolve("history").readText() == "old"
                late -> version == "v7" && dao.props!!.source == stable && dao.props!!.versionHash == "v7" &&
                    sidecar.metadata == "hydrated" && cold is ExternalGraphqlPatchBundle && live.endpoint == stable &&
                    !RepositoryBundleSettingsStore.saved.useSpecificVersion && dir.resolve("installed_artifact_url").readText() == "v7" &&
                    dir.resolve("history").readText() == "old"
                else -> restored && (unresolved || (after == before && fresh is JsonPatchBundle))
            }
        val retried = ok && (newer || late || (runCatching { repo.importBackup(snapshot) }.isSuccess &&
            archiveVersion() == "v7" && sidecar.matchesMigration(1, 1, legacy, stable) && repo.restored == (1 to stable) &&
            repo.currentEndpoint() == stable && repo.reopen() is ExternalGraphqlPatchBundle && dao.props!!.versionHash == "v7" &&
            !RepositoryBundleSettingsStore.saved.useSpecificVersion && dir.resolve("history").readText() == "v7" &&
            dir.resolve("installed_artifact_url").readText() == "v7" && sidecar.metadata == "hydrated"))
        val name = "Discovery restore $scenario"
        if (ok && retried) println("PASS: $name") else failures += "$name: $evidence version=$version retry=$retried"
    }
    for (scenario in listOf("unpin failure", "unpin cancel", "history", "history sibling", "history stale",
                            "reload failure", "reload cancel", "upsert", "partial upsert",
                            "unpin JSON failure", "unpin JSON cancel", "after download cancel", "cancel upsert",
                            "commit failure", "commit cancel", "unpin JSON commit failure", "unpin commit cancel",
                            "newer selection", "newer archive")) {
        seed(1)
        seed(2)
        sidecar.metadata = null
        val unpin = scenario.startsWith("unpin")
        val history = scenario.startsWith("history")
        val partial = scenario == "partial upsert"
        val previous = if (unpin) RepositoryBundleSettings(useSpecificVersion = true,
            selectedVersion = ReVancedAsset("v6")) else RepositoryBundleSettings()
        RepositoryBundleSettingsStore.saved = previous
        val before = disk(1)
        RepositoryBundleSettingsStore.siblingSaved = RepositoryBundleSettings()
        val repo = Repository(this, legacy, stable)
        val earlier = if (partial || scenario == "history sibling") PatchBundleSnapshot(
            "sibling", if (partial) ReVancedAsset("v3") else null, true
        ).apply { displayName = null } else null
        repo.existingDestination(earlier != null)
        repo.dao.restoreFault = scenario
        repo.emptyHydration = scenario.startsWith("unpin JSON")
        val commit = scenario.contains("commit ")
        repo.cancelDownload = unpin && !commit && scenario.endsWith("cancel")
        repo.downloadFailure = unpin && !commit && scenario.endsWith("failure")
        val snapshot = PatchBundleSnapshot(legacy, if (unpin || history) null else ReVancedAsset("v7"), true)
            .apply { displayName = null; searchUpdate = history }
        val result = runCatching { repo.importBackup(snapshot, earlier, scenario == "history stale") }
        val row = repo.dao.props!!
        val saved = RepositoryBundleSettingsStore.saved
        val live = repo.currentSource()
        val cancelled = result.exceptionOrNull() is CancellationException
        val ok = when {
            scenario == "history stale" -> repo.restored == null && row.source == "replacement"
            history -> result.isSuccess && live is ExternalGraphqlPatchBundle && row.source == stable &&
                row.searchUpdate && repo.restored == (1 to stable)
            scenario == "newer selection" -> result.isFailure && repo.callbacks == 1 && row.source == "replacement" &&
                saved.useLatest && disk(1) - "settings" == before - "settings" && live.endpoint == row.source
            scenario == "newer archive" -> result.isFailure && repo.dao.injections == 1 && saved.useLatest &&
                folder(1).resolve("release").readText() == "v9" && folder(1).resolve("history").readText() == "old" &&
                ZipFile(folder(1).resolve("patches.jar")).use { it.getInputStream(it.getEntry("classes.dex")).readBytes().decodeToString() == "v9" }
            commit && !unpin -> result.isFailure && repo.dao.injections == 1 && disk(1) == before &&
                cancelled == scenario.endsWith("cancel") && row.versionHash == "v1" && !live.isVersionPinned && saved == previous
            unpin -> result.isFailure && cancelled == scenario.endsWith("cancel") && repo.attempts == 1 &&
                (!commit || repo.dao.injections == 1) &&
                repo.selected?.endpoint == stable && (repo.selected is JsonPatchBundle) == repo.emptyHydration &&
                row.source == legacy && row.versionHash == "v1" && disk(1) == before &&
                live is JsonPatchBundle && live.repositorySettings == previous && saved == previous && sidecar.metadata == null
            scenario == "after download cancel" -> cancelled && repo.selected != null && row.versionHash == "v1" &&
                saved == previous && disk(1) == before
            scenario.endsWith("upsert") -> result.isFailure && repo.dao.injections == 1 && disk(1) == before &&
                cancelled == scenario.startsWith("cancel") && (!partial || installed(2, "v3")) &&
                repo.callbacks == (if (partial) 2 else 1) && row.versionHash == "v1" && saved == previous &&
                !live.isVersionPinned && (!partial || (repo.dao.siblingRow.versionHash == "v3" &&
                    RepositoryBundleSettingsStore.siblingSaved.selectedVersion?.version == "v3"))
            else -> result.isFailure && cancelled == scenario.endsWith("cancel") && repo.dao.reloadCalls > 0 &&
                repo.callbacks == 1 && installed(1, "v7") && row.versionHash == "v7" && saved.selectedVersion?.version == "v7" &&
                live is JsonPatchBundle && live.repositorySettings == saved
        }
        val name = "Discovery restore $scenario"
        val detail = "changed=${(disk(1).keys + before.keys).filter { disk(1)[it] != before[it] }} endpoint=${row.source} row=${row.versionHash} pin=${saved.selectedVersion} sibling=${repo.dao.siblingRow.versionHash} " +
            "siblingPin=${RepositoryBundleSettingsStore.siblingSaved.selectedVersion} sidecar=${sidecar.metadata} history=${repo.restored} result=$result"
        repo.cancelDownload = false
        repo.downloadFailure = false
        repo.dao.restoreFault = ""
        val retried = history || scenario.startsWith("newer") || !ok || (runCatching { repo.importBackup(snapshot, earlier) }.isSuccess &&
            if (unpin) repo.currentEndpoint() == stable && !repo.currentSource().isVersionPinned &&
                repo.dao.props!!.versionHash == "v7" && folder(1).resolve("history").readText() == "v7" &&
                (if (repo.emptyHydration) installed(1, "v7") else folder(1).resolve("installed_artifact_url").readText() == "v7")
            else RepositoryBundleSettingsStore.saved.selectedVersion?.version == "v7" && installed(1, "v7"))
        if (ok && retried) println("PASS: $name") else failures += "$name: $detail retry=$retried"
    }
    for (scenario in listOf("search pin", "earlier source", "unpinned", "download failure", "write failure",
                            "stale target", "stale rollback", "cancel", "empty pin", "unpin", "second write")) {
        sidecar.metadata = null
        sidecar.writes = 0
        val previous = if (scenario == "unpin") RepositoryBundleSettings(useSpecificVersion = true,
            selectedVersion = ReVancedAsset("v6")) else RepositoryBundleSettings()
        RepositoryBundleSettingsStore.siblingSaved = RepositoryBundleSettings()
        RepositoryBundleSettingsStore.saved = previous
        RepositoryBundleSettingsStore.attempts = 0
        RepositoryBundleSettingsStore.failWrite = scenario in listOf("write failure", "second write")
        val repo = Repository(this, legacy, stable)
        val earlier = if (scenario in listOf("earlier source", "second write")) PatchBundleSnapshot(
            "sibling", if (scenario == "second write") ReVancedAsset("v3") else null, true
        ).apply {
            displayName = null
        } else null
        repo.existingDestination(earlier != null)
        check(repo.currentSource() is JsonPatchBundle && !repo.currentSource().searchUpdate && repo.currentSource().isVersionPinned == previous.useSpecificVersion)
        repo.cancelDownload = scenario == "cancel"
        repo.downloadFailure = scenario == "download failure"
        repo.replaceOnDownload = scenario == "stale rollback"
        val snapshot = PatchBundleSnapshot(legacy, if (scenario in listOf("unpinned", "empty pin", "unpin")) null else ReVancedAsset("v7"), true)
            .apply {
                displayName = null
                if (scenario == "empty pin") useSpecificVersion = true
                if (scenario == "unpin") searchUpdate = false
            }
        val result = runCatching { repo.importBackup(snapshot, earlier, scenario == "stale target") }
        val saved = RepositoryBundleSettingsStore.saved
        RepositoryBundleSettingsStore.failWrite = false
        val live = repo.currentSource()
        val passed = when (scenario) {
            "empty pin" -> result.isSuccess && live.isVersionPinned && saved.useSpecificVersion &&
                saved.selectedVersion == null && repo.attempts == 0 && repo.lookups.isEmpty()
            "unpin" -> result.isSuccess && repo.selected is ExternalGraphqlPatchBundle && repo.attempts == 1 &&
                live.endpoint == stable && sidecar.metadata == "hydrated" && !saved.useSpecificVersion
            "second write" -> result.isFailure && RepositoryBundleSettingsStore.attempts == 3 &&
                RepositoryBundleSettingsStore.siblingSaved == RepositoryBundleSettings() && saved == previous &&
                repo.attempts == 0 && repo.lookups.isEmpty()
            "cancel" -> result.exceptionOrNull() is CancellationException && repo.attempts == 1 &&
                saved == previous && !live.isVersionPinned && repo.lookups.isEmpty()
            "unpinned" -> result.isSuccess && repo.lookups == listOf("absent") && live is ExternalGraphqlPatchBundle &&
                live.endpoint == stable && repo.dao.props!!.searchUpdate && sidecar.metadata == "hydrated"
            "stale target", "stale rollback" -> result.isFailure && live.endpoint == "replacement" &&
                saved == RepositoryBundleSettings(useLatest = true) && repo.selected == null &&
                repo.attempts == (if (scenario == "stale target") 0 else 1)
            "download failure", "write failure" -> result.isFailure && saved == previous && live is JsonPatchBundle &&
                live.repositorySettings == previous && live.endpoint == legacy && repo.lookups.isEmpty() &&
                RepositoryBundleSettingsStore.attempts == (if (repo.downloadFailure) 2 else 1) &&
                repo.attempts == (if (repo.downloadFailure) 1 else 0)
            else -> result.isSuccess && (earlier == null || repo.dao.siblingRow.searchUpdate) &&
                repo.lookups.isEmpty() && sidecar.writes == 0 && live is JsonPatchBundle &&
                live.endpoint == legacy && live.searchUpdate && repo.dao.props!!.searchUpdate &&
                saved == snapshot.restoredReleaseSettings(previous) && live.repositorySettings == saved &&
                (repo.selected as? JsonPatchBundle)?.repositorySettings == saved && repo.attempts == 1
        }
        val name = "Discovery existing import $scenario"
        if (passed) println("PASS: $name") else failures +=
            "$name: live=${live.javaClass.simpleName} pinned=${live.isVersionPinned} attempts=${repo.attempts} lookups=${repo.lookups} result=$result"
    }
    val explicit = stable.replace(ExternalBundlesEndpoints.REGISTRY_HOST, ExternalBundlesEndpoints.STABLE_HOST)
    check(legacyDiscoveryEndpoint(explicit)?.sourceUrl == "https://github.com/group/patches")
    val mixed = explicit.replace("/api/v3/bundle", "/API/V3/BUNDLE")
    check(mixed != explicit && legacyDiscoveryEndpoint(mixed)?.version == "latest")
    for (scenario in listOf("mixed pin", "v1 pin", "hydrated", "empty", "replacement", "unrelated sibling", "plain")) {
        sidecar.metadata = null
        sidecar.writes = 0
        RepositoryBundleSettingsStore.saved = RepositoryBundleSettings(false)
        val pinned = scenario.endsWith("pin")
        val input = when (scenario) {
            "v1 pin" -> legacy
            "plain" -> "https://example.org/patches.json"
            else -> mixed
        }
        val repo = Repository(this).apply {
            emptyHydration = scenario == "empty"
            if (scenario == "replacement") replacement = stable.replace("group", "other").also { check(it != stable) }
            if (scenario == "unrelated sibling") sibling = input
        }
        val snapshot = PatchBundleSnapshot(input, if (pinned) ReVancedAsset("v7") else null, scenario == "hydrated")
        val counts = repo.importBackup(snapshot)
        val row = repo.dao.props!!
        val target = if (pinned || scenario == "plain") input else stable
        val accepted = counts == (1 to 0) && row.source == target && row.displayName == "Restored" &&
            row.enabled == snapshot.enabled && repo.restored == (1 to target) && repo.ordered == listOf(1)
        val passed = when {
            scenario == "replacement" -> counts == (0 to 1) && row.displayName == null && row.enabled &&
                repo.restored == null && repo.ordered.isEmpty() && repo.selected == null
            pinned -> accepted && repo.lookups.isEmpty() && sidecar.writes == 0 &&
                (repo.selected as? JsonPatchBundle)?.repositorySettings?.let {
                    it.useSpecificVersion && it.selectedVersion == snapshot.selectedVersion
                } == true
            scenario == "plain" -> accepted && repo.lookups.isEmpty()
            else -> accepted && repo.lookups == listOf("absent") && repo.selected?.endpoint == stable &&
                if (repo.emptyHydration) repo.selected is JsonPatchBundle && sidecar.metadata == null
                else repo.selected is ExternalGraphqlPatchBundle && sidecar.metadata == "hydrated"
        }
        val name = "Discovery import $scenario"
        if (passed) println("PASS: $name") else failures +=
            "$name counts=$counts enabled=${row.enabled} display=${row.displayName} restored=${repo.restored} selected=${repo.selected?.endpoint}"
    }
    sidecar.metadata = "foreign"
    sidecar.writes = 0
    val migrating = Repository(this, explicit, stable).apply { connected = false }
    migrating.migrate()
    check(migrating.lookups.isEmpty())
    check(migrating.dao.upserts == 0 && migrating.dao.props!!.source == explicit &&
        migrating.currentEndpoint() == explicit && sidecar.metadata == "foreign" && sidecar.writes == 0) {
        "Offline migration published a foreign release"
    }
    migrating.connected = true
    migrating.migrate()
    check(migrating.lookups == listOf("foreign") && migrating.dao.upserts == 1 &&
        migrating.dao.props!!.source == stable && migrating.currentEndpoint() == stable &&
        sidecar.metadata == "hydrated" && sidecar.writes == 1)
    println("PASS: Discovery keeps a foreign sidecar and legacy row until verified retry")
    for (scenario in listOf("rollback", "cancel", "unreadable", "committed", "deferred commit",
            "commit during lookup", "replacement during lookup", "normal")) {
        val name = "Discovery search hydration $scenario"
        sidecar.metadata = "active"
        sidecar.writes = 0
        val migrate = scenario in listOf("rollback", "cancel", "unreadable")
        val from = if (migrate) legacy else stable
        val repo = Repository(this, from, preview).apply { success = true; finish.complete(Unit) }
        val dao = repo.dao
        suspend fun reject() {
            dao.fail = when {
                scenario == "cancel" -> "cancelCommit"
                migrate -> "commit"
                else -> "committed"
            }
            dao.readFaults = if (migrate || scenario == "deferred commit") 2 else 0
            val result = runCatching { repo.change() }
            if (scenario == "cancel") check(result.exceptionOrNull() is CancellationException)
            else check(!result.getOrThrow() && repo.lastResult?.error == dao.fail)
            check(dao.injections == 1 && dao.failedReads == dao.readFaults && sidecar.metadata == "candidate")
            check(dao.props!!.source == if (migrate) legacy else preview)
            dao.fail = ""
        }
        when (scenario) {
            "commit during lookup" -> repo.duringLookup = { reject() }
            "replacement during lookup" -> repo.duringLookup = { dao.props = dao.props!!.copy(updatedAt = 42L) }
            "normal" -> Unit
            else -> reject()
        }
        dao.failAfterSearch = scenario == "unreadable"
        repo.enableSearch()
        check(dao.props!!.searchUpdate)
        if (scenario == "unreadable") {
            if (dao.failedReads != 3 || sidecar.writes != 0 || repo.lookups.isNotEmpty() || dao.props!!.source != legacy || sidecar.metadata != "candidate") {
                failures += "$name published while unreadable"
                continue
            }
            repo.retryCheck()
        }
        val row = dao.props!!
        val ok = when {
            migrate || scenario == "normal" -> row.source == stable && row.versionHash == "v1" &&
                repo.lookups == listOf("active") && sidecar.metadata == "hydrated" && sidecar.writes == 1
            scenario == "replacement during lookup" -> row.source == stable && row.updatedAt == 42L &&
                repo.lookups == listOf("active") && sidecar.metadata == "active" && sidecar.writes == 0
            else -> row.source == preview && row.versionHash == "v2" && sidecar.metadata == "candidate" &&
                sidecar.writes == 0 && repo.lookups == if (scenario == "commit during lookup") listOf("active") else emptyList<String>()
        }
        if (ok && repo.currentEndpoint() == row.source) println("PASS: $name")
        else failures += "$name source=${row.source.substringAfterLast('=')} lookups=${repo.lookups} metadata=${sidecar.metadata} writes=${sidecar.writes}"
    }
    runNewSourceImportHistoryTests(this, failures)
    runReverseMigrationHistoryTests(this, failures, legacy, stable)
    runNumericReverseMigrationHistoryTests(this, failures, stable)
    runPinnedJsonNumericReverseMigrationHistoryTests(this, failures)
    runReverseMigrationHistoryHandoffRaceTest(this, failures, legacy, stable)
    failures.forEach { println("FAIL: $it") }
    for (stage in listOf("read", "upsert", "cancel", "commit", "missing")) {
        ExternalBundleMetadataStore.metadata = "active"
        val repo = Repository().apply { success = true; finish.complete(Unit); dao.fail = stage }
        val before = repo.dao.props
        val result = runCatching { repo.change() }
        check(repo.dao.injections == 1 && repo.dao.reads == when (stage) { "commit" -> 4; "missing" -> 2; else -> 3 })
        check(repo.dao.upserts == if (stage in listOf("read", "missing")) 0 else 1)
        check(repo.dao.props == before.takeUnless { stage == "missing" } && repo.clears == 0 &&
            ExternalBundleMetadataStore.metadata == "active") { "Room $stage failure published the selection" }
        val rejected = if (stage == "cancel") result.exceptionOrNull() is CancellationException
            else result.getOrThrow() == false && repo.toastId == R.string.patches_download_fail &&
                repo.lastResult?.updated == false && !repo.lastResult?.error.isNullOrBlank() &&
                (stage == "missing" || repo.lastResult?.error == stage)
        if (!rejected || !repo.updateFailed || !repo.untouched()) {
            failures += "$stage: $result, ${repo.lastResult}, removals=${repo.removals}, records=${repo.records}"
            println("FAIL: ${failures.last()}")
            continue
        }
        if (stage == "missing") repo.dao.props = before
        repo.dao.fail = ""
        check(repo.change() && repo.dao.props!!.source == targetUrl && repo.dao.props!!.versionHash == "v2")
        check(repo.published() && repo.clears == 1 && ExternalBundleMetadataStore.metadata == "candidate")
        println("PASS: Discovery Room $stage keeps the previous selection and history until retry")
    }
    check(failures.isEmpty()) { failures }
    for (stage in listOf("before", "rollback", "newer")) {
        ExternalBundleMetadataStore.metadata = "active"
        val repo = Repository().apply { success = true; finish.complete(Unit); dao.fail = "commit"; dao.renameAt = stage }
        val previous = repo.dao.props!!.copy(displayName = "Renamed")
        check(!repo.change() && repo.lastResult?.error == "commit" && repo.untouched())
        check(repo.dao.injections == 1 && repo.clears == 0)
        if (stage == "newer") {
            check(repo.dao.props == previous.copy(versionHash = "v3") && ExternalBundleMetadataStore.metadata == "candidate")
        } else {
            check(repo.dao.props == previous)
            if (ExternalBundleMetadataStore.metadata != "active") {
                failures += "rename $stage kept rejected metadata"
                continue
            }
            repo.dao.fail = ""
            repo.dao.renameAt = ""
            check(repo.change() && repo.dao.props!!.displayName == "Renamed" && repo.dao.props!!.source == targetUrl)
            check(repo.clears == 1 && ExternalBundleMetadataStore.metadata == "candidate")
        }
        println("PASS: Discovery Room rename $stage")
    }
    val racing = Repository().apply { success = true; finish.complete(Unit) }
    val read = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    racing.dao.conflictCheck = { read.complete(Unit); resume.await() }
    val rename = async { racing.setDisplayName(1, " Renamed ") }
    read.await()
    val selection = async(start = CoroutineStart.UNDISPATCHED) { racing.change() }
    racing.started.await()
    resume.complete(Unit)
    check(rename.await() == Repository.DisplayNameUpdateResult.SUCCESS && selection.await())
    val result = racing.dao.props!!
    if (result.source != targetUrl || result.versionHash != "v2" || result.displayName != "Renamed") {
        failures += "stale rename overwrote selection: $result"
    } else println("PASS: Discovery rename cannot overwrite a committed selection")
    check(failures.isEmpty()) { failures }
    val committed = Repository().apply { success = true; finish.complete(Unit); dao.fail = "committed" }
    ExternalBundleMetadataStore.metadata = "active"
    check(!committed.change() && committed.lastResult?.error == "committed")
    check(committed.dao.injections == 1 && committed.dao.props!!.source == targetUrl)
    check(ExternalBundleMetadataStore.metadata == "candidate")
    println("PASS: Discovery committed selection survives a late transaction exception")
    val confirmed = Repository().apply { success = true; finish.complete(Unit) }
    check(confirmed.change(true) && confirmed.usedMeteredConsent)
    val stale = Repository().apply { dao.props = dao.props!!.copy(source = "other") }
    check(!stale.change(true) && !stale.started.isCompleted) { "Stale consent followed a replaced source" }
    for (original in listOf<String?>("old", null)) {
        ExternalBundleMetadataStore.metadata = original
        val repo = Repository().apply { cancel = true; finish.complete(Unit) }
        check(runCatching { repo.change() }.exceptionOrNull() is CancellationException)
        check(repo.dao.props!!.source == originalUrl && ExternalBundleMetadataStore.metadata == original)
    }
    println("PASS: Discovery endpoints remain unchanged while pending/failed, commit after success, restore metadata on cancellation")
}
""".replace("// PUBLISH", publish.replace("BundleChangelogStore(directory)", "MigrationFixture(directory)")).replace("    // SEARCH", restore + search).replace("    // MANUAL", manual).replace(
    "    // MIGRATE", migration).replace("    // HYDRATION", hydration).replace("    // DISPATCH", dispatch).replace("    // RENAME", rename).replace("            // TARGETS", targets).replace("            // CLEANUP", cleanup).replace("    // PRODUCTION", method).replace("    // UPDATE", update).replace("            // COMMIT", commit).replace("    // SETTINGS LOOKUP", lookup)
harness = harness.replace("// SIDECAR", metadata_store).replace("// RECORDS", records).replace("    // INDEX", index).replace("// CONFLICTS", conflicts)
harness = harness.replace("    // ARCHIVE", archive).replace("    // DOWNLOAD", download).replace("                // NOTES", notes)
harness = harness.replace("    // CREATE", create).replace("        // HANDOFF", handoff)
harness = harness.replace("    // HISTORY", history).replace("    // QUEUE", queue).replace("    // REMOTE SIGNATURE", remote_signature)
harness = harness.replace("// RELOAD", reload_body).replace("// TOGGLES", toggles)
harness = harness.replace("// STAGE", stage).replace("// STATE", state).replace("// LOAD", load).replace("// APPLY", apply)
(ROOT / "build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="discovery-selection-", dir=ROOT / "build") as directory:
    main = Path(directory) / "Main.kt"
    main.write_text(harness, encoding="utf-8")
    log = Path(directory) / "Log.kt"
    log.write_text("""package android.util
object Log {
    fun d(tag: String, message: String) = 0
    fun e(tag: String, message: String, error: Throwable) = 0
    fun w(tag: String, message: String, error: Throwable) = 0
}
""", encoding="utf-8")
    tag = Path(directory) / "Tag.kt"
    tag.write_text("package app.universal.patch.manager.util\nconst val tag = \"fixture\"", encoding="utf-8")
    helpers += [base / "data/redux/Redux.kt", log, tag]
    classes = Path(directory) / "classes"
    subprocess.run(list(map(str, [JAVA, "-cp", cp(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-no-stdlib", "-no-reflect", "-Xplugin=" + str(plugin), "-jvm-target", "17", "-classpath", cp(deps),
        "-d", classes, main, *helpers])), check=True, timeout=90)
    subprocess.run(list(map(str, [JAVA, "-Dfixture=" + directory, "-cp", cp([classes] + deps), "MainKt"])), check=True, timeout=30)
