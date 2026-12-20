package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.network.downloader.toDownloaderMainName
import app.universal.patch.manager.util.DownloaderUpdateNotifications
import app.universal.patch.manager.util.PendingDownloaderUpdate
import app.universal.patch.manager.network.downloader.DownloaderCatalogItem
import app.universal.patch.manager.network.runtime.RuntimeDownloadProgress
import app.universal.patch.manager.network.runtime.RuntimeDownloadStage
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.net.Uri
import android.os.Parcelable
import android.util.Log
import androidx.core.content.ContextCompat
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import app.universal.patch.manager.R
import app.universal.patch.manager.data.platform.NetworkInfo
import app.universal.patch.manager.data.room.AppDatabase
import app.universal.patch.manager.data.room.plugins.TrustedDownloaderPlugin
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.manager.migrateManagerPluginSources
import app.universal.patch.manager.domain.manager.migrateManagerRepositoryUrl
import app.universal.patch.manager.network.api.UpmAPI
import app.universal.patch.manager.network.api.successOrThrow
import app.universal.patch.manager.network.downloader.ApkDownloadHelperContract
import app.universal.patch.manager.network.downloader.DownloaderPluginSourceEntry
import app.universal.patch.manager.network.downloader.DownloaderPluginSourceState
import app.universal.patch.manager.network.downloader.PendingDownloaderRestore
import app.universal.patch.manager.network.downloader.DownloaderPluginState
import app.universal.patch.manager.network.downloader.LoadedDownloaderPlugin
import app.universal.patch.manager.network.downloader.ParceledDownloaderData
import app.universal.patch.manager.network.dto.GitHubAsset
import app.universal.patch.manager.network.dto.GitHubRelease
import app.universal.patch.manager.network.service.HttpService
import app.universal.patch.manager.plugin.downloader.DownloaderBuilder
import app.universal.patch.manager.plugin.downloader.GetScope as LegacyGetScope
import app.universal.patch.manager.plugin.downloader.OutputDownloadScope as LegacyOutputDownloadScope
import app.universal.patch.manager.plugin.downloader.PluginHostApi
import app.universal.patch.manager.plugin.downloader.Scope as LegacyScope
import app.revanced.manager.downloader.DownloaderBuilder as RevancedModernDownloaderBuilder
import app.revanced.manager.downloader.DownloaderHostApi as RevancedModernDownloaderHostApi
import app.revanced.manager.downloader.Scope as RevancedModernScope
import app.revanced.manager.plugin.downloader.DownloaderBuilder as RevancedLegacyDownloaderBuilder
import app.revanced.manager.plugin.downloader.Scope as RevancedLegacyScope
import app.universal.patch.manager.downloader.DownloaderBuilder as ModernDownloaderBuilder
import app.universal.patch.manager.downloader.DownloaderHostApi as ModernDownloaderHostApi
import app.universal.patch.manager.downloader.Scope as ModernScope
import app.universal.patch.manager.downloader.toDownloaderDisplayName
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.DownloadProgressNotifier
import app.universal.patch.manager.util.tag
import dalvik.system.PathClassLoader
import io.ktor.client.request.url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.OutputStream
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URI
import java.util.UUID

@OptIn(PluginHostApi::class, ModernDownloaderHostApi::class, RevancedModernDownloaderHostApi::class)
class DownloaderPluginRepository(
    private val pm: PM,
    private val prefs: PreferencesManager,
    private val app: Application,
    private val api: UpmAPI,
    private val httpService: HttpService,
    private val networkInfo: NetworkInfo,
    private val downloadProgressNotifier: DownloadProgressNotifier,
    db: AppDatabase
) {
    private val trustDao = db.trustedDownloaderPluginDao()
    private val managedSourceRoot = app.getDir("managed_downloader_plugins", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val reloadMutex = Mutex()
    private val _pluginStates = MutableStateFlow(emptyMap<String, DownloaderPluginState>())
    private val _sourceStates = MutableStateFlow(emptyMap<String, DownloaderPluginSourceState>())
    private val _apkDownloadHelpers = MutableStateFlow(emptyList<ApkDownloadHelperContract.Helper>())
    private val _trustedApkDownloadHelpers = MutableStateFlow(emptyList<ApkDownloadHelperContract.Helper>())
    private val _hasLoadedInitialState = MutableStateFlow(false)
    val pluginStates = _pluginStates.asStateFlow()
    val sourceStates = _sourceStates.asStateFlow()
    val apkDownloadHelpers = _apkDownloadHelpers.asStateFlow()
    val trustedApkDownloadHelpers = _trustedApkDownloadHelpers.asStateFlow()
    val hasLoadedInitialState = _hasLoadedInitialState.asStateFlow()
    val loadedPluginsFlow = combine(pluginStates, sourceStates) { installed, sources ->
        installed.values
            .filterIsInstance<DownloaderPluginState.Loaded>()
            .flatMap { it.plugins } +
            sources.values
                .mapNotNull { state ->
                    (state.state as? DownloaderPluginSourceState.State.Loaded)?.plugins
                }
                .flatten()
    }

    private val acknowledgedDownloaderPlugins = prefs.acknowledgedDownloaderPlugins
    private val installedPluginPackageNames = MutableStateFlow(emptySet<String>())
    private val installedPluginPackageSnapshots = MutableStateFlow(emptyMap<String, Pair<String?, String?>>())

    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action !in PACKAGE_ACTIONS) return
            val packageName = intent.data?.schemeSpecificPart ?: return
            val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            if (replacing && action == Intent.ACTION_PACKAGE_REMOVED) return
            scope.launch {
                runCatching {
                    if (action == Intent.ACTION_PACKAGE_REMOVED && !replacing) {
                        val known = packageName in installedPluginPackageNames.value ||
                            packageName in acknowledgedDownloaderPlugins.get() ||
                            trustDao.getTrustedSignature(packageName) != null ||
                            _apkDownloadHelpers.value.any { it.packageName == packageName }
                        if (known) {
                            removePlugin(packageName)
                            reload()
                        }
                    } else {
                        handlePackageChange(packageName)
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    Log.w(tag, "Failed to handle package change for $packageName", it)
                }
            }
        }
    }

    init {
        runCatching {
            val filter = IntentFilter().apply {
                PACKAGE_ACTIONS.forEach(::addAction)
                addDataScheme("package")
            }
            ContextCompat.registerReceiver(
                app,
                packageChangeReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure {
            Log.w(tag, "Failed to register downloader plugin package change receiver", it)
        }
    }
    val newPluginPackageNames = combine(
        installedPluginPackageNames,
        acknowledgedDownloaderPlugins.flow
    ) { installed, acknowledged ->
        installed subtract acknowledged
    }

    suspend fun reload() = reloadMutex.withLock {
        val installedPackages =
            withContext(Dispatchers.IO) {
                pm.getPackagesWithFeatures(DOWNLOADER_PLUGIN_FEATURES)
            }
        val installedPlugins =
            withContext(Dispatchers.IO) {
                installedPackages.associate { it.packageName to loadInstalledPlugin(it.packageName) }
            }
        val apkDownloadHelpers = withContext(Dispatchers.IO) {
            // Code adapted from Morphe, see third-party/NOTICE for more information
            // https://github.com/MorpheApp/morphe-manager/pull/797
            ApkDownloadHelperContract.findHelpers(app)
        }
        val installedHelperVersions = apkDownloadHelpers
            .groupBy(ApkDownloadHelperContract.Helper::packageName)
            .mapValues { (_, helpers) -> helpers.firstNotNullOfOrNull { it.version } }
        val installedHelperSignatures = withContext(Dispatchers.IO) {
            apkDownloadHelpers
                .map(ApkDownloadHelperContract.Helper::packageName)
                .distinct()
                .mapNotNull { packageName ->
                    runCatching { installedSignatureHex(packageName) }
                        .getOrNull()
                        ?.let { packageName to it }
                }
                .toMap()
        }
        val sourceEntries = withContext(Dispatchers.IO) {
            val storedEntries = readSourceEntries()
            val scopedEntries = storedEntries.map(::migrateHelperTrustScope)
            if (scopedEntries != storedEntries) {
                writeSourceEntries(scopedEntries)
            }
            scopedEntries
        }
        val managedSources =
            withContext(Dispatchers.IO) {
                buildMap {
                    sourceEntries.forEach { entry ->
                        put(
                            entry.id,
                            loadManagedSource(
                                entry,
                                installedHelperVersions,
                                installedHelperSignatures
                            )
                        )
                    }
                }
            }
        val managedHelperPackages = managedSources.values.mapNotNullTo(mutableSetOf()) { source ->
            // An unapproved archive does not control an independently approved installed helper.
            (source.state as? DownloaderPluginSourceState.State.HelperApp)?.packageName
        }
        val trustedStandaloneHelpers = withContext(Dispatchers.IO) { readTrustedApkDownloadHelpers() }
        val trustedHelpers = apkDownloadHelpers.filter { helper ->
            val signature = installedHelperSignatures[helper.packageName] ?: return@filter false
            if (helper.packageName in managedHelperPackages) {
                managedSources.values.any { source ->
                    val state = source.state as? DownloaderPluginSourceState.State.HelperApp
                    state?.packageName == helper.packageName && state.installedSignerTrusted
                }
            } else {
                trustedStandaloneHelpers[helper.packageName] == signature
            }
        }

        _pluginStates.value = installedPlugins
        _sourceStates.value = managedSources
        _apkDownloadHelpers.value = apkDownloadHelpers
        _trustedApkDownloadHelpers.value = trustedHelpers
        installedPluginPackageNames.value = installedPlugins.keys
        installedPluginPackageSnapshots.value = installedPackages.associate {
            it.packageName to (it.versionName to it.applicationInfo?.sourceDir)
        }
        _hasLoadedInitialState.value = true
        val notificationStorage = app.getSharedPreferences("downloader-update-notifications", Context.MODE_PRIVATE)
        val notices = runCatching {
            json.decodeFromString<List<PendingDownloaderUpdate>>(
                notificationStorage.getString("pending", "[]") ?: "[]")
        }.getOrDefault(emptyList()).filter { notice ->
            managedSources[notice.sourceId]?.entry?.let { entry ->
                !entry.autoUpdate && entry.versionKey == notice.installedVersionKey &&
                    (if (entry.latest) null else entry.prerelease) == notice.prerelease
            } == true
        }
        notificationStorage.edit().putString("pending", json.encodeToString(notices)).apply()
        DownloaderUpdateNotifications.showAvailable(app, notices, onlyIfActive = true)


        // Android can briefly omit a package while replacing its APK. Only a confirmed
        // removal or explicit revocation should discard the stored signer trust.
    }

    private suspend fun handlePackageChange(packageName: String) {
        val isKnown = packageName in installedPluginPackageNames.value ||
            _apkDownloadHelpers.value.any { it.packageName == packageName }
        val isDownloader = isKnown || withContext(Dispatchers.IO) {
            pm.getPackageInfo(packageName, PackageManager.GET_CONFIGURATIONS)
                ?.reqFeatures?.any { it.name in DOWNLOADER_PLUGIN_FEATURES } == true ||
                ApkDownloadHelperContract.findHelpers(app).any { it.packageName == packageName }
        }
        if (isDownloader) {
            Log.d(tag, "Downloader plugin package change detected for $packageName, reloading")
            reload()
        }
    }

    suspend fun reloadIfChanged(): Boolean = withContext(Dispatchers.IO) {
        val currentPackages = pm.getPackagesWithFeatures(DOWNLOADER_PLUGIN_FEATURES)
        val currentPackageNames = currentPackages.map { it.packageName }.toSet()
        val knownPackageNames = installedPluginPackageNames.value

        if (currentPackageNames != knownPackageNames) {
            reload()
            return@withContext true
        }

        val knownSnapshots = installedPluginPackageSnapshots.value
        val anyChanged = currentPackages.any { pkg ->
            val snapshot = knownSnapshots[pkg.packageName]
            snapshot == null || snapshot.first != pkg.versionName || snapshot.second != pkg.applicationInfo?.sourceDir
        }

        if (anyChanged) {
            reload()
            return@withContext true
        }

        val currentHelpers = ApkDownloadHelperContract.findHelpers(app)
        val knownHelpers = _apkDownloadHelpers.value
        val currentHelperMap = currentHelpers.associate { it.componentName to it.version }
        val knownHelperMap = knownHelpers.associate { it.componentName to it.version }
        if (currentHelperMap != knownHelperMap) {
            reload()
            return@withContext true
        }
        false
    }

    suspend fun importSourcesFromUrl(
        rawUrl: String,
        onProgress: ((RuntimeDownloadProgress) -> Unit)? = null
    ): Int = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val importRequest = parseImportUrl(rawUrl)
            try {
                importSourceEntries(importRequest, onProgress).size
            } finally {
                // A later asset can fail after an earlier one was committed.
                withContext(NonCancellable) { reload() }
            }
        }
    }

    suspend fun updateSource(
        id: String,
        onProgress: ((RuntimeDownloadProgress) -> Unit)? = null
    ) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val entry = readSourceEntries().singleOrNull { it.id == id } ?: return@withContext
            updateEntry(entry, onProgress = onProgress, allowFrozenChoice = false)
            withContext(NonCancellable) { reload() }
        }
    }

    /** Catalog repair must not advance a frozen source like an explicit Settings update. */
    suspend fun repairSource(
        id: String,
        onProgress: ((RuntimeDownloadProgress) -> Unit)? = null
    ) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val entry = readSourceEntries().singleOrNull { it.id == id } ?: return@withContext
            val state = sourceStates.value[id]?.state
            if (sourceFile(entry).isFile && state !is DownloaderPluginSourceState.State.Failed) return@withContext
            require(entry.repoUrl.matches(downloaderRepository) && entry.versionKey?.startsWith("local:") != true)
            val pin = entry.restorePin()
            val release = if (pin != null) releaseForTag(entry.repoUrl, pin.substringBefore(':'))
                else latestReleaseFor(entry.repoUrl, if (entry.latest) null else entry.prerelease)
            updateEntry(entry, selectedRelease = release, pin = pin, onProgress = onProgress)
            withContext(NonCancellable) { reload() }
        }
    }

    suspend fun removeSource(id: String) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val entries = readSourceEntries().filterNot { it.id == id }
            managedSourceDirectory(id).deleteRecursively()
            writeSourceEntries(entries)
            reload()
        }
    }

    suspend fun getManagedSourceApk(id: String): File? = withContext(Dispatchers.IO) {
        val entry = readSourceEntries().firstOrNull { it.id == id } ?: return@withContext null
        sourceFile(entry).takeIf(File::isFile)
    }

    suspend fun removeSources(ids: Set<String>) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            if (ids.isEmpty()) return@withContext
            val entries = readSourceEntries()
            entries
                .filter { it.id in ids }
                .forEach { managedSourceDirectory(it.id).deleteRecursively() }
            writeSourceEntries(entries.filterNot { it.id in ids })
            reload()
        }
    }

    suspend fun trustApkDownloadHelper(
        packageName: String,
        expectedSignatureHex: String
    ) = withContext(Dispatchers.IO) {
        require(ApkDownloadHelperContract.findHelpers(app).any { it.packageName == packageName }) {
            "APK download helper $packageName is not installed"
        }
        val installedSignature = installedSignatureHex(packageName)
        require(installedSignature == expectedSignatureHex) {
            "APK download helper $packageName signer changed before trust was confirmed"
        }
        writeTrustedApkDownloadHelpers(
            readTrustedApkDownloadHelpers() + (packageName to installedSignature)
        )
        reload()
    }

    suspend fun revokeApkDownloadHelperTrust(packageName: String) = withContext(Dispatchers.IO) {
        writeTrustedApkDownloadHelpers(readTrustedApkDownloadHelpers() - packageName)
        reload()
    }

    suspend fun forgetApkDownloadHelper(packageName: String) = withContext(Dispatchers.IO) {
        writeTrustedApkDownloadHelpers(readTrustedApkDownloadHelpers() - packageName)
    }

    suspend fun trustSource(id: String) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val entries = readSourceEntries().toMutableList()
            val index = entries.indexOfFirst { it.id == id }
            if (index == -1) return@withContext

            val entry = entries[index]
            val file = sourceFile(entry)
            val packageInfo = readArchivePackageInfo(file)
            val signatureHex = archiveSignatureHex(packageInfo)
            entries[index] = entry.copy(
                trustedSignatureHex = signatureHex,
                trustedAsHelperApp = ApkDownloadHelperContract.isHelperArchive(file, packageInfo),
                // Approval satisfies the verification pin; keep only the local sibling link
                // so a B-only backup cannot drop the working local row on reimport.
                pendingRestore = entry.pendingRestore?.takeIf { it.retainedSiblingId != null }?.copy(
                    expectedSignatureHex = null,
                    expectHelper = false,
                    approvedFilename = null,
                    approvedVersionKey = null,
                    requestedVersionKey = null,
                    requestedAutoUpdate = null,
                    requestedLatest = null,
                    requestedPrerelease = null
                )
            )
            writeSourceEntries(entries)
            reload()
        }
    }

    suspend fun revokeTrustForSource(id: String) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val entries = readSourceEntries().toMutableList()
            val index = entries.indexOfFirst { it.id == id }
            if (index == -1) return@withContext

            val entry = entries[index]
            if (entry.trustedSignatureHex == null && entry.pendingRestore == null) return@withContext

            entries[index] = entry.copy(
                trustedSignatureHex = null,
                trustedAsHelperApp = false,
                pendingRestore = entry.pendingRestore?.takeIf { it.retainedSiblingId != null }?.copy(
                    expectedSignatureHex = null,
                    expectHelper = false,
                    approvedFilename = null,
                    approvedVersionKey = null,
                    requestedVersionKey = null,
                    requestedAutoUpdate = null,
                    requestedLatest = null,
                    requestedPrerelease = null
                )
            )
            writeSourceEntries(entries)
            reload()
        }
    }

    suspend fun setSourceAutoUpdate(id: String, enabled: Boolean) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val entries = readSourceEntries().map { entry ->
                if (entry.id == id) entry.copy(
                    autoUpdate = enabled,
                    pendingRestore = entry.pendingRestore?.let { pending ->
                        if (pending.requestedVersionKey != null) pending.copy(requestedAutoUpdate = enabled) else pending
                    }
                ) else entry
            }
            writeSourceEntries(entries)
            reload()
        }
    }

    suspend fun setSourceLatest(id: String, enabled: Boolean) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val entries = readSourceEntries().map { entry ->
                if (entry.id == id) {
                    entry.copy(
                        latest = enabled,
                        pendingRestore = entry.pendingRestore?.let { pending ->
                            if (pending.requestedVersionKey != null) pending.copy(requestedLatest = enabled) else pending
                        }
                    )
                } else {
                    entry
                }
            }
            writeSourceEntries(entries)
            reload()
        }
    }

    suspend fun setSourcePrerelease(id: String, enabled: Boolean) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val entries = readSourceEntries().map { entry ->
                if (entry.id == id) entry.copy(
                    prerelease = enabled,
                    pendingRestore = entry.pendingRestore?.let { pending ->
                        if (pending.requestedVersionKey != null) pending.copy(requestedPrerelease = enabled) else pending
                    }
                ) else entry
            }
            writeSourceEntries(entries)
            reload()
        }
    }

    private val updateCheckMutex = Mutex()

    /** Backups contain source metadata, not the managed APKs. Restore is not an automatic update. */
    suspend fun importSettingsWithDownloaderRestore(
        settings: PreferencesManager.SettingsSnapshot,
        applySettings: suspend (PreferencesManager.SettingsSnapshot) -> Unit
    ) = withContext(Dispatchers.IO) {
        // Standalone helper approvals belong to this device, even for a settings-only import.
        val localTrust = settings.copy(trustedApkDownloadHelpersJson = null)
        val raw = settings.downloaderPluginSourcesJson ?: return@withContext applySettings(localTrust)
        updateCheckMutex.withLock {
            val imported = if (raw.isBlank()) emptyList() else
                json.decodeFromString<List<DownloaderPluginSourceEntry>>(migrateManagerPluginSources(raw)).map { row ->
                    // Re-exported restores describe the requested APK, not the displaced local approval.
                    val pending = row.pendingRestore
                    val requested = pending?.takeIf { it.requestedVersionKey != null }
                    row.copy(
                        versionKey = pending?.requestedVersionKey ?: row.versionKey,
                        trustedSignatureHex = pending?.expectedSignatureHex ?: row.trustedSignatureHex,
                        autoUpdate = requested?.requestedAutoUpdate ?: row.autoUpdate,
                        latest = requested?.requestedLatest ?: row.latest,
                        prerelease = requested?.requestedPrerelease ?: row.prerelease
                    )
                }
            val local = readSourceEntries().map { it.copy(repoUrl = migrateManagerRepositoryUrl(it.repoUrl)) }
            // Match exact repository spellings first, as in importSourceEntries. An alias
            // can reuse a local APK and its trust only when both sides are unambiguous.
            fun identity(source: DownloaderPluginSourceEntry, aliases: Boolean): Pair<String, String> {
                if (source.repoUrl.isBlank()) return "" to source.assetSelector
                val repo = if (aliases) downloaderRepositoryKey(source.repoUrl) else source.repoUrl
                return repo to canonicalAssetSelector(source.assetSelector)
            }
            val exact = local.groupBy { identity(it, false) }
            val aliases = local.groupBy { identity(it, true) }
            val incoming = imported.groupingBy { identity(it, true) }.eachCount()
            val incomingExact = imported.groupingBy { identity(it, false) }.eachCount()
            val incomingAssets = imported.groupingBy { identity(it, true) to it.versionKey }.eachCount()
            val incomingFiles = imported.groupingBy { identity(it, true) to it.versionKey?.substringAfter(':') }.eachCount()
            val localIds = local.mapTo(mutableSetOf()) { it.id }
            val entries = imported.map { desired ->
                // A backup ID is not evidence that the APK in that directory belongs to this source.
                val file = sourceFile(desired)
                val key = identity(desired, true)
                val spelling = identity(desired, false)
                val candidates = exact[spelling].orEmpty()
                // Exact keys take priority over filename matches, independent of backup order.
                val filename = desired.versionKey?.substringAfter(':')
                fun canReuse(source: DownloaderPluginSourceEntry): Boolean {
                    val old = source.versionKey ?: return true
                    if (old != desired.versionKey && (key to old) in incomingAssets) return false
                    if (old.substringAfter(':') != filename && (key to old.substringAfter(':')) in incomingFiles) return false
                    val requested = desired.versionKey ?: return true
                    if (old == requested || old.substringAfter(':') == filename) return true
                    if (aliases[key]?.size != 1 || incoming[key] != 1) return false
                    // Losing the APK does not make two different files on one tag the same source.
                    return old.substringBefore(':') != requested.substringBefore(':')
                }
                val existing = candidates.singleOrNull { desired.versionKey != null && it.versionKey == desired.versionKey }
                    ?: desired.versionKey?.takeIf { incomingAssets[key to it] == 1 }?.let { version ->
                        aliases[key]?.singleOrNull { it.versionKey == version }
                    }
                    ?: filename?.takeIf { incomingFiles[key to it] == 1 }?.let { name ->
                        aliases[key]?.singleOrNull { it.versionKey?.substringAfter(':') == name && canReuse(it) }
                    }
                    ?: candidates.singleOrNull()?.takeIf { incomingExact[spelling] == 1 && canReuse(it) }
                    ?: aliases[key]?.singleOrNull()?.takeIf { incoming[key] == 1 && canReuse(it) }
                val remote = desired.repoUrl.matches(downloaderRepository) && desired.versionKey?.startsWith("local:") != true
                val present = existing != null && sourceFile(existing).isFile
                // Resolve damaged archives before the settings transaction. A failed reload or
                // a later write must not lose the requested key or the helper requirement.
                val needsRestore = remote && (existing == null || !present ||
                    loadManagedSource(existing, emptyMap(), emptyMap()).state is DownloaderPluginSourceState.State.Failed)
                // A different file can be a sibling even when the installed signer cannot authorize an upgrade.
                val checkSibling = remote && !needsRestore && filename != null && existing?.versionKey != null &&
                    existing.versionKey.substringAfter(':') != filename &&
                    (desired.restorePin() == null || existing.trustedSignatureHex == null ||
                        existing.trustedSignatureHex != desired.trustedSignatureHex)
                val retainedSiblingId = existing?.pendingRestore?.retainedSiblingId
                val pending = when {
                    checkSibling -> PendingDownloaderRestore(
                        expectedSignatureHex = desired.trustedSignatureHex,
                        expectHelper = desired.trustedAsHelperApp || desired.pendingRestore?.expectHelper == true,
                        requestedVersionKey = desired.versionKey,
                        retainedSiblingId = retainedSiblingId,
                        requestedAutoUpdate = desired.autoUpdate,
                        requestedLatest = desired.latest,
                        requestedPrerelease = desired.prerelease
                    )
                    !needsRestore -> existing?.pendingRestore?.takeIf { remote &&
                        (it.requestedVersionKey == null || it.requestedVersionKey == desired.versionKey)
                    }?.let { pending ->
                        if (pending.requestedVersionKey == null) {
                            val trusted = existing?.trustedSignatureHex != null
                            pending.copy(
                                expectedSignatureHex = if (trusted) pending.expectedSignatureHex
                                    else desired.trustedSignatureHex
                                        ?: desired.pendingRestore?.expectedSignatureHex ?: pending.expectedSignatureHex,
                                expectHelper = if (trusted) pending.expectHelper
                                    else desired.trustedAsHelperApp || desired.pendingRestore?.expectHelper == true,
                                approvedFilename = if (trusted) pending.approvedFilename
                                    else desired.pendingRestore?.approvedFilename,
                                approvedVersionKey = if (trusted) pending.approvedVersionKey
                                    else desired.pendingRestore?.approvedVersionKey,
                                requestedAutoUpdate = null, requestedLatest = null, requestedPrerelease = null
                            )
                        }
                        else pending.copy(
                            expectedSignatureHex = desired.trustedSignatureHex
                                ?: desired.pendingRestore?.expectedSignatureHex ?: pending.expectedSignatureHex,
                            expectHelper = desired.trustedAsHelperApp ||
                                desired.pendingRestore?.expectHelper == true,
                            requestedAutoUpdate = desired.autoUpdate,
                            requestedLatest = desired.latest,
                            requestedPrerelease = desired.prerelease
                        )
                    }
                    existing?.trustedSignatureHex != null -> existing.repairConstraints(desired)?.let { retained ->
                        if (retainedSiblingId != null) retained.copy(retainedSiblingId = retainedSiblingId) else retained
                    } ?: retainedSiblingId?.let { PendingDownloaderRestore(retainedSiblingId = it) }
                    else -> PendingDownloaderRestore(
                        desired.trustedSignatureHex ?: existing?.pendingRestore?.expectedSignatureHex,
                        desired.trustedAsHelperApp || desired.pendingRestore?.expectHelper == true,
                        requestedAutoUpdate = desired.pendingRestore?.requestedAutoUpdate,
                        requestedLatest = desired.pendingRestore?.requestedLatest,
                        requestedPrerelease = desired.pendingRestore?.requestedPrerelease,
                        retainedSiblingId = retainedSiblingId
                    )
                }
                when {
                    existing != null -> desired.copy(
                        id = existing.id,
                        repoUrl = existing.repoUrl,
                        versionKey = if (!needsRestore && present) existing.versionKey else desired.versionKey,
                        // A backup cannot undo a local revocation or change the pinned signer.
                        trustedSignatureHex = existing.trustedSignatureHex,
                        trustedAsHelperApp = existing.trustedAsHelperApp,
                        // A requested sibling keeps the working row's own policy until verification.
                        autoUpdate = if (checkSibling) existing.autoUpdate else desired.autoUpdate,
                        latest = if (checkSibling) existing.latest else desired.latest,
                        prerelease = if (checkSibling) existing.prerelease else desired.prerelease,
                        pendingRestore = pending
                    )
                    // A backup can identify the expected signer, not grant permission to run code.
                    else -> desired.copy(
                        id = if (file.exists() || desired.id in localIds) UUID.randomUUID().toString() else desired.id,
                        trustedSignatureHex = null,
                        trustedAsHelperApp = false,
                        pendingRestore = pending
                    )
                }
            }
            require(entries.distinctBy { it.id }.size == entries.size) { "Duplicate downloader source identity" }
            // A repeated restore must keep the local sibling saved alongside the verified pin.
            // Only a local pending record can supply this link, never the incoming backup.
            val retained = entries.mapNotNull { entry ->
                entry.pendingRestore?.retainedSiblingId?.let { id -> aliases[identity(entry, true)]?.singleOrNull { it.id == id } }
            }.distinctBy { it.id }.filterNot { sibling -> entries.any { it.id == sibling.id } }
            applySettings(localTrust.copy(downloaderPluginSourcesJson = json.encodeToString(entries + retained)))
            reload()

            // A repository can publish several plugins in the same release.
            val releases = mutableMapOf<Pair<String, String>, GitHubRelease>()
            var changed = false
            for ((index, entry) in entries.withIndex()) {
                val source = sourceStates.value[entry.id] ?: continue
                val desired = imported[index]
                if (!desired.repoUrl.matches(downloaderRepository) ||
                    desired.versionKey?.startsWith("local:") == true) continue
                val pin = desired.restorePin()
                val pendingChoice = source.entry.pendingRestore?.requestedVersionKey
                if (pendingChoice == null) {
                    if (source.state is DownloaderPluginSourceState.State.Untrusted) continue
                    if (source.state !is DownloaderPluginSourceState.State.Failed &&
                        sourceFile(source.entry).isFile && source.entry.trustedSignatureHex != desired.trustedSignatureHex) continue
                    if (source.state !is DownloaderPluginSourceState.State.Missing &&
                        source.state !is DownloaderPluginSourceState.State.Failed &&
                        (pin == null || pin == source.entry.versionKey)) continue
                }

                try {
                    currentCoroutineContext().ensureActive()
                    if (!restoreNetworkAllowed()) {
                        // A frozen sibling for an already approved signer still records the exact
                        // requested choice so an offline restart can offer it in the catalog.
                        val offlinePrior = source.entry
                        val priorPending = offlinePrior.pendingRestore
                        val retainedOnly = priorPending != null &&
                            priorPending.requestedVersionKey == null && priorPending.retainedSiblingId != null
                        if (pendingChoice == null && pin != null && desired.versionKey != null &&
                            desired.versionKey != offlinePrior.versionKey &&
                            (priorPending == null || retainedOnly) &&
                            desired.versionKey.substringAfter(':') != offlinePrior.versionKey?.substringAfter(':') &&
                            offlinePrior.trustedSignatureHex != null &&
                            offlinePrior.trustedSignatureHex == desired.trustedSignatureHex) {
                            val requested = PendingDownloaderRestore(
                                expectedSignatureHex = desired.trustedSignatureHex,
                                expectHelper = desired.trustedAsHelperApp || desired.pendingRestore?.expectHelper == true,
                                requestedVersionKey = desired.versionKey,
                                retainedSiblingId = priorPending?.retainedSiblingId,
                                requestedAutoUpdate = desired.autoUpdate,
                                requestedLatest = desired.latest,
                                requestedPrerelease = desired.prerelease
                            )
                            writeSourceEntries(readSourceEntries().map {
                                if (it.id == offlinePrior.id) it.copy(pendingRestore = requested) else it
                            })
                            changed = true
                        }
                        continue
                    }
                    val tag = pin?.substringBefore(':')
                    val pendingChoiceSettings = entry.pendingRestore?.takeIf { it.requestedVersionKey != null }
                    val requestedLatest = pendingChoiceSettings?.requestedLatest ?: entry.latest
                    val requestedPrerelease = pendingChoiceSettings?.requestedPrerelease ?: entry.prerelease
                    val channel = if (requestedLatest) null else requestedPrerelease
                    val key = downloaderRepositoryKey(entry.repoUrl) to (tag?.let { "tag:$it" } ?: "channel:$channel")
                    val release = releases.getOrPut(key) {
                        if (tag != null) releaseForTag(entry.repoUrl, tag, ::requireRestoreNetwork)
                        else latestReleaseFor(entry.repoUrl, channel, ::requireRestoreNetwork)
                    }
                    val prior = source.entry
                    if (pendingChoice != null) {
                        if (!release.hasSelectedSibling(prior)) {
                            // A unique upgrade is not a reason to replace a working APK on restore.
                            if (release.selectorAssets(prior).singleOrNull()?.let { releaseVersionKey(release, it) } == pendingChoice) {
                                writeSourceEntries(readSourceEntries().map { if (it == prior) it.copy(pendingRestore = null) else it })
                                changed = true
                            }
                            continue
                        }
                    }
                    updateEntry(prior, selectedRelease = release, desired = desired, pin = pin, checkNetwork = true)
                    changed = true
                } catch (cancelled: CancellationException) {
                    // Earlier files are already committed. Publish them before propagating cancellation.
                    if (changed) withContext(NonCancellable) { reload() }
                    throw cancelled
                } catch (error: Exception) {
                    // Keep the other sources usable. Provider exceptions may contain signed URLs.
                    Log.w(tag, "Failed to restore downloader APK (${error.javaClass.simpleName})")
                }
            }
            if (changed) withContext(NonCancellable) { reload() }
        }
    }

    // A locally approved signer is still required. A backup can narrow the expected
    // archive type during repair, but it cannot authorize that type on this device.
    private fun DownloaderPluginSourceEntry.repairConstraints(desired: DownloaderPluginSourceEntry): PendingDownloaderRestore? {
        val existing = pendingRestore
        val helper = !trustedAsHelperApp &&
            (desired.trustedAsHelperApp || desired.pendingRestore?.expectHelper == true)
        val approved = if (existing?.approvedFilename != null) existing.approvedVersionKey else versionKey
        val name = existing?.approvedFilename ?: approved?.substringAfter(':')
        if (name == null || name == desired.versionKey?.substringAfter(':')) {
            return if (helper) PendingDownloaderRestore(trustedSignatureHex, expectHelper = true) else null
        }
        return PendingDownloaderRestore(
            expectedSignatureHex = desired.trustedSignatureHex ?: existing?.expectedSignatureHex ?: trustedSignatureHex,
            expectHelper = helper, approvedFilename = name, approvedVersionKey = approved
        )
    }

    private fun DownloaderPluginSourceEntry.restorePin() = versionKey?.takeUnless { autoUpdate || latest }

    private suspend fun restoreNetworkAllowed() = networkInfo.isConnected() &&
        (prefs.allowMeteredUpdates.get() || networkInfo.isUnmetered())

    private suspend fun requireRestoreNetwork() {
        check(restoreNetworkAllowed()) { "Downloader restore network unavailable" }
    }

    // Validate the installed path while rollback is possible. Only local approval permits loading code.
    private suspend fun validateManagedReplacement(entry: DownloaderPluginSourceEntry): DownloaderPluginSourceEntry {
        if (entry.trustedSignatureHex == null) return entry
        val state = loadManagedSource(entry, emptyMap(), emptyMap()).state
        check(state is DownloaderPluginSourceState.State.Loaded ||
            state is DownloaderPluginSourceState.State.HelperApp) { "Restored downloader failed to load" }
        // A replacement is not a legacy helper. Clear ordinary approval before reload can migrate it.
        if (state is DownloaderPluginSourceState.State.HelperApp && !entry.trustedAsHelperApp) {
            return entry.copy(
                trustedSignatureHex = null,
                pendingRestore = if (entry.autoUpdate || entry.repoUrl.isBlank()) null
                    else PendingDownloaderRestore(entry.trustedSignatureHex, expectHelper = true)
            )
        }
        return entry
    }

    private fun downloaderRepositoryKey(url: String) = url.trimEnd('/').removeSuffix(".git")
        .replaceFirst("https://api.github.com/repos/", "https://github.com/").lowercase()

    private val downloaderRepository = Regex(
        "https://(?:github[.]com|api[.]github[.]com/repos)/[A-Za-z0-9-]+/[A-Za-z0-9_.-]+/?"
    )

    suspend fun updateCheck() = updateCheckMutex.withLock {
        if (!restoreNetworkAllowed()) return@withLock
        withContext(Dispatchers.IO) {
            try {
                checkDownloaderUpdates()
            } finally {
                // A later request can be cancelled after a sibling committed its APK.
                withContext(NonCancellable) { reload() }
            }
        }
    }

    private suspend fun checkDownloaderUpdates() {
        var entries = readSourceEntries()
        // The scheduled worker can run before the first load. File existence alone
        // cannot distinguish a working plugin from an archive without plugin metadata.
        if (entries.any { it.autoUpdate && (it.trustedSignatureHex != null || it.pendingRestore != null) &&
                sourceStates.value[it.id]?.entry != it }) {
            reload()
            entries = readSourceEntries()
        }
        val storage = app.getSharedPreferences("downloader-update-notifications", Context.MODE_PRIVATE)
        val pending = runCatching {
            json.decodeFromString<List<PendingDownloaderUpdate>>(
                storage.getString("pending", "[]") ?: "[]")
        }.getOrDefault(emptyList()).associateByTo(linkedMapOf()) { it.sourceId }
        pending.keys.retainAll(entries.filter { !it.autoUpdate }.map { it.id }.toSet())
        val completed = mutableListOf<PendingDownloaderUpdate>()
        for (entry in entries) {
            if (!entry.repoUrl.startsWith("https://")) continue
            try {
                currentCoroutineContext().ensureActive()
                if (!restoreNetworkAllowed()) break
                val pendingChoiceSettings = entry.pendingRestore?.takeIf { it.requestedVersionKey != null }
                val requestedLatest = pendingChoiceSettings?.requestedLatest ?: entry.latest
                val requestedPrerelease = pendingChoiceSettings?.requestedPrerelease ?: entry.prerelease
                val release = latestReleaseFor(entry.repoUrl, if (requestedLatest) null else requestedPrerelease,
                    ::requireRestoreNetwork)
                val asset = release.matchingAsset(entry, sources = entries)
                if (asset == null) {
                    pending.remove(entry.id)
                    continue
                }
                val key = releaseVersionKey(release, asset)
                val siblingChoice = release.hasSelectedSibling(entry)
                val automatic = if (siblingChoice) entry.pendingRestore?.takeIf { it.requestedVersionKey != null }
                    ?.requestedAutoUpdate ?: entry.autoUpdate else entry.autoUpdate
                val mode = when {
                    automatic && siblingChoice -> SourceUpdateMode.FORCE
                    siblingChoice && !automatic -> SourceUpdateMode.SKIP
                    else -> shouldAutoUpdate(entry, sourceStates.value[entry.id]?.state)
                }
                if (key == entry.versionKey && mode != SourceUpdateMode.FORCE && sourceFile(entry).isFile) {
                    pending.remove(entry.id)
                    continue
                }
                val notice = PendingDownloaderUpdate(
                    entry.id, entry.versionKey, if (entry.latest) null else entry.prerelease,
                    sourceStates.value[entry.id]?.name ?: entry.assetSelector, release.tagName)
                if (mode != SourceUpdateMode.SKIP) {
                    val updated = updateEntry(entry, selectedRelease = release, checkNetwork = true)
                    pending.remove(entry.id)
                    if (updated.trustedSignatureHex != null) completed.add(notice)
                } else if (!automatic) pending[entry.id] = notice
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(tag, "Failed to check downloader source (${error.javaClass.simpleName})")
            }
        }
        storage.edit().putString("pending", json.encodeToString(pending.values.toList())).apply()
        DownloaderUpdateNotifications.showAvailable(app, pending.values.toList())
        DownloaderUpdateNotifications.showCompleted(app, completed)
    }

    suspend fun importSourceFile(uri: Uri) = updateCheckMutex.withLock {
        withContext(Dispatchers.IO) {
            val file = File.createTempFile("downloader-import-", ".apk", app.cacheDir)
            try {
                requireNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                val info = readArchivePackageInfo(file)
                val entries = readSourceEntries()
                val existing = entries.firstOrNull {
                    it.repoUrl.isBlank() && it.assetSelector == info.packageName
                }
                val entry = existing ?: DownloaderPluginSourceEntry(
                    id = UUID.randomUUID().toString(), repoUrl = "",
                    assetSelector = info.packageName, autoUpdate = false)
                val target = sourceFile(entry)
                check(target.parentFile?.let { it.mkdirs() || it.isDirectory } == true)
                reloadMutex.withLock {
                    replaceManagedApk(file, target) {
                        val validated = validateManagedReplacement(entry)
                        writeSourceEntries(if (existing == null) entries + validated else entries.map {
                            if (it == existing) validated else it
                        })
                    }
                }
                withContext(NonCancellable) { reload() }
            } finally {
                file.delete()
            }
        }
    }

    private suspend fun replaceManagedApk(file: File, target: File, save: suspend () -> Unit) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val backup = if (target.isFile) {
                File.createTempFile("downloader-backup-", ".apk", target.parentFile)
            } else null
            var retainBackup = false
            try {
                if (backup != null) {
                    target.copyTo(backup, overwrite = true)
                    if (!target.canWrite()) check(backup.setReadOnly())
                }
                java.nio.file.Files.move(file.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                try {
                    save()
                } catch (failure: Throwable) {
                    runCatching {
                        if (backup != null) java.nio.file.Files.move(backup.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        else check(target.delete() || !target.exists())
                    }.onFailure {
                        retainBackup = true
                        failure.addSuppressed(it)
                    }
                    throw failure
                }
            } finally {
                if (!retainBackup) backup?.delete()
            }
        }
    }

    suspend fun catalogAssets(
        onProviderFailure: ((String) -> Unit)? = null
    ): List<DownloaderCatalogItem> = withContext(Dispatchers.IO) {
        var failure: Exception? = null
        var providerLoaded = false
        val assets = listOf("https://github.com/brosssh/revanced-manager-downloaders",
            "https://github.com/rushiranpise/helper-for-morphe").flatMap { repo ->
            try {
                val release = latestImportReleaseFor(repo)
                val groups = release.assets.filter(::isSupportedDownloaderAsset).groupBy {
                    canonicalAssetSelector(normalizeAssetSelector(it.name))
                }
                val saved = if (groups.values.none { it.size > 1 }) emptyMap() else readSourceEntries()
                    .filter { downloaderRepositoryKey(it.repoUrl) == downloaderRepositoryKey(repo) }
                    .groupingBy { canonicalAssetSelector(it.assetSelector) to (it.pendingRestore?.requestedVersionKey ?: it.versionKey) }
                    .eachCount()
                providerLoaded = true
                groups.flatMap { (selector, choices) ->
                    // Never guess a sibling. An exact saved asset can still be repaired.
                    val visible = if (choices.size == 1) choices else {
                        val counts = choices.groupingBy { it.name }.eachCount()
                        choices.filter { asset ->
                            counts[asset.name] == 1 && saved[selector to releaseVersionKey(release, asset)] == 1
                        }
                    }
                    visible.map { asset ->
                        val key = releaseVersionKey(release, asset)
                        DownloaderCatalogItem(
                            id = "$repo|$selector|${asset.name}",
                            name = if (visible.size > 1) asset.name else selector.toReadableSourceName().toDownloaderMainName(),
                            version = release.tagName,
                            repoUrl = repo,
                            assetSelector = selector,
                            downloadUrl = asset.downloadUrl,
                            versionKey = key,
                            size = asset.size,
                            hasSelectorSiblings = choices.size > 1
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error
                onProviderFailure?.invoke(repo)
                Log.w(tag, "Failed to load downloader catalog from " + repo, error)
                emptyList()
            }
        }
        if (!providerLoaded) failure?.let { throw it }
        assets
    }

    fun catalogSource(
        item: DownloaderCatalogItem,
        sources: Map<String, DownloaderPluginSourceState> = sourceStates.value
    ): DownloaderPluginSourceState? {
        val candidates = sources.values.filter {
            canonicalAssetSelector(it.entry.assetSelector) == item.assetSelector &&
                downloaderRepositoryKey(it.repoUrl) == downloaderRepositoryKey(item.repoUrl)
        }
        return candidates.singleOrNull { it.entry.versionKey == item.versionKey }
            ?: candidates.singleOrNull { it.entry.versionKey?.substringAfter(':') == item.versionKey.substringAfter(':') }
            ?: candidates.singleOrNull()?.takeUnless {
                it.entry.pendingRestore?.requestedVersionKey == item.versionKey ||
                    it.entry.versionKey?.substringBefore(':') == item.versionKey.substringBefore(':')
            }
    }

    fun unwrapParceledData(data: ParceledDownloaderData): Pair<LoadedDownloaderPlugin, Parcelable> {
        val allLoadedPlugins = _pluginStates.value.values
            .filterIsInstance<DownloaderPluginState.Loaded>()
            .flatMap { it.plugins } +
            _sourceStates.value.values
                .mapNotNull { state ->
                    (state.state as? DownloaderPluginSourceState.State.Loaded)?.plugins
                }
                .flatten()

        val plugin = data.pluginId
            ?.let { pluginId -> allLoadedPlugins.firstOrNull { it.id == pluginId } }
            ?: run {
                val fallbackPlugins = (_pluginStates.value[data.pluginPackageName] as? DownloaderPluginState.Loaded)
                    ?.plugins
                    ?: allLoadedPlugins.filter { it.packageName == data.pluginPackageName }
                if (fallbackPlugins.isEmpty()) {
                    throw Exception("Downloader plugin with name ${data.pluginPackageName} is not available")
                }

                data.pluginClassName
                    ?.let { className -> fallbackPlugins.firstOrNull { it.className == className } }
                    ?: fallbackPlugins.firstOrNull()
            }
            ?: throw Exception("No downloader implementation is available for ${data.pluginPackageName}")

        return plugin to data.unwrapWith(plugin)
    }

    suspend fun trustPackage(packageName: String) {
        trustDao.upsertTrust(
            TrustedDownloaderPlugin(
                packageName,
                pm.getSignature(packageName).toByteArray()
            )
        )

        reload()
        prefs.edit {
            acknowledgedDownloaderPlugins += packageName
        }
    }

    suspend fun revokeTrustForPackage(packageName: String) =
        trustDao.remove(packageName).also { reload() }

    suspend fun acknowledgeAllNewPlugins() =
        acknowledgedDownloaderPlugins.update(installedPluginPackageNames.value)

    suspend fun removePlugin(packageName: String) {
        trustDao.remove(packageName)
        acknowledgedDownloaderPlugins.update(acknowledgedDownloaderPlugins.get() - packageName)
        _pluginStates.value = _pluginStates.value - packageName
        installedPluginPackageNames.value = installedPluginPackageNames.value - packageName
    }

    private suspend fun loadInstalledPlugin(packageName: String): DownloaderPluginState {
        try {
            if (!verify(packageName)) return DownloaderPluginState.Untrusted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Got exception while verifying plugin $packageName", e)
            return DownloaderPluginState.Failed(e)
        }

        return try {
            val packageInfo = pm.getPackageInfo(packageName, flags = PackageManager.GET_META_DATA)!!
            val pluginContext = app.createPackageContext(packageName, 0)
            val resolved = loadResolvedPluginPackage(
                packageInfo = packageInfo,
                pluginContext = pluginContext,
                sourceId = null
            )

            DownloaderPluginState.Loaded(
                plugins = resolved.plugins,
                classLoader = resolved.classLoader,
                name = resolved.displayName
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(tag, "Failed to load plugin $packageName", t)
            DownloaderPluginState.Failed(t)
        }
    }

    private suspend fun loadManagedSource(
        entry: DownloaderPluginSourceEntry,
        installedHelperVersions: Map<String, String?>,
        installedHelperSignatures: Map<String, String>
    ): DownloaderPluginSourceState {
        val file = sourceFile(entry)
        val fallbackName = entry.assetSelector.toReadableSourceName()
        if (!file.exists()) {
            return DownloaderPluginSourceState(
                entry = entry,
                name = fallbackName,
                version = null,
                repoUrl = entry.repoUrl,
                state = DownloaderPluginSourceState.State.Missing
            )
        }

        return try {
            ensureManagedSourceIsReadOnly(file)
            val packageInfo = readArchivePackageInfo(file)
            val helperApp = ApkDownloadHelperContract.isHelperArchive(file, packageInfo)
            val displayName = pm.getArchiveLabel(file, packageInfo) ?: fallbackName
            when (val trust = verifyArchiveTrust(entry, packageInfo)) {
                ArchiveTrust.Trusted -> Unit
                is ArchiveTrust.Untrusted -> {
                    return DownloaderPluginSourceState(
                        entry = entry,
                        name = displayName,
                        version = packageInfo.versionName,
                        repoUrl = entry.repoUrl,
                        state = DownloaderPluginSourceState.State.Untrusted(
                            packageName = packageInfo.packageName,
                            signature = trust.signatureHex,
                            helperApp = helperApp
                        )
                    )
                }
                is ArchiveTrust.Mismatch -> {
                    return DownloaderPluginSourceState(
                        entry = entry,
                        name = displayName,
                        version = packageInfo.versionName,
                        repoUrl = entry.repoUrl,
                        state = DownloaderPluginSourceState.State.Untrusted(
                            packageName = packageInfo.packageName,
                            signature = trust.signatureHex,
                            helperApp = helperApp
                        )
                    )
                }
                is ArchiveTrust.Unreadable -> {
                    return DownloaderPluginSourceState(
                        entry = entry,
                        name = displayName,
                        version = packageInfo.versionName,
                        repoUrl = entry.repoUrl,
                        state = DownloaderPluginSourceState.State.Failed(trust.throwable)
                    )
                }
            }

            if (entry.trustedAsHelperApp && !helperApp) {
                return DownloaderPluginSourceState(
                    entry = entry,
                    name = displayName,
                    version = packageInfo.versionName,
                    repoUrl = entry.repoUrl,
                    state = DownloaderPluginSourceState.State.Untrusted(
                        packageName = packageInfo.packageName,
                        signature = archiveSignatureHex(packageInfo),
                        helperApp = false
                    )
                )
            }

            if (helperApp) {
                return DownloaderPluginSourceState(
                    entry = entry,
                    name = displayName,
                    version = packageInfo.versionName,
                    repoUrl = entry.repoUrl,
                    state = DownloaderPluginSourceState.State.HelperApp(
                        packageName = packageInfo.packageName,
                        installed = packageInfo.packageName in installedHelperVersions,
                        installedVersion = installedHelperVersions[packageInfo.packageName],
                        installedSignerTrusted = installedHelperSignatures[packageInfo.packageName]
                            ?.let { it == entry.trustedSignatureHex }
                            ?: false
                    )
                )
            }

            val pluginContext = createArchiveContext(packageInfo)
            val resolved = loadResolvedPluginPackage(
                packageInfo = packageInfo,
                pluginContext = pluginContext,
                sourceId = entry.id
            )
            DownloaderPluginSourceState(
                entry = entry,
                name = resolved.displayName,
                version = resolved.version,
                repoUrl = entry.repoUrl,
                state = DownloaderPluginSourceState.State.Loaded(resolved.plugins)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(tag, "Failed to load managed downloader source ${entry.repoUrl}", t)
            DownloaderPluginSourceState(
                entry = entry,
                name = fallbackName,
                version = null,
                repoUrl = entry.repoUrl,
                state = DownloaderPluginSourceState.State.Failed(t)
            )
        }
    }

    private data class ResolvedPluginPackage(
        val plugins: List<LoadedDownloaderPlugin>,
        val classLoader: ClassLoader,
        val displayName: String,
        val version: String
    )

    private fun loadResolvedPluginPackage(
        packageInfo: PackageInfo,
        pluginContext: Context,
        sourceId: String?
    ): ResolvedPluginPackage {
        val classNames = resolveClassNames(packageInfo, pluginContext)
        val classLoader = PathClassLoader(packageInfo.applicationInfo!!.sourceDir, app.classLoader)
        val packageLabel = with(pm) { packageInfo.label() }.toDownloaderDisplayName()

        val scopeImpl = object : LegacyScope, ModernScope, RevancedLegacyScope, RevancedModernScope {
            override val hostPackageName = app.packageName
            override val pluginPackageName = pluginContext.packageName
            override val downloaderPackageName = pluginContext.packageName
        }

        val loadedPlugins = classNames.map { className ->
            val downloader = classLoader
                .loadClass(className)
                .getDownloaderBuilder()
                .buildDownloader(scopeImpl, pluginContext)
            val fallbackName = if (classNames.size > 1) {
                className.substringAfterLast('.')
            } else {
                packageLabel
            }

            LoadedDownloaderPlugin(
                packageName = packageInfo.packageName,
                className = className,
                name = downloader.resolveName(pluginContext, fallbackName).toDownloaderDisplayName(),
                version = packageInfo.versionName ?: "0",
                sourceId = sourceId,
                getImpl = downloader.resolveGet(),
                downloadImpl = downloader.resolveDownload(),
                classLoader = classLoader
            )
        }

        return ResolvedPluginPackage(
            plugins = loadedPlugins,
            classLoader = classLoader,
            displayName = if (loadedPlugins.size == 1) loadedPlugins.first().name else packageLabel,
            version = packageInfo.versionName ?: "0"
        )
    }

    private suspend fun verify(packageName: String): Boolean {
        val expectedSignature = trustDao.getTrustedSignature(packageName) ?: return false
        return pm.hasSignature(packageName, expectedSignature)
    }

    private suspend fun verify(packageInfo: PackageInfo): Boolean {
        val expectedSignature = trustDao.getTrustedSignature(packageInfo.packageName) ?: return false
        val actualSignature = pm.getSignature(packageInfo)?.toByteArray() ?: return false
        return actualSignature.contentEquals(expectedSignature)
    }

    private fun readArchivePackageInfo(file: File): PackageInfo {
        val packageInfo = pm.getPackageInfo(file, includeSigning = true)
            ?: throw Exception("Failed to read downloader archive ${file.name}")
        return packageInfo
    }

    private fun verifyArchiveTrust(
        entry: DownloaderPluginSourceEntry,
        packageInfo: PackageInfo
    ): ArchiveTrust {
        val actualSignatureHex = runCatching { archiveSignatureHex(packageInfo) }
            .getOrElse { return ArchiveTrust.Unreadable(it) }
        val expectedSignatureHex = entry.trustedSignatureHex
            ?: return ArchiveTrust.Untrusted(actualSignatureHex)

        return if (actualSignatureHex == expectedSignatureHex) {
            ArchiveTrust.Trusted
        } else {
            ArchiveTrust.Mismatch(actualSignatureHex)
        }
    }

    private fun archiveSignatureHex(packageInfo: PackageInfo): String {
        val signature = pm.getSignature(packageInfo)?.toByteArray()
            ?: throw SecurityException("Failed to read signer for ${packageInfo.packageName}")
        return signature.toSignatureHex()
    }

    private fun installedSignatureHex(packageName: String): String =
        pm.getSignature(packageName).toByteArray().toSignatureHex()

    private fun ByteArray.toSignatureHex(): String =
        joinToString(separator = "") { byte -> "%02X".format(byte) }

    private suspend fun readTrustedApkDownloadHelpers(): Map<String, String> {
        val raw = prefs.trustedApkDownloadHelpersJson.get()
        if (raw.isBlank()) return emptyMap()
        return runCatching { json.decodeFromString<Map<String, String>>(raw) }
            .getOrElse {
                Log.e(tag, "Failed to decode trusted APK download helpers", it)
                emptyMap()
            }
    }

    private suspend fun writeTrustedApkDownloadHelpers(entries: Map<String, String>) {
        prefs.trustedApkDownloadHelpersJson.update(
            if (entries.isEmpty()) "" else json.encodeToString<Map<String, String>>(entries.toSortedMap())
        )
    }

    private fun migrateHelperTrustScope(
        entry: DownloaderPluginSourceEntry
    ): DownloaderPluginSourceEntry {
        if (entry.trustedSignatureHex == null || entry.trustedAsHelperApp) return entry
        val file = sourceFile(entry)
        if (!file.isFile) return entry
        val packageInfo = runCatching { readArchivePackageInfo(file) }.getOrNull() ?: return entry
        return if (ApkDownloadHelperContract.isHelperArchive(file, packageInfo)) {
            entry.copy(trustedAsHelperApp = true)
        } else {
            entry
        }
    }

    private suspend fun readSourceEntries(): List<DownloaderPluginSourceEntry> {
        val raw = prefs.downloaderPluginSourcesJson.get()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            json.decodeFromString<List<DownloaderPluginSourceEntry>>(raw)
        }.getOrElse {
            Log.e(tag, "Failed to decode downloader source entries", it)
            emptyList()
        }
    }

    private suspend fun writeSourceEntries(entries: List<DownloaderPluginSourceEntry>) {
        prefs.downloaderPluginSourcesJson.update(
            json.encodeToString(entries.sortedBy { "${it.repoUrl}|${it.assetSelector}|${it.id}" })
        )
    }

    private suspend fun importSourceEntries(
        importRequest: ImportRequest,
        onProgress: ((RuntimeDownloadProgress) -> Unit)? = null
    ): List<DownloaderPluginSourceEntry> {
        val release = releaseForImport(importRequest)
        val apkAssets = release.assets.filter(::isSupportedDownloaderAsset)
        if (apkAssets.isEmpty()) {
            error("No downloader APK assets found for ${importRequest.repoUrl}")
        }

        val selectedAssets = when (importRequest) {
            is ImportRequest.Asset -> listOf(apkAssets.singleOrNull { it.name == importRequest.assetName }
                ?: error("No unique matching downloader APK asset found for ${importRequest.repoUrl}"))
            is ImportRequest.Release,
            is ImportRequest.Repository -> {
                // Two assets with the same selector would overwrite the same managed APK.
                require(apkAssets.distinctBy { canonicalAssetSelector(normalizeAssetSelector(it.name)) }.size == apkAssets.size) {
                    "Multiple downloader APKs match the same source. Import an exact release asset URL."
                }
                apkAssets
            }
        }

        val entries = readSourceEntries().toMutableList()
        val importedEntries = mutableListOf<DownloaderPluginSourceEntry>()
        selectedAssets.forEach { asset ->
            val selector = canonicalAssetSelector(normalizeAssetSelector(asset.name))
            val versionKey = releaseVersionKey(release, asset)
            val candidates = entries.indices.filter {
                canonicalAssetSelector(entries[it].assetSelector) == selector &&
                    downloaderRepositoryKey(entries[it].repoUrl) == downloaderRepositoryKey(importRequest.repoUrl)
            }
            // A selector is not an asset identity when a release contains sibling APKs.
            // Prefer the exact key, then an unchanged filename across tags. Only a
            // unique release and source can fall back to a normalized filename.
            val matching = candidates.filter { entries[it].versionKey == versionKey }.ifEmpty {
                candidates.filter { entries[it].pendingRestore?.requestedVersionKey == versionKey }
            }.ifEmpty {
                candidates.filter { (entries[it].pendingRestore?.requestedVersionKey ?: entries[it].versionKey)
                    ?.substringAfter(':') == asset.name }
            }
            val existingIndex = matching.singleOrNull { entries[it].repoUrl == importRequest.repoUrl }
                ?: matching.singleOrNull()
                ?: candidates.singleOrNull()?.takeIf { index ->
                    val oldKey = entries[index].versionKey
                    (oldKey == null || oldKey.substringBefore(':') != release.tagName) &&
                        apkAssets.count { canonicalAssetSelector(normalizeAssetSelector(it.name)) == selector } == 1
                } ?: -1
            val existing = entries.getOrNull(existingIndex)
            val sourceEntry = when {
                existing == null -> DownloaderPluginSourceEntry(
                    id = UUID.randomUUID().toString(),
                    repoUrl = importRequest.repoUrl,
                    assetSelector = selector,
                    prerelease = release.prerelease
                )
                // An exact pending import completes the existing restore, including its channel choices.
                existing.pendingRestore != null &&
                    (existing.pendingRestore.requestedVersionKey ?: existing.versionKey) == versionKey -> existing
                else -> existing.copy(repoUrl = importRequest.repoUrl, assetSelector = selector, prerelease = release.prerelease)
            }
            val pendingKey = sourceEntry.pendingRestore?.requestedVersionKey
            val source = sourceEntry.targetForAsset(release, asset,
                allowFrozenChoice = pendingKey == null || pendingKey == versionKey)
            downloadAssetToEntry(source.forVerification(), asset, onProgress) {
                val entry = validateManagedReplacement(source.withDownloadedVersion(versionKey))
                entries.recordDownload(existingIndex, entry)
                writeSourceEntries(entries)
                importedEntries += entry
            }
        }
        return importedEntries
    }

    private suspend fun updateEntry(
        entry: DownloaderPluginSourceEntry,
        selectedRelease: GitHubRelease? = null,
        desired: DownloaderPluginSourceEntry = entry,
        pin: String? = null,
        onProgress: ((RuntimeDownloadProgress) -> Unit)? = null,
        checkNetwork: Boolean = false,
        allowFrozenChoice: Boolean = true
    ): DownloaderPluginSourceEntry {
        // Keep the downloaded APK and notification on the same checked release.
        val release = selectedRelease ?: latestReleaseFor(
            repoUrl = entry.repoUrl,
            prerelease = if (entry.latest) null else entry.prerelease,
            beforeRequest = if (checkNetwork) ::requireRestoreNetwork else null
        )
        val requestedKey = if (pin != null) pin else if (allowFrozenChoice)
            desired.pendingRestore?.requestedVersionKey ?: desired.versionKey else desired.versionKey
        val asset = release.matchingAsset(entry, requestedKey, pinned = pin != null, sources = readSourceEntries())
            ?: error("No unique matching downloader APK asset found for ${entry.repoUrl}")
        val target = entry.targetForAsset(release, asset, desired, allowFrozenChoice)
        var updated = target.withDownloadedVersion(releaseVersionKey(release, asset), preservePendingChoice = pin != null)
        downloadAssetToEntry(target.forVerification(desired), asset, onProgress, checkNetwork) {
            val entries = readSourceEntries()
            val index = entries.indexOf(entry)
            check(index >= 0) { "Downloader source changed during update" }
            updated = validateManagedReplacement(updated)
            if (updated != entry) writeSourceEntries(entries.toMutableList().apply { recordDownload(index, updated) })
        }
        return updated
    }

    private fun MutableList<DownloaderPluginSourceEntry>.recordDownload(index: Int, entry: DownloaderPluginSourceEntry) {
        val prior = getOrNull(index)
        when {
            prior == null -> add(entry)
            prior.id == entry.pendingRestore?.retainedSiblingId -> {
                this[index] = prior.copy(
                    versionKey = prior.pendingRestore?.takeIf { it.approvedFilename != null }
                        ?.approvedVersionKey ?: prior.versionKey,
                    pendingRestore = null
                )
                add(if (entry.autoUpdate) entry.copy(pendingRestore = null) else entry)
            }
            else -> this[index] = entry
        }
    }

    private fun DownloaderPluginSourceEntry.targetForAsset(
        release: GitHubRelease,
        asset: GitHubAsset,
        desired: DownloaderPluginSourceEntry = this,
        allowFrozenChoice: Boolean = true
    ): DownloaderPluginSourceEntry {
        val approved = if (pendingRestore?.approvedFilename != null) pendingRestore.approvedVersionKey else versionKey
        val original = pendingRestore?.approvedFilename ?: approved?.substringAfter(':') ?: return this
        if (original == asset.name) return this
        val requestedAutoUpdate = pendingRestore?.requestedAutoUpdate ?: desired.autoUpdate
        val requestedLatest = pendingRestore?.requestedLatest ?: desired.latest
        val frozenChoice = pendingRestore?.requestedVersionKey?.takeUnless {
            !allowFrozenChoice || requestedAutoUpdate || requestedLatest
        }
        if (frozenChoice != null) {
            val choices = release.selectorAssets(this)
            require(frozenChoice == releaseVersionKey(release, asset) &&
                (choices.size == 1 || release.hasSelectedSibling(this))) {
                "Frozen downloader sibling is unavailable"
            }
        }
        val backupSigner = pendingRestore?.expectedSignatureHex
        val keepsLocalApproval = pendingRestore?.approvedFilename == null || backupSigner == null ||
            trustedSignatureHex == backupSigner
        val crossTag = approved != null && approved.substringBefore(':') != release.tagName
        val uniqueRename = crossTag && release.selectorAssets(this).size == 1
        if (uniqueRename && keepsLocalApproval) return this
        // Finish the pending row in fresh storage. Its verification requirements are not approval.
        val signer = pendingRestore?.expectedSignatureHex ?: desired.trustedSignatureHex
            ?: desired.pendingRestore?.expectedSignatureHex ?: trustedSignatureHex
        val retainSibling = (frozenChoice != null &&
            (trustedSignatureHex == null || trustedSignatureHex != signer)) ||
            (crossTag && !keepsLocalApproval && pendingRestore?.approvedFilename != null &&
                pendingRestore?.expectHelper != true)
        return copy(
            id = UUID.randomUUID().toString(), trustedSignatureHex = null, trustedAsHelperApp = false,
            autoUpdate = pendingRestore?.requestedAutoUpdate ?: desired.autoUpdate,
            latest = pendingRestore?.requestedLatest ?: desired.latest,
            prerelease = pendingRestore?.requestedPrerelease ?: desired.prerelease,
            pendingRestore = PendingDownloaderRestore(signer, forVerification(desired).trustedAsHelperApp,
                retainedSiblingId = if (retainSibling) id else null)
        )
    }

    // A frozen source keeps its verification constraints until local approval or revocation.
    private fun DownloaderPluginSourceEntry.withDownloadedVersion(
        key: String,
        preservePendingChoice: Boolean = false,
    ) = copy(versionKey = key, pendingRestore = pendingRestore?.takeUnless {
        (autoUpdate && it.retainedSiblingId == null) ||
            (it.approvedFilename != null && !it.expectHelper)
    }?.let { pending ->
        // Repairing a pinned original file does not consume a different pending choice.
        if (preservePendingChoice && pending.requestedVersionKey != null && pending.requestedVersionKey != key) {
            pending
        } else {
            pending.copy(approvedFilename = null, approvedVersionKey = null, requestedVersionKey = null,
                requestedAutoUpdate = null, requestedLatest = null, requestedPrerelease = null,
                expectedSignatureHex = if (trustedSignatureHex != null &&
                    pending.expectedSignatureHex != trustedSignatureHex) null else pending.expectedSignatureHex)
        }
    })

    // Only pass this copy to the archive verifier. A backup cannot grant local approval.
    private fun DownloaderPluginSourceEntry.forVerification(desired: DownloaderPluginSourceEntry = this) =
        copy(
            trustedSignatureHex = trustedSignatureHex ?: pendingRestore?.expectedSignatureHex ?: desired.trustedSignatureHex,
            trustedAsHelperApp = trustedAsHelperApp || pendingRestore?.expectHelper == true ||
                desired.trustedAsHelperApp || desired.pendingRestore?.expectHelper == true
        )

    private fun GitHubRelease.selectorAssets(entry: DownloaderPluginSourceEntry): List<GitHubAsset> {
        val selector = canonicalAssetSelector(entry.assetSelector)
        return assets.filter {
            isSupportedDownloaderAsset(it) && canonicalAssetSelector(normalizeAssetSelector(it.name)) == selector
        }
    }

    private fun GitHubRelease.hasSelectedSibling(entry: DownloaderPluginSourceEntry): Boolean {
        val key = entry.pendingRestore?.requestedVersionKey ?: return false
        val choices = selectorAssets(entry)
        return choices.size > 1 && choices.count { releaseVersionKey(this, it) == key } == 1
    }

    private fun GitHubRelease.matchingAsset(
        entry: DownloaderPluginSourceEntry,
        versionKey: String? = entry.pendingRestore?.requestedVersionKey ?: entry.versionKey,
        pinned: Boolean = false,
        sources: List<DownloaderPluginSourceEntry> = emptyList()
    ): GitHubAsset? {
        val candidates = selectorAssets(entry)
        // A different filename on the same tag is a sibling, not a newer release.
        if (pinned || versionKey?.startsWith("$tagName:") == true) {
            return candidates.singleOrNull { releaseVersionKey(this, it) == versionKey }
        }
        val next = candidates.singleOrNull() ?: return null
        if (versionKey?.substringAfter(':') == next.name) return next
        // A single remaining APK is not a rename if another saved source shares the selector.
        return next.takeUnless {
            sources.any { other ->
                other.id != entry.id && canonicalAssetSelector(other.assetSelector) == canonicalAssetSelector(entry.assetSelector) &&
                    downloaderRepositoryKey(other.repoUrl) == downloaderRepositoryKey(entry.repoUrl)
            }
        }
    }

    private suspend fun shouldAutoUpdate(
        entry: DownloaderPluginSourceEntry,
        currentState: DownloaderPluginSourceState.State?
    ): SourceUpdateMode {
        if (!entry.autoUpdate) return SourceUpdateMode.SKIP
        if (entry.trustedSignatureHex == null) {
            val damaged = currentState is DownloaderPluginSourceState.State.Missing ||
                currentState is DownloaderPluginSourceState.State.Failed
            return if (entry.pendingRestore != null && damaged) SourceUpdateMode.FORCE else SourceUpdateMode.SKIP
        }
        if (currentState is DownloaderPluginSourceState.State.Missing) return SourceUpdateMode.FORCE
        if (currentState is DownloaderPluginSourceState.State.Failed) return SourceUpdateMode.FORCE
        if (currentState is DownloaderPluginSourceState.State.Untrusted) return SourceUpdateMode.SKIP

        val file = sourceFile(entry)
        if (!file.exists()) return SourceUpdateMode.FORCE

        val packageInfo = runCatching { readArchivePackageInfo(file) }
            .getOrElse {
                Log.e(tag, "Failed to inspect downloader source ${entry.repoUrl} before auto-update", it)
                return SourceUpdateMode.FORCE
            }

        return when (val trust = verifyArchiveTrust(entry, packageInfo)) {
            ArchiveTrust.Trusted -> SourceUpdateMode.CHECK
            is ArchiveTrust.Untrusted, is ArchiveTrust.Mismatch -> SourceUpdateMode.SKIP
            is ArchiveTrust.Unreadable -> {
                Log.e(tag, "Failed to verify downloader source ${entry.repoUrl} before auto-update", trust.throwable)
                SourceUpdateMode.FORCE
            }
        }
    }

    private suspend fun releaseForImport(importRequest: ImportRequest): GitHubRelease = when (importRequest) {
        is ImportRequest.Repository -> if (importRequest.designatedLatest) designatedReleaseFor(importRequest.repoUrl)
            else latestImportReleaseFor(importRequest.repoUrl)
        is ImportRequest.Release -> releaseForTag(importRequest.repoUrl, importRequest.releaseTag)
        is ImportRequest.Asset -> importRequest.releaseTag?.let { releaseForTag(importRequest.repoUrl, it) }
            ?: designatedReleaseFor(importRequest.repoUrl)
    }

    private suspend fun designatedReleaseFor(repoUrl: String) = api.getLatestRepositoryRelease(repoUrl)
        .successOrThrow("latest downloader release for $repoUrl")

    private suspend fun latestImportReleaseFor(repoUrl: String): GitHubRelease {
        return findLatestReleaseFor(repoUrl, prerelease = false)
            ?: findLatestReleaseFor(repoUrl, prerelease = true)
            ?: throw Exception("No releases found for $repoUrl")
    }

    private suspend fun releaseForTag(
        repoUrl: String,
        releaseTag: String,
        beforeRequest: (suspend () -> Unit)? = null
    ): GitHubRelease = api.getRepositoryReleaseByTag(repoUrl, releaseTag, beforeRequest)
        .successOrThrow("downloader release $releaseTag for $repoUrl")

    private suspend fun findLatestReleaseFor(
        repoUrl: String,
        prerelease: Boolean?,
        beforeRequest: (suspend () -> Unit)? = null
    ): GitHubRelease? = api.getRepositoryReleaseHistory(
        repoUrl = repoUrl,
        prerelease = prerelease,
        limit = 1,
        beforeRequest = beforeRequest
    ).successOrThrow("downloader releases for $repoUrl").firstOrNull()

    private suspend fun latestReleaseFor(
        repoUrl: String,
        prerelease: Boolean?,
        beforeRequest: (suspend () -> Unit)? = null
    ): GitHubRelease = findLatestReleaseFor(repoUrl, prerelease, beforeRequest)
        ?: throw Exception("No releases found for $repoUrl")

    private suspend fun downloadAssetToEntry(
        entry: DownloaderPluginSourceEntry,
        asset: GitHubAsset,
        onProgress: ((RuntimeDownloadProgress) -> Unit)? = null,
        checkNetwork: Boolean = false,
        save: suspend () -> Unit
    ) {
        fun report(stage: RuntimeDownloadStage, bytes: Long = 0, total: Long? = null) {
            onProgress?.invoke(RuntimeDownloadProgress(
                catalogId = asset.downloadUrl,
                name = entry.assetSelector.toReadableSourceName().toDownloaderMainName(),
                stage = stage, bytesDownloaded = bytes, totalBytes = total
            ))
        }
        report(RuntimeDownloadStage.PREPARING)
        val directory = managedSourceDirectory(entry.id)
        directory.mkdirs()
        val target = sourceFile(entry)
        val tempFile = directory.resolve("downloader.tmp")
        if (tempFile.exists()) tempFile.delete()
        val progressNotification = downloadProgressNotifier.begin(
            _sourceStates.value[entry.id]?.name?.let {
                app.getString(R.string.downloader_download_title, it.toDownloaderMainName())
            } ?: app.getString(R.string.downloader_download_title, when {
                asset.name.contains("apkcombo", true) -> "APKCombo"
                asset.name.contains("apkmirror", true) -> "APKMirror"
                asset.name.contains("apkpure", true) -> "APKPure"
                asset.name.contains("play-store", true) -> "Play Store"
                else -> entry.assetSelector.toReadableSourceName().toDownloaderMainName()
            })
        )

        runCatching {
            httpService.downloadToFile(
                saveLocation = tempFile,
                builder = { url(asset.downloadUrl) },
                beforeRequest = if (checkNetwork) ::requireRestoreNetwork else null,
                onProgress = { bytes, total ->
                    progressNotification.update(bytes, total)
                    report(RuntimeDownloadStage.DOWNLOADING, bytes, total)
                }
            )
            report(RuntimeDownloadStage.VERIFYING)
            val packageInfo = readArchivePackageInfo(tempFile)
            pm.getArchiveLabel(tempFile, packageInfo)?.let { name ->
                progressNotification.updateTitle(app.getString(R.string.downloader_download_title, name.toDownloaderMainName()))
            }
            if (entry.trustedSignatureHex != null) {
                when (val trust = verifyArchiveTrust(entry, packageInfo)) {
                    ArchiveTrust.Trusted -> Unit
                    is ArchiveTrust.Mismatch -> {
                        throw SecurityException(
                            "Signer mismatch for ${packageInfo.packageName}"
                        )
                    }
                    is ArchiveTrust.Unreadable -> {
                        throw SecurityException(
                            "Failed to read signer for ${packageInfo.packageName}",
                            trust.throwable
                        )
                    }
                    is ArchiveTrust.Untrusted -> {
                        throw SecurityException(
                            "Expected trusted downloader source for ${packageInfo.packageName}"
                        )
                    }
                }
            }
            if (entry.trustedAsHelperApp && !ApkDownloadHelperContract.isHelperArchive(tempFile, packageInfo)) {
                throw SecurityException(
                    "Helper source ${packageInfo.packageName} does not implement the APK download helper contract"
                )
            }
            report(RuntimeDownloadStage.FINISHING)
            ensureManagedSourceIsReadOnly(tempFile)
            reloadMutex.withLock { replaceManagedApk(tempFile, target, save) }
        }.getOrElse { error ->
            if (error is CancellationException) {
                progressNotification.cancel()
            } else {
                progressNotification.fail()
            }
            tempFile.delete()
            throw error
        }

        tempFile.delete()
        progressNotification.complete()
    }

    private sealed interface ImportRequest {
        val repoUrl: String

        data class Repository(
            override val repoUrl: String,
            val designatedLatest: Boolean = false
        ) : ImportRequest

        data class Release(
            override val repoUrl: String,
            val releaseTag: String
        ) : ImportRequest

        data class Asset(
            override val repoUrl: String,
            val assetName: String,
            val releaseTag: String?
        ) : ImportRequest
    }

    private sealed interface ArchiveTrust {
        data object Trusted : ArchiveTrust
        data class Mismatch(val signatureHex: String) : ArchiveTrust
        data class Untrusted(val signatureHex: String) : ArchiveTrust
        data class Unreadable(val throwable: Throwable) : ArchiveTrust
    }

    private fun parseImportUrl(rawUrl: String): ImportRequest {
        val normalizedUrl = extractImportUrl(rawUrl)
        require(normalizedUrl.isNotBlank()) { "Enter a GitHub repository, release, or release asset URL." }

        val uri = try {
            URI(normalizedUrl)
        } catch (_: Exception) {
            throw IllegalArgumentException("Unsupported downloader source URL: $normalizedUrl")
        }
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("Unsupported downloader source URL: $normalizedUrl")
        val parts = uri.rawPath
            .trim('/')
            .split('/')
            .filter(String::isNotBlank)
            .map { segment -> Uri.decode(segment) }

        return when (host) {
            "github.com" -> {
                require(parts.size >= 2) { "Unsupported downloader source URL: $normalizedUrl" }
                val repoUrl = githubRepoUrl(parts[0], parts[1])
                when {
                    parts.getOrNull(2) == "releases" && parts.getOrNull(3) == "download" -> {
                        require(parts.size == 6) { "Expected a release tag and APK filename" }
                        ImportRequest.Asset(
                            repoUrl = repoUrl,
                            assetName = parts.last(),
                            releaseTag = parts[4]
                        )
                    }
                    parts.size == 6 && parts.subList(2, 5) == listOf("releases", "latest", "download") ->
                        ImportRequest.Asset(repoUrl, parts.last(), releaseTag = null)
                    parts.size >= 5 && parts[2] == "releases" && parts[3] == "tag" ->
                        ImportRequest.Release(repoUrl, parts.drop(4).joinToString("/"))
                    else -> {
                        require(parts.size == 2 || parts.drop(2) == listOf("releases") ||
                            parts.drop(2) == listOf("releases", "latest")) { "Unsupported downloader release URL" }
                        ImportRequest.Repository(repoUrl, designatedLatest = parts.drop(2) == listOf("releases", "latest"))
                    }
                }
            }

            "api.github.com" -> {
                require(parts.size >= 3 && parts[0] == "repos") { "Unsupported downloader API URL" }
                val repoUrl = githubRepoUrl(parts[1], parts[2])
                val path = parts.drop(3)
                when {
                    path.size >= 3 && path.take(2) == listOf("releases", "tags") ->
                        ImportRequest.Release(repoUrl, path.drop(2).joinToString("/"))
                    path.isEmpty() || path == listOf("releases") || path == listOf("releases", "latest") ->
                        ImportRequest.Repository(repoUrl, designatedLatest = path == listOf("releases", "latest"))
                    else -> error("Unsupported downloader API release URL")
                }
            }

            else -> throw IllegalArgumentException(
                "Only GitHub repository, release, or release asset URLs are supported."
            )
        }
    }

    private fun extractImportUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return trimmed

        val matched = GITHUB_URL_REGEX.find(trimmed)?.value ?: trimmed
        return matched
            .trim()
            .trim('<', '>', '"', '\'')
            .trimStart('(', '[', '{')
            .trimEnd(')', ']', '}', '.', ',', ';')
    }

    private fun managedSourceDirectory(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid downloader source identity" }
        return managedSourceRoot.resolve(id)
    }

    private fun sourceFile(entry: DownloaderPluginSourceEntry) =
        managedSourceDirectory(entry.id).resolve("downloader.apk")

    private fun ensureManagedSourceIsReadOnly(file: File) {
        if (!file.exists() || !file.canWrite()) return

        check(file.setReadOnly() || !file.canWrite()) {
            "Managed downloader source ${file.name} must be read-only before loading."
        }
    }

    private fun createArchiveContext(packageInfo: PackageInfo): Context {
        val applicationInfo = packageInfo.applicationInfo
            ?: throw IllegalStateException("Missing ApplicationInfo for ${packageInfo.packageName}")
        val resources = createArchiveResources(applicationInfo)
        val classLoader = PathClassLoader(applicationInfo.sourceDir, app.classLoader)
        return ArchivePluginContext(
            base = app,
            applicationInfo = applicationInfo,
            resources = resources,
            classLoader = classLoader
        )
    }

    private fun createArchiveResources(applicationInfo: ApplicationInfo): Resources {
        val sourcePath = applicationInfo.publicSourceDir ?: applicationInfo.sourceDir
        require(!sourcePath.isNullOrBlank()) {
            "Missing source path for ${applicationInfo.packageName}"
        }

        val assetManager = AssetManager::class.java
            .getDeclaredConstructor()
            .newInstance()
        val cookie = addAssetPath.invoke(assetManager, sourcePath) as? Int ?: 0
        check(cookie != 0) {
            "Failed to load downloader resources from $sourcePath"
        }

        return Resources(
            assetManager,
            app.resources.displayMetrics,
            app.resources.configuration
        )
    }

    private fun resolveClassNames(
        packageInfo: PackageInfo,
        pluginContext: Context
    ): List<String> {
        val names = linkedSetOf<String>()
        val metaData = packageInfo.applicationInfo?.metaData

        fun addClassName(value: String?) {
            val normalized = value?.trim().orEmpty()
            if (normalized.isNotEmpty()) names += normalized
        }

        fun addClassArray(resourceId: Int) {
            if (resourceId == 0) return
            runCatching { pluginContext.resources.getStringArray(resourceId) }
                .getOrNull()
                ?.forEach(::addClassName)
        }

        addClassName(metaData?.getString(LEGACY_METADATA_PLUGIN_CLASS))
        addClassName(metaData?.getString(MODERN_METADATA_PLUGIN_CLASS))
        addClassName(metaData?.getString(REVANCED_LEGACY_METADATA_PLUGIN_CLASS))
        addClassName(metaData?.getString(REVANCED_MODERN_METADATA_PLUGIN_CLASS))

        addClassArray(metaData?.getInt(LEGACY_METADATA_CLASSES_ARRAY, 0) ?: 0)
        addClassArray(metaData?.getInt(MODERN_METADATA_CLASSES_ARRAY, 0) ?: 0)
        addClassArray(metaData?.getInt(REVANCED_LEGACY_METADATA_CLASSES_ARRAY, 0) ?: 0)
        addClassArray(metaData?.getInt(REVANCED_MODERN_METADATA_CLASSES_ARRAY, 0) ?: 0)

        addClassArray(findStringArrayResource(pluginContext, LEGACY_CLASSES_RESOURCE_NAME))
        addClassArray(findStringArrayResource(pluginContext, MODERN_CLASSES_RESOURCE_NAME))
        addClassArray(findStringArrayResource(pluginContext, REVANCED_LEGACY_CLASSES_RESOURCE_NAME))
        addClassArray(findStringArrayResource(pluginContext, REVANCED_MODERN_CLASSES_RESOURCE_NAME))

        if (names.isEmpty()) {
            throw Exception(
                "Missing downloader class metadata. Expected one of " +
                    "$LEGACY_METADATA_PLUGIN_CLASS, $MODERN_METADATA_PLUGIN_CLASS, " +
                    "$REVANCED_LEGACY_METADATA_PLUGIN_CLASS, $REVANCED_MODERN_METADATA_PLUGIN_CLASS, " +
                    "$LEGACY_CLASSES_RESOURCE_NAME, $MODERN_CLASSES_RESOURCE_NAME, " +
                    "$REVANCED_LEGACY_CLASSES_RESOURCE_NAME, or $REVANCED_MODERN_CLASSES_RESOURCE_NAME"
            )
        }

        return names.toList()
    }

    private fun findStringArrayResource(context: Context, resourceName: String): Int =
        runCatching {
            @Suppress("DiscouragedApi")
            context.resources.getIdentifier(resourceName, "array", context.packageName)
        }.getOrDefault(0)

    private fun isSupportedDownloaderAsset(asset: GitHubAsset): Boolean =
        asset.name.endsWith(".apk", ignoreCase = true)

    private fun releaseVersionKey(release: GitHubRelease, asset: GitHubAsset) =
        "${release.tagName}:${asset.name}"

    private fun normalizeAssetSelector(assetName: String): String {
        val baseName = assetName.substringBeforeLast('.', assetName)
        val match = VERSION_SUFFIX_REGEX.matchEntire(baseName)
        return (match?.groupValues?.getOrNull(1) ?: baseName).lowercase()
    }

    private fun canonicalAssetSelector(selector: String): String =
        selector
            .lowercase()
            .removePrefix("revanced-manager-")

    private fun String.toReadableSourceName(): String =
        split(Regex("[-_]+"))
            .filter(String::isNotBlank)
            .joinToString(" ") { part ->
                part.replaceFirstChar { ch -> ch.uppercase() }
            }

    private enum class SourceUpdateMode {
        SKIP,
        CHECK,
        FORCE
    }

    private fun githubRepoUrl(owner: String, repo: String) = "https://github.com/$owner/$repo"

    private companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val PACKAGE_ACTIONS = setOf(
            Intent.ACTION_PACKAGE_ADDED,
            Intent.ACTION_PACKAGE_REPLACED,
            Intent.ACTION_PACKAGE_REMOVED
        )
        const val LEGACY_PLUGIN_FEATURE = "app.universal.patch.manager.plugin.downloader"
        const val MODERN_PLUGIN_FEATURE = "app.universal.patch.manager.downloader"
        const val REVANCED_LEGACY_PLUGIN_FEATURE = "app.revanced.manager.plugin.downloader"
        const val REVANCED_MODERN_PLUGIN_FEATURE = "app.revanced.manager.downloader"
        private val DOWNLOADER_PLUGIN_FEATURES = setOf(
            LEGACY_PLUGIN_FEATURE,
            MODERN_PLUGIN_FEATURE,
            REVANCED_LEGACY_PLUGIN_FEATURE,
            REVANCED_MODERN_PLUGIN_FEATURE
        )

        const val LEGACY_METADATA_PLUGIN_CLASS = "app.universal.patch.manager.plugin.downloader.class"
        const val MODERN_METADATA_PLUGIN_CLASS = "app.universal.patch.manager.downloader.class"
        const val REVANCED_LEGACY_METADATA_PLUGIN_CLASS = "app.revanced.manager.plugin.downloader.class"
        const val REVANCED_MODERN_METADATA_PLUGIN_CLASS = "app.revanced.manager.downloader.class"
        const val LEGACY_METADATA_CLASSES_ARRAY = "app.universal.patch.manager.plugin.downloader.classes"
        const val MODERN_METADATA_CLASSES_ARRAY = "app.universal.patch.manager.downloader.classes"
        const val REVANCED_LEGACY_METADATA_CLASSES_ARRAY = "app.revanced.manager.plugin.downloader.classes"
        const val REVANCED_MODERN_METADATA_CLASSES_ARRAY = "app.revanced.manager.downloader.classes"
        const val LEGACY_CLASSES_RESOURCE_NAME = "app.universal.patch.manager.plugin.downloader.classes"
        const val MODERN_CLASSES_RESOURCE_NAME = "app.universal.patch.manager.downloader.classes"
        const val REVANCED_LEGACY_CLASSES_RESOURCE_NAME = "app.revanced.manager.plugin.downloader.classes"
        const val REVANCED_MODERN_CLASSES_RESOURCE_NAME = "app.revanced.manager.downloader.classes"

        val VERSION_SUFFIX_REGEX = Regex(
            pattern = "^(.*?)-v?\\d+(?:\\.\\d+)+(?:[-._][A-Za-z0-9]+)*$",
            option = RegexOption.IGNORE_CASE
        )

        val GITHUB_URL_REGEX = Regex(
            pattern = "https?://(?:github\\.com|api\\.github\\.com)\\S+",
            option = RegexOption.IGNORE_CASE
        )

        val addAssetPath: Method by lazy {
            AssetManager::class.java.getMethod("addAssetPath", String::class.java)
        }

        const val PUBLIC_STATIC = Modifier.PUBLIC or Modifier.STATIC
        val Int.isPublicStatic get() = (this and PUBLIC_STATIC) == PUBLIC_STATIC

        val Class<*>.isDownloaderBuilder get() =
            DownloaderBuilder::class.java.isAssignableFrom(this) ||
                RevancedLegacyDownloaderBuilder::class.java.isAssignableFrom(this) ||
                RevancedModernDownloaderBuilder::class.java.isAssignableFrom(this) ||
                ModernDownloaderBuilder::class.java.isAssignableFrom(this)

        @Suppress("UNCHECKED_CAST")
        fun Class<*>.getDownloaderBuilder(): Any =
            declaredMethods
                .firstOrNull {
                    it.modifiers.isPublicStatic &&
                        it.returnType.isDownloaderBuilder &&
                        it.parameterTypes.isEmpty()
                }
                ?.invoke(null)
                ?: throw Exception("Could not find a valid downloader implementation in class $canonicalName")

        fun Any.buildDownloader(scopeImpl: Any, context: Context): Any {
            val buildMethod = this::class.java.methods.firstOrNull {
                it.name == "build" && it.parameterTypes.size == 2
            } ?: throw Exception("Could not find build(scope, context) on ${this::class.java.canonicalName}")
            return buildMethod.invoke(this, scopeImpl, context)
                ?: throw Exception("Downloader build returned null for ${this::class.java.canonicalName}")
        }

        @Suppress("UNCHECKED_CAST")
        fun Any.resolveGet() =
            this::class.java.methods
                .firstOrNull { it.name == "getGet" && it.parameterCount == 0 }
                ?.invoke(this) as? (suspend LegacyGetScope.(String, String?) -> Pair<Parcelable, String?>?)
                ?: throw Exception("Downloader ${this::class.java.canonicalName} has no valid get function")

        @Suppress("UNCHECKED_CAST")
        fun Any.resolveDownload() =
            this::class.java.methods
                .firstOrNull { it.name == "getDownload" && it.parameterCount == 0 }
                ?.invoke(this) as? (suspend LegacyOutputDownloadScope.(Parcelable, OutputStream) -> Unit)
                ?: throw Exception("Downloader ${this::class.java.canonicalName} has no valid download function")

        fun Any.resolveName(context: Context, fallback: String): String {
            val resId = this::class.java.methods
                .firstOrNull { it.name == "getName" && it.parameterCount == 0 }
                ?.invoke(this) as? Int
            if (resId == null || resId == 0) return fallback

            return runCatching { context.getString(resId) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: fallback
        }
    }
}

private class ArchivePluginContext(
    base: Context,
    private val applicationInfo: ApplicationInfo,
    private val resources: Resources,
    private val classLoader: ClassLoader
) : ContextWrapper(base) {
    override fun getApplicationInfo(): ApplicationInfo = applicationInfo

    override fun getPackageName(): String = applicationInfo.packageName

    override fun getResources(): Resources = resources

    override fun getAssets(): AssetManager = resources.assets

    override fun getClassLoader(): ClassLoader = classLoader
}
