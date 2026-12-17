package app.universal.patch.manager.domain.batch

import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.domain.installer.packageInfoIsCompleteSingleApk
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.repository.DownloadedAppRepository
import app.universal.patch.manager.domain.repository.DownloaderPluginRepository
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.patcher.patch.CompatiblePackage
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.suggestedMorpheVersions
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.plugin.downloader.GetScope
import app.universal.patch.manager.plugin.downloader.PluginHostApi
import app.universal.patch.manager.plugin.downloader.UserInteractionException
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.util.PM
import com.android.apksig.ApkVerifier
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

// Only the initial package plan calls this. Manual queues, attachments and retries own their inputs.
internal suspend fun List<BatchPatchItem>.fillMissingBatchApks(
    enabled: Boolean,
    resolve: suspend (BatchPatchItem) -> BatchPatchItem?,
): List<BatchPatchItem> {
    if (!enabled) return this
    return map { item ->
        if (item.state != BatchItemState.NEEDS_APK || item.input != null || item.batchDownloadFailed ||
            item.forceVersionMismatch || item.preserveOnAttach || item.followsPickerDefaults
        ) return@map item
        coroutineContext.ensureActive()
        val resolved = try {
            resolve(item)
        } catch (_: TimeoutCancellationException) {
            // A plugin can time out independently of the batch.
            coroutineContext.ensureActive()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        (resolved ?: item).copy(batchDownloadHandled = true)
    }
}

internal suspend fun stageBatchDownload(stage: suspend () -> Boolean): Boolean = try {
    withTimeoutOrNull(120_000L) { stage() } == true
} catch (_: CancellationException) {
    // A plugin can cancel its own lookup or stream without cancelling the queue.
    coroutineContext.ensureActive()
    false
}

private fun CompatiblePackage.matches(name: String, version: String, code: Long?): Boolean =
    packageName == name && version in versions.orEmpty() && !certificateSha256.isNullOrEmpty() &&
        (code == null || versionCodes?.get(version)?.contains(code) != false)

internal fun Collection<CompatiblePackage>.acceptsBatchApk(
    packageName: String, version: String, code: Long, signer: String?,
): Boolean {
    if (signer == null) return false
    val matching = filter { it.matches(packageName, version, code) }
    return matching.isNotEmpty() && matching.all { signer in it.certificateSha256.orEmpty() }
}

internal fun verifiedBatchSigner(file: File, sdk: Int): String? {
    val result = ApkVerifier.Builder(file).setMinCheckedPlatformVersion(sdk)
        .setMaxCheckedPlatformVersion(sdk).build().verify()
    if (!result.isVerified) return null
    val signer = result.signerCertificates.singleOrNull() ?: return null
    return MessageDigest.getInstance("SHA-256").digest(signer.encoded).joinToString("") { "%02x".format(it) }
}

private fun Collection<PatchBundleInfo>.targets() = flatMap { bundle ->
    bundle.patches.flatMap { it.compatiblePackages.orEmpty() }
}

/** Owned by one coordinator. Never persist a plugin response or replace an existing saved download. */
@OptIn(PluginHostApi::class)
class BatchApkDownloader(
    private val app: Application,
    private val plugins: DownloaderPluginRepository,
    private val downloads: DownloadedAppRepository,
    private val bundles: PatchBundleRepository,
    private val prefs: PreferencesManager,
    private val fs: Filesystem,
    private val pm: PM,
) {
    private val inputs = mutableSetOf<File>()

    internal fun clear() {
        inputs.forEach { it.delete() }
        inputs.clear()
    }

    internal suspend fun fetch(item: BatchPatchItem, resolve: suspend (File) -> BatchPatchItem): BatchPatchItem? =
        withContext(Dispatchers.IO) {
            if (!prefs.downloadMissingBatchApks.get()) return@withContext null
            val name = item.packageName
            val sources = bundles.enabledBundlesInfoFlow.first().values
            val version = item.version?.takeIf(String::isNotBlank)
                ?: suggestedMorpheVersions(sources.flatMap { it.patches }, name)[name]
                ?: return@withContext null
            val targets = sources.targets().filter { it.matches(name, version, item.versionCode) }
            if (targets.isEmpty()) return@withContext null

            // Opening the first activity clears uiTempDir, even during a scheduled batch.
            val file = File.createTempFile("batch_download_", ".apk", fs.tempDir)
            try {
                if (!stageBatchDownload { stage(name, version, file) }) return@withContext null
                // A representative split only proves the identity of that split, not the archive.
                if (SplitApkPreparer.isSplitArchive(file)) return@withContext null
                val info = pm.getPackageInfo(file) ?: return@withContext null
                val code = PackageInfoCompat.getLongVersionCode(info)
                if (info.packageName != name || info.versionName != version || !packageInfoIsCompleteSingleApk(info) ||
                    (item.versionCode != null && item.versionCode != code)) return@withContext null
                val signer = verifiedBatchSigner(file, Build.VERSION.SDK_INT)
                if (!targets.acceptsBatchApk(name, version, code, signer)) return@withContext null
                val resolved = resolve(file)
                val local = resolved.input as? SelectedApp.Local ?: return@withContext null
                if (local.file != file || local.packageName != name || local.version != version || local.versionCode != code ||
                    resolved.sourceEntryKey != item.sourceEntryKey ||
                    (!resolved.state.isRunnable && !resolved.canReviewBatchDownload)) return@withContext null
                // Recheck the enabled sources and the actual build, even if manual compatibility checks are off.
                val scoped = bundles.scopedBundleInfoFlow(name, version, code, local).first()
                if (!scoped.targets().acceptsBatchApk(name, version, code, signer)) return@withContext null
                val compatible = scoped.associate { it.uid to it.patchSequence(false).map { patch -> patch.name }.toSet() }
                if (resolved.selection.any { (uid, names) -> !compatible[uid].orEmpty().containsAll(names) }) {
                    return@withContext null
                }
                if (!prefs.downloadMissingBatchApks.get()) return@withContext null
                coroutineContext.ensureActive()
                inputs.add(file)
                resolved
            } finally {
                if (file !in inputs) file.delete()
            }
        }

    private suspend fun stage(name: String, version: String, target: File): Boolean = CacheCleanupGuard.withCacheInUse {
        val cached = downloads.get(name, version)
        if (cached != null) {
            downloads.getApkFileForApp(cached).copyTo(target, overwrite = true)
            return@withCacheInUse true
        }
        if (!plugins.hasLoadedInitialState.value) plugins.reload()
        for (plugin in plugins.loadedPluginsFlow.first()) {
            suspend fun stillAllowed() = prefs.downloadMissingBatchApks.get() && plugin in plugins.loadedPluginsFlow.first()
            if (!stillAllowed()) continue
            val scope = object : GetScope {
                override val hostPackageName = app.packageName
                override val pluginPackageName = plugin.packageName
                override suspend fun requestStartActivity(intent: Intent): Intent? =
                    throw UserInteractionException.RequestDenied()
            }
            val (data, reported) = try {
                plugin.get(scope, name, version) ?: continue
            } catch (_: UserInteractionException.RequestDenied) {
                continue
            }
            if (!reported.isNullOrBlank() && reported != version) continue
            if (!stillAllowed()) continue
            val result = downloads.download(plugin, data, name, version, appCompatibilityCheck = true,
                patchesCompatibilityCheck = true, onDownload = {}, persistDownload = false)
            try {
                if (result.needsSplit || !stillAllowed()) return@withCacheInUse false
                result.file.copyTo(target, overwrite = true)
                return@withCacheInUse true
            } finally {
                result.cleanup?.invoke()
            }
        }
        false
    }
}
