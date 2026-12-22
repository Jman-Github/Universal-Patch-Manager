/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.universal.patch.manager.ui.viewmodel

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.result.ActivityResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.universal.patch.manager.BuildConfig
import app.universal.patch.manager.R
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.room.apps.downloaded.DownloadedApp
import app.universal.patch.manager.domain.batch.BatchActivityRequest
import app.universal.patch.manager.domain.batch.BatchFallbackInstallRequest
import app.universal.patch.manager.domain.batch.BatchInstallPolicy
import app.universal.patch.manager.domain.batch.BatchPatchCoordinator
import app.universal.patch.manager.domain.batch.BatchPatchItem
import app.universal.patch.manager.domain.batch.BatchPatchReview
import app.universal.patch.manager.domain.batch.BatchPlanRequestKey
import app.universal.patch.manager.domain.batch.BatchRootDowngradeRequest
import app.universal.patch.manager.domain.batch.BatchPhase
import app.universal.patch.manager.domain.batch.BatchQueueOrigin
import app.universal.patch.manager.domain.batch.ManualBatchPatchEntry
import app.universal.patch.manager.domain.batch.ManualBatchPatchQueue
import app.universal.patch.manager.domain.batch.PendingRequestRegistry
import app.universal.patch.manager.domain.batch.batchPlanRequestKey
import app.universal.patch.manager.domain.batch.blocksBatchReplacement
import app.universal.patch.manager.domain.batch.canOpenBatchPlan
import app.universal.patch.manager.domain.batch.isUserBatchSelectionAllowed
import app.universal.patch.manager.domain.batch.matchesRequest
import app.universal.patch.manager.domain.batch.matchesBatchPlanRequest
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.installer.copyInstallPayloadTo
import app.universal.patch.manager.domain.repository.DownloadedAppRepository
import app.universal.patch.manager.domain.repository.DownloaderPluginRepository
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.network.downloader.LoadedDownloaderPlugin
import app.universal.patch.manager.network.downloader.ParceledDownloaderData
import app.universal.patch.manager.patcher.logger.isVerbosePatcherExportLog
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.patcher.split.SplitArchiveDisplayResolver
import app.universal.patch.manager.plugin.downloader.DownloadUrl
import app.universal.patch.manager.plugin.downloader.GetScope
import app.universal.patch.manager.plugin.downloader.PluginHostApi
import app.universal.patch.manager.plugin.downloader.Package as DownloaderPackage
import app.universal.patch.manager.plugin.downloader.UserInteractionException
import app.universal.patch.manager.ui.BatchActivityProxyActivity
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.util.APK_FILE_EXTENSIONS
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.PatchSelection
import app.universal.patch.manager.util.simpleMessage
import app.universal.patch.manager.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

internal data class BatchDownloaderMetadata(
    val versionName: String?,
    val versionCode: Long?
)

internal fun handleBatchPlanRequestResult(
    accepted: Boolean,
    onRejected: () -> Unit
): Boolean {
    if (!accepted) onRejected()
    return accepted
}

internal fun isCurrentBatchPluginAction(
    currentToken: Any?,
    completedToken: Any
): Boolean = currentToken === completedToken

private data class ActiveBatchPluginAction(
    val plugin: LoadedDownloaderPlugin,
    val token: Any,
    val job: Job
)

internal fun resolveBatchDownloaderMetadata(
    packageVersion: String?,
    downloadUrl: String?,
    reportedVersion: String?,
    requestedVersion: String?
): BatchDownloaderMetadata {
    val explicitVersions = listOfNotNull(
        packageVersion,
        reportedVersion,
        requestedVersion
    ).map(String::trim).filter(String::isNotBlank)
    val versionName = explicitVersions.firstNotNullOfOrNull(::extractBatchDisplayVersion)
        ?: explicitVersions.firstNotNullOfOrNull { raw ->
            raw.removePrefix("v").takeIf { normalized ->
                normalized.firstOrNull()?.isDigit() == true &&
                    !looksLikeBatchVersionCode(normalized)
            }
        }
        ?: downloadUrl?.let(::extractBatchDisplayVersion)
    val versionCode = (explicitVersions + listOfNotNull(downloadUrl))
        .firstNotNullOfOrNull(::extractBatchVersionCode)
    return BatchDownloaderMetadata(versionName, versionCode)
}

private fun extractBatchDisplayVersion(raw: String): String? {
    val decoded = decodeBatchDownloaderText(raw).substringBefore('?').substringBefore('#')
    val exact = decoded.trim().removePrefix("v")
    if (
        exact.firstOrNull()?.isDigit() == true &&
        exact.any { it == '.' } &&
        !looksLikeBatchVersionCode(exact)
    ) return exact

    val pattern = Regex(
        """\d+(?:[._-]\d+){1,5}(?:[._-](?:release|beta|alpha|rc|build)[A-Za-z0-9.]*)?""",
        RegexOption.IGNORE_CASE
    )
    return pattern.findAll(decoded)
        .map { match ->
            match.value
                .trim('.', '-', '_')
                .replace('_', '.')
                .replace(Regex("(?<=\\d)-(\\d)")) { ".${it.groupValues[1]}" }
        }
        .filterNot(::looksLikeBatchVersionCode)
        .maxByOrNull(String::length)
}

private fun extractBatchVersionCode(raw: String): Long? {
    val trimmed = raw.trim()
    trimmed.toLongOrNull()?.takeIf { it > BATCH_VERSION_CODE_THRESHOLD }?.let { return it }
    return Regex(
        """(?i)(?:version[_-]?code|vc)[^0-9]{0,4}(\d{4,})"""
    ).find(decodeBatchDownloaderText(raw))?.groupValues?.getOrNull(1)?.toLongOrNull()
}

private fun looksLikeBatchVersionCode(value: String): Boolean {
    val normalized = value.trim()
    val numericOnly = normalized.all { it.isDigit() || it == '.' }
    val first = normalized.split('.', '-', '_').firstOrNull().orEmpty()
    val firstNumber = first.toLongOrNull() ?: return false
    return numericOnly &&
        firstNumber > BATCH_VERSION_CODE_THRESHOLD &&
        normalized.count { it == '.' } <= 1
}

private fun decodeBatchDownloaderText(raw: String): String = runCatching {
    URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
}.getOrDefault(raw)

private const val BATCH_VERSION_CODE_THRESHOLD = 200_000L

// Code adapted from Morphe, see third-party/NOTICE for more information
// https://github.com/MorpheApp/morphe-manager/pull/795
@OptIn(PluginHostApi::class)
class BatchPatcherViewModel(
    private val app: Application,
    private val fs: Filesystem,
    private val pm: PM,
    private val coordinator: BatchPatchCoordinator,
    private val manualQueue: ManualBatchPatchQueue,
    pluginsRepository: DownloaderPluginRepository,
    private val downloadedAppRepository: DownloadedAppRepository
) : ViewModel() {
    internal val architectureCheck = ApkArchitectureCheck(app.cacheDir)
    val state = coordinator.state
    val plugins = pluginsRepository.loadedPluginsFlow
    val downloadedApps = downloadedAppRepository.getAll()
    /** Key of the queue item an APK is being attached to. */
    var attachTarget: String? by mutableStateOf(null)
        private set

    private var editingReview: BatchPatchReview? = null
    var editingItemKey: String? = null
        set(value) {
            field = value
            editingReview = state.value?.items?.firstOrNull { it.key == value }?.patchReview
        }
    private var pluginAction: ActiveBatchPluginAction? by mutableStateOf(null)
    private var pluginActivityRequestId: String? = null
    val activePluginAction get() = pluginAction?.plugin?.id
    private val pendingActivityRequests = PendingRequestRegistry<ActivityResult>()
    internal var rootDowngradeRequest: BatchRootDowngradeRequest? by mutableStateOf(null)
        private set
    internal var fallbackInstallRequest: BatchFallbackInstallRequest? by mutableStateOf(null)
        private set
    private val launchActivityChannel = Channel<Intent>()
    val launchActivityFlow = launchActivityChannel.receiveAsFlow()
    private val storageSelectionChannel = Channel<Unit>(Channel.CONFLATED)
    val requestStorageSelection = storageSelectionChannel.receiveAsFlow()
    private var initialized = false
    private var manualPlan = false
    private val manualInputOwner = Any()
    private var manualReviewRevision: Long? = null
    private val ownsManualQueue get() = manualPlan && state.value?.queueOrigin == BatchQueueOrigin.LIVE_MANUAL
    internal val staleManualReview: Boolean
        get() {
            val current = state.value ?: return false
            return current.queueOrigin == BatchQueueOrigin.LIVE_MANUAL &&
                (current.phase == BatchPhase.PLANNING || current.phase == BatchPhase.PREFLIGHT) &&
                manualQueue.withCurrentReview(manualReviewRevision) { true } != true
        }
    private var activeRequestKey: BatchPlanRequestKey? = null
    // Root Mount can still need the approved input after patching. Release it with the result.
    private val ownedWorkspacePaths = mutableSetOf<String>()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        viewModelScope.launch {
            coordinator.activityRequests.collect(::registerActivityRequest)
        }
        viewModelScope.launch {
            coordinator.rootDowngradeRequests.collect { request ->
                rootDowngradeRequest?.completion?.complete(false)
                rootDowngradeRequest = request
                request.completion.invokeOnCompletion {
                    viewModelScope.launch {
                        if (rootDowngradeRequest === request) {
                            rootDowngradeRequest = null
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            coordinator.fallbackInstallRequests.collect { request ->
                fallbackInstallRequest?.completion?.complete(false)
                fallbackInstallRequest = request
                request.completion.invokeOnCompletion {
                    viewModelScope.launch {
                        if (fallbackInstallRequest === request) {
                            fallbackInstallRequest = null
                        }
                    }
                }
            }
        }
    }

    private suspend fun registerActivityRequest(request: BatchActivityRequest) {
        if (!pendingActivityRequests.register(request.requestId, request.completion)) {
            request.completion.completeExceptionally(
                IllegalStateException("Duplicate activity request")
            )
            return
        }
        request.completion.invokeOnCompletion {
            pendingActivityRequests.remove(request.requestId, request.completion)
        }
        val callerWillFinalize = request.callerWillFinalize
        val callerRegistered = callerWillFinalize != null &&
            BatchActivityProxyActivity.registerCaller(
                request.requestId,
                callerWillFinalize
            )
        if (request.rootRecoveryRequestId != null && !callerRegistered) {
            callerWillFinalize?.complete(false)
            pendingActivityRequests.fail(
                request.requestId,
                IllegalStateException("Duplicate batch activity caller")
            )
            return
        }
        try {
            launchActivityChannel.send(
                BatchActivityProxyActivity.createIntent(
                    app,
                    request.requestId,
                    request.intent,
                    request.rootRecoveryRequestId
                )
            )
        } catch (error: Throwable) {
            if (callerRegistered) {
                BatchActivityProxyActivity.failCaller(request.requestId, error)
            }
            pendingActivityRequests.fail(request.requestId, error)
            return
        }
        if (callerRegistered) {
            viewModelScope.launch {
                try {
                    val result = BatchActivityProxyActivity.awaitCallerResult(request.requestId)
                    if (!pendingActivityRequests.complete(request.requestId, result)) {
                        callerWillFinalize.complete(false)
                    }
                } catch (error: CancellationException) {
                    callerWillFinalize.complete(false)
                    throw error
                } catch (error: Throwable) {
                    callerWillFinalize.complete(false)
                    pendingActivityRequests.fail(request.requestId, error)
                }
            }
        }
    }

    private suspend fun requestActivityResult(intent: Intent): ActivityResult {
        val requestId = UUID.randomUUID().toString()
        val cancelledResult = ActivityResult(Activity.RESULT_CANCELED, null)
        val request = BatchActivityRequest(
            requestId = requestId,
            intent = intent,
            completion = CompletableDeferred()
        )
        pluginActivityRequestId = requestId
        return try {
            withTimeout(ACTIVITY_REQUEST_TIMEOUT_MS) {
                registerActivityRequest(request)
                request.completion.await()
            }
        } catch (_: TimeoutCancellationException) {
            pendingActivityRequests.cancel(requestId, cancelledResult)
            cancelledResult
        } finally {
            if (pluginActivityRequestId == requestId) pluginActivityRequestId = null
            pendingActivityRequests.remove(requestId, request.completion)
        }
    }

    fun canOpenPlan(
        packageNames: List<String>,
        manualQueue: Boolean = false,
        scheduled: Boolean = false,
        showExistingResult: Boolean = false,
        requestId: String? = null
    ): Boolean {
        val requestedKey = batchPlanRequestKey(
            packageNames = packageNames,
            manualQueue = manualQueue,
            showExistingResult = showExistingResult,
            scheduled = scheduled,
            requestId = requestId
        )
        val current = state.value
        val canOpen = if (manualQueue && staleManualReview) {
            prepareStaleManualReview(allowResultOnly = true)
        } else current?.items?.none { it.saving } != false && canOpenBatchPlan(
            current = current,
            currentRequestKey = activeRequestKey,
            requestedKey = requestedKey
        )
        if (!canOpen) {
            app.toast(app.getString(R.string.patcher_already_running))
        }
        return canOpen
    }

    fun requestIdForPlan(
        packageNames: List<String>,
        manualQueue: Boolean = false,
        scheduled: Boolean = false,
        showExistingResult: Boolean = false
    ): String {
        val requestedKey = batchPlanRequestKey(
            packageNames = packageNames,
            manualQueue = manualQueue,
            showExistingResult = showExistingResult,
            scheduled = scheduled
        )
        val current = state.value
        return activeRequestKey
            ?.takeIf {
                current?.phase?.blocksBatchReplacement == true && !staleManualReview &&
                    it.matchesBatchPlanRequest(requestedKey)
            }
            ?.requestId
            ?: UUID.randomUUID().toString()
    }

    fun ensurePlan(
        packageNames: List<String>,
        startImmediately: Boolean = false,
        scheduled: Boolean = false,
        showExistingResult: Boolean = false,
        requestId: String? = null
    ) {
        val packages = packageNames.distinct()
        val requestKey = batchPlanRequestKey(
            packageNames = packages,
            showExistingResult = showExistingResult,
            scheduled = scheduled,
            requestId = requestId
        )
        if (state.value?.items?.any { it.saving } == true) return
        if (
            initialized &&
            activeRequestKey == requestKey &&
            state.value != null
        ) {
            if (startImmediately && state.value?.phase == BatchPhase.PREFLIGHT) {
                start()
            }
            return
        }

        val existingState = state.value
        if (existingState != null && existingState.matchesRequest(requestKey) &&
            (requestId != null && existingState.requestId == requestId ||
                // A result notification has a fresh navigation UUID. Do not clear matching live user outputs.
                showExistingResult && !existingState.scheduled && !existingState.restored)
        ) {
            initialized = true
            manualPlan = false
            activeRequestKey = requestKey
            if (startImmediately && existingState.phase == BatchPhase.PREFLIGHT) {
                start()
            }
            return
        }

        if (existingState?.phase?.blocksBatchReplacement == true) return
        val reuseResult = !initialized && showExistingResult && existingState?.matchesRequest(requestKey) == true
        if (!reuseResult && (initialized || existingState != null) && !clearPlan()) return
        initialized = true
        manualPlan = false
        activeRequestKey = requestKey

        if (
            !scheduled &&
            !showExistingResult &&
            !isUserBatchSelectionAllowed(packages.size)
        ) {
            coordinator.showUnavailableResult(
                packages,
                app.getString(R.string.batch_patch_minimum_apps)
            )
            return
        }
        val current = state.value
        if (showExistingResult) {
            if (current?.matchesRequest(requestKey) == true) return
            if (!coordinator.restoreLastResult(requestKey)) {
                coordinator.showUnavailableResult(
                    packages,
                    app.getString(R.string.batch_patch_result_unavailable)
                )
            }
            return
        }

        if (packages.isEmpty()) return
        if (requestId != null && coordinator.restoreLastResult(requestKey)) return

        val accepted = handleBatchPlanRequestResult(
            coordinator.plan(
                packageNames = packages,
                scheduled = scheduled,
                requestId = requestId
            )
        ) {
            resetPlanState()
            app.toast(app.getString(R.string.patcher_already_running))
        }
        if (!accepted) return
        if (startImmediately) {
            viewModelScope.launch {
                val planned = state.first {
                    it != null && it.phase != BatchPhase.PLANNING
                }
                if (planned?.phase == BatchPhase.PREFLIGHT) start()
            }
        }
    }

    fun ensureManualPlan(
        packageNames: List<String>,
        startImmediately: Boolean = false,
        requestId: String? = null
    ) {
        // An earlier route cannot authorize starting a replacement queue.
        if (staleManualReview && (startImmediately || !prepareStaleManualReview(allowResultOnly = false))) return
        val (revision, entries) = manualQueue.reviewSnapshot()
        val entryPackages = entries.map { it.input.packageName }.distinct()
        // A restored navigation entry denotes its original queue, not whichever queue is live now.
        val packages = packageNames.ifEmpty { entryPackages }.distinct()
        val requestKey = batchPlanRequestKey(
            packageNames = packages,
            manualQueue = true,
            requestId = requestId
        )
        if (state.value?.items?.any { it.saving } == true) return
        if (
            initialized &&
            activeRequestKey == requestKey &&
            state.value != null
        ) {
            if (startImmediately && state.value?.phase == BatchPhase.PREFLIGHT) {
                start()
            }
            return
        }

        val existingState = state.value
        if (
            requestId != null &&
            existingState?.requestId == requestId && existingState.matchesRequest(requestKey)
        ) {
            initialized = true
            manualPlan = true
            activeRequestKey = requestKey
            if (startImmediately && existingState.phase == BatchPhase.PREFLIGHT) {
                start()
            }
            return
        }

        if (existingState?.phase?.blocksBatchReplacement == true) return
        if ((initialized || existingState != null) && !clearPlan()) return
        initialized = true
        manualPlan = true
        activeRequestKey = requestKey

        if (requestId != null && coordinator.restoreLastResult(requestKey)) return
        if (entries.isNotEmpty() && packages.toSet() != entryPackages.toSet()) {
            coordinator.showUnavailableResult(packages, app.getString(R.string.batch_patch_result_unavailable))
            return
        }
        if (!isUserBatchSelectionAllowed(entries.size)) {
            coordinator.showUnavailableResult(
                packages,
                app.getString(R.string.batch_patch_minimum_apps)
            )
            return
        }
        manualReviewRevision = revision
        val accepted = handleBatchPlanRequestResult(
            coordinator.planManual(entries, requestId = requestId)
        ) {
            resetPlanState()
            app.toast(app.getString(R.string.patcher_already_running))
        }
        if (!accepted) return
        if (startImmediately) {
            viewModelScope.launch {
                val planned = state.first {
                    it != null && it.phase != BatchPhase.PLANNING
                }
                if (planned?.phase == BatchPhase.PREFLIGHT && manualReviewRevision == revision &&
                    activeRequestKey == requestKey
                ) start()
            }
        }
    }

    private fun prepareStaleManualReview(allowResultOnly: Boolean): Boolean {
        val current = state.value ?: return false
        if (current.phase != BatchPhase.PREFLIGHT || current.items.any { it.saving } || pluginAction != null) return false
        // A retry still owns the prior result. Allow navigation back to Save/Leave, not replacement.
        if (current.resultBeforeRetry != null || current.unsavedPatchedItems.isNotEmpty()) {
            return allowResultOnly && localAttachment == null
        }
        if (!clearPlan()) return false
        dismissAttachSelector()
        return true
    }

    private fun attachmentItem(key: String?): BatchPatchItem? = state.value
        ?.takeIf { it.phase == BatchPhase.PREFLIGHT && !staleManualReview }
        ?.items?.firstOrNull { it.key == key && it.canAttachInput }

    private var localAttachment by mutableStateOf<Job?>(null)
    internal val inspectingAttachment: Boolean
        get() = localAttachment != null && !applyingAttachment

    internal var applyingAttachment by mutableStateOf(false)
        private set

    // The batch outlives its navigation entry. Only the entry that opened the picker
    // can abandon an inspection, and only before the commit interlock takes over.
    internal class AttachmentOwner(private val batch: BatchPatcherViewModel) : ViewModel() {
        override fun onCleared() {
            if (batch.attachmentOwner !== this) return
            batch.attachmentOwner = null
            // Close the selector too, so a late picker result cannot start ownerless work.
            if (batch.pluginAction == null) batch.dismissAttachSelector()
        }
    }

    private var attachmentOwner: AttachmentOwner? = null
    private var attachmentEntry: ManualBatchPatchEntry? = null

    internal fun requestAttach(key: String, owner: AttachmentOwner) {
        if (localAttachment != null || attachmentItem(key) == null) return
        cancelPluginAction()
        attachmentEntry = if (ownsManualQueue) {
            manualQueue.withCurrentReview(manualReviewRevision) { entries ->
                entries.firstOrNull { it.key == key }
            } ?: return
        } else null
        attachmentOwner = owner
        attachTarget = key
    }

    fun dismissAttachSelector() {
        if (applyingAttachment) return
        attachmentOwner = null
        attachmentEntry = null
        localAttachment?.cancel()
        cancelPluginAction()
        attachTarget = null
    }

    fun requestLocalSelection() {
        if (localAttachment != null) return
        storageSelectionChannel.trySend(Unit)
    }

    fun onApkPicked(uri: Uri?) {
        if (uri != null) attachPickedApk { copyToWorkspace(uri) }
    }

    fun onApkFilePicked(file: File?) {
        if (file != null) attachPickedApk { copyToWorkspace(file) }
    }

    private fun attachPickedApk(copy: suspend () -> File) {
        val target = attachmentItem(attachTarget) ?: return
        attachLocalApk(target, stageInput = copy)
    }

    private fun attachLocalApk(
        target: BatchPatchItem,
        download: DownloadedApp? = null,
        stageInput: suspend () -> File
    ) {
        // A browser result can arrive while another pick is still being inspected.
        if (localAttachment != null) return
        val expectedEntry = attachmentEntry
        cancelPluginAction()
        viewModelScope.launch {
            localAttachment = coroutineContext[Job]
            var pending: File? = null
            try {
                val staged = withContext(Dispatchers.IO) {
                    val source = stageInput()
                    val checkCancelled = coroutineContext::ensureActive
                    val input = try {
                        SplitApkPreparer.prepareLocalInput(
                            source = source,
                            workspace = fs.tempDir,
                            checkCancelled = checkCancelled,
                            moveStagedCopy = true,
                            readPackage = pm::getPatchInputInfo
                        ) ?: throw IOException("Could not read selected APK")
                    } catch (error: Throwable) {
                        source.delete()
                        throw error
                    }
                    // Register the final path before cancellation can discard the IO result.
                    ownWorkspaceFile(input.file)
                    pending = input.file
                    val info = input.standalonePackage ?: SplitArchiveDisplayResolver.resolvePackageInfo(
                        input.file, fs.tempDir, pm, checkCancelled
                    ) ?: throw IOException("Could not read split APK metadata")
                    checkCancelled()
                    if (info.packageName != target.packageName) throw IOException("APK does not match the batch app")
                    SelectedApp.Local(
                        packageName = info.packageName,
                        version = info.versionName?.takeIf(String::isNotBlank) ?: download?.version.orEmpty(),
                        file = input.file,
                        temporary = false,
                        versionCode = pm.getVersionCode(info)
                    )
                }
                if (attachmentItem(attachTarget) !== target || !architectureCheck.confirm(staged.file)) return@launch
                coroutineContext.ensureActive()
                if (attachmentItem(attachTarget) !== target) return@launch
                // Room can commit usage before the caller resumes. Block dismissal through queue sync.
                applyingAttachment = true
                val approved = staged.file.promoteApprovedInput(fs.uiTempDir, "batch_input_") {
                    ownWorkspaceFile(it, replacing = staged.file)
                    pending = it
                }
                if (attachmentItem(attachTarget) !== target) return@launch
                val local = staged.copy(file = approved)
                if (download != null) {
                    check(downloadedAppRepository.markUsedIfCurrent(download, local.file)) {
                        "Downloaded APK changed during selection"
                    }
                    if (attachmentItem(attachTarget) !== target) return@launch
                }
                if (expectedEntry != null && manualQueue.entries.value.none { it === expectedEntry }) return@launch
                val resolved = coordinator.attachSource(target, local)
                if (resolved != null && resolved.input == null && target.input != null) {
                    if (coordinator.replacePreflightAttachment(resolved, target)) {
                        app.toast(app.getString(R.string.failed_to_load_apk))
                    }
                    return@launch
                }
                val owned = pending
                pending = null // finishAttachment owns stale results and queue rollbacks.
                finishAttachment(target, resolved, expectedEntry, owned)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Failed to attach selected APK", error)
                app.toast(app.getString(R.string.failed_to_load_apk))
            } finally {
                if (applyingAttachment) {
                    attachmentEntry = null
                    attachTarget = null
                    applyingAttachment = false
                }
                localAttachment = null
                // The coordinator can fail while reconciling an already published row.
                pending?.let { file ->
                    if (state.value?.items.orEmpty().none { (it.input as? SelectedApp.Local)?.file == file }) {
                        deleteOwnedFile(file)
                    }
                }
            }
        }
    }

    fun selectDownloadedApp(downloadedApp: DownloadedApp) {
        val target = attachmentItem(attachTarget) ?: return
        if (downloadedApp.packageName != target.packageName) return
        attachLocalApk(target, download = downloadedApp) {
            CacheCleanupGuard.withCacheInUse {
                copyToWorkspace(downloadedAppRepository.getApkFileForApp(downloadedApp))
            }
        }
    }

    private fun cancelPluginAction() {
        pluginActivityRequestId?.let { requestId ->
            pendingActivityRequests.cancel(
                requestId,
                ActivityResult(Activity.RESULT_CANCELED, null)
            )
        }
        pluginActivityRequestId = null
        pluginAction?.job?.cancel()
        pluginAction = null
    }

    fun searchUsingPlugin(plugin: LoadedDownloaderPlugin) {
        if (localAttachment != null) return
        val target = attachmentItem(attachTarget)?.takeIf { it.canAttachDownloader } ?: return
        val packageName = target.packageName
        val expectedEntry = attachmentEntry
        val requestedVersion = target.version
        cancelPluginAction()
        val actionToken = Any()
        val actionJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val scope = object : GetScope {
                    override val hostPackageName = app.packageName
                    override val pluginPackageName = plugin.packageName
                    override suspend fun requestStartActivity(intent: Intent): Intent? {
                        val result = requestActivityResult(intent)
                        return when (result.resultCode) {
                            Activity.RESULT_OK -> result.data
                            Activity.RESULT_CANCELED ->
                                throw UserInteractionException.Activity.Cancelled()
                            else -> throw UserInteractionException.Activity.NotCompleted(
                                result.resultCode,
                                result.data
                            )
                        }
                    }
                }
                val result = withContext(Dispatchers.IO) {
                    plugin.get(scope, packageName, requestedVersion)
                }
                if (result == null) {
                    app.toast(app.getString(R.string.downloader_app_not_found))
                    return@launch
                }
                val (data, reportedVersion) = result
                val metadata = resolveBatchDownloaderMetadata(
                    packageVersion = (data as? DownloaderPackage)?.version,
                    downloadUrl = (data as? DownloadUrl)?.url,
                    reportedVersion = reportedVersion,
                    requestedVersion = requestedVersion
                )
                val resolved = coordinator.attachSource(
                    target,
                    SelectedApp.Download(
                        packageName = packageName,
                        version = metadata.versionName,
                        data = ParceledDownloaderData(plugin, data),
                        versionCode = metadata.versionCode
                    )
                )
                if (resolved == null && attachmentItem(attachTarget) === target) {
                    app.toast(app.getString(R.string.batch_patch_attach_build_apk))
                    return@launch
                }
                finishAttachment(target, resolved, expectedEntry)
            } catch (error: UserInteractionException.Activity) {
                app.toast(error.message!!)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                app.toast(app.getString(R.string.downloader_error, error.simpleMessage()))
                Log.e(TAG, "Downloader.get threw an exception", error)
            } finally {
                if (isCurrentBatchPluginAction(pluginAction?.token, actionToken)) {
                    pluginAction = null
                    attachmentEntry = null
                    attachTarget = null
                }
            }
        }
        pluginAction = ActiveBatchPluginAction(plugin, actionToken, actionJob)
        actionJob.start()
    }

    fun handlePluginActivityResult(result: ActivityResult) {
        val (requestId, activityResult) =
            BatchActivityProxyActivity.decodeResult(result) ?: return
        pendingActivityRequests.complete(requestId, activityResult)
    }

    fun handleActivityLaunchFailure(intent: Intent, error: Throwable) {
        val requestId = BatchActivityProxyActivity.requestId(intent) ?: return
        BatchActivityProxyActivity.failCaller(requestId, error)
        pendingActivityRequests.fail(requestId, error)
    }

    internal fun confirmRootDowngrade(request: BatchRootDowngradeRequest) {
        if (rootDowngradeRequest !== request) return
        rootDowngradeRequest = null
        request.completion.complete(true)
    }

    internal fun dismissRootDowngrade(request: BatchRootDowngradeRequest) {
        if (rootDowngradeRequest !== request) return
        rootDowngradeRequest = null
        request.completion.complete(false)
    }

    fun confirmFallbackInstall() {
        val request = fallbackInstallRequest ?: return
        fallbackInstallRequest = null
        request.completion.complete(true)
    }

    fun dismissFallbackInstall() {
        val request = fallbackInstallRequest ?: return
        fallbackInstallRequest = null
        request.completion.complete(false)
    }

    // Item actions take the queue item's key, which tells apart entries for the same app.
    fun toggleExcluded(key: String) = coordinator.toggleExcluded(key)
    fun forceVersion(key: String) = coordinator.forceVersion(key)
    fun setPolicy(policy: BatchInstallPolicy) = coordinator.setPolicy(policy)
    fun reorder(keys: List<String>) {
        coordinator.reorder(keys)
        if (ownsManualQueue) manualQueue.withCurrentReview(manualReviewRevision) { manualQueue.reorder(keys) }
    }
    fun start() {
        if (localAttachment != null) return
        if (state.value?.queueOrigin == BatchQueueOrigin.LIVE_MANUAL) {
            manualQueue.withCurrentReview(manualReviewRevision) {
                if (state.value?.phase == BatchPhase.PREFLIGHT) manualQueue.retainReviewInputs(manualInputOwner)
                coordinator.start()
            }
        } else coordinator.start()
    }
    fun install(key: String) = coordinator.install(key)
    fun installWithToken(key: String, token: InstallerManager.Token) =
        coordinator.install(key, token)
    fun installAll() = coordinator.installAll()
    suspend fun supportsRootMount(key: String): Boolean =
        coordinator.supportsRootMountModeOverride(key)
    fun supportsRootMountPackage(key: String): Boolean {
        val item = state.value?.items?.firstOrNull { it.key == key }
            ?: return false
        return item.patchedFile
            ?.takeIf(File::isFile)
            ?.let(pm::getPackageInfo)
            ?.packageName == item.packageName
    }
    fun open(key: String) {
        state.value?.items
            ?.firstOrNull { it.key == key }
            ?.installedPackageName
            ?.let(pm::launch)
    }

    fun savePatchedAppForLater(
        key: String,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        val success = coordinator.saveForLater(key)
        app.toast(
            app.getString(
                if (success) R.string.patched_app_saved_toast
                else R.string.patched_app_save_failed_toast
            )
        )
        onResult(success)
    }

    fun saveAllPatchedAppsForLater(
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        val success = coordinator.saveAllForLater()
        app.toast(
            app.getString(
                if (success) R.string.patched_app_saved_toast
                else R.string.patched_app_save_failed_toast
            )
        )
        onResult(success)
    }

    fun exportPatchedAppToUri(
        key: String,
        target: Uri?,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        if (target == null) {
            onResult(false)
            return@launch
        }
        val source = patchedFile(key)
        val success = source != null && runCatching {
            withContext(Dispatchers.IO) {
                app.contentResolver.openOutputStream(target, "wt")
                    ?.use { output -> source.inputStream().use { it.copyTo(output) } }
                    ?: throw IOException("Could not open output stream for export")
            }
        }.isSuccess
        app.toast(
            app.getString(
                if (success) R.string.saved_app_export_success
                else R.string.saved_app_export_failed
            )
        )
        onResult(success)
    }

    fun exportPatchedAppToPath(
        key: String,
        target: Path,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        val source = patchedFile(key)
        val success = source != null && runCatching {
            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.copy(
                    source.toPath(),
                    target,
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        }.isSuccess
        app.toast(
            app.getString(
                if (success) R.string.saved_app_export_success
                else R.string.saved_app_export_failed
            )
        )
        onResult(success)
    }

    fun getLogContent(context: Context, key: String): String {
        val item = state.value?.items?.firstOrNull { it.key == key }
            ?: return context.getString(R.string.batch_patch_details_unavailable)
        val selectedPatches = item.selection.values.flatten().sorted()
        val logMessages = item.logLines.map { line -> line.substringAfter("]: ", line) }
        fun findLogValue(prefix: String): String? =
            logMessages.lastOrNull { it.startsWith(prefix) }
                ?.removePrefix(prefix)
                ?.trim()
        val appPackage = item.patcherSessionInfo.appPackageName
            ?: findLogValue("App package:")
            ?: item.packageName
        val appVersion = item.patcherSessionInfo.appVersionName
            ?: findLogValue("App version:")
            ?: item.version
            ?: "unspecified"
        val loggedAppVersionCode = findLogValue("App version code:")
        val appVersionCode = when {
            item.patcherSessionInfo.appVersionCodeReported == true ->
                item.patcherSessionInfo.appVersionCode?.toString() ?: "unspecified"
            loggedAppVersionCode != null -> loggedAppVersionCode
            else -> item.versionCode?.toString()
                ?: item.input?.versionCode?.toString()
                ?: "unspecified"
        }
        val includedSplits = item.patcherSessionInfo.includedSplits
            ?: findLogValue("Included splits:")
        val excludedSplits = item.patcherSessionInfo.excludedSplits
            ?: findLogValue("Excluded splits:")
        val patchCount = item.patcherSessionInfo.patchCount ?: selectedPatches.size
        val patcherLogLines = item.logLines.filterNot { line ->
            val message = line.substringAfter("]: ", line)
            message.startsWith("App package:") ||
                message.startsWith("App version:") ||
                message.startsWith("App version code:") ||
                message.startsWith("Included splits:") ||
                message.startsWith("Excluded splits:") ||
                isVerbosePatcherExportLog(line)
        }
        return buildString {
            appendLine("------------")
            appendLine("Information:")
            appendLine("------------")
            appendLine("UPM version: ${BuildConfig.VERSION_NAME}")
            appendLine("Device architecture: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            appendLine("Device model: ${Build.MODEL}")
            appendLine("Android version: ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT})")
            appendLine("Batch patch: yes")
            appendLine("App package: $appPackage")
            appendLine("App version: $appVersion")
            appendLine("App version code: $appVersionCode")
            includedSplits?.let { appendLine("Included splits: $it") }
            excludedSplits?.let { appendLine("Excluded splits: $it") }
            appendLine("Patches: $patchCount")
            appendLine("Selected patches:")
            if (selectedPatches.isEmpty()) appendLine("None")
            else selectedPatches.forEach { appendLine(it) }
            appendLine()
            appendLine("------------")
            appendLine("Patcher Log:")
            appendLine("------------")
            if (patcherLogLines.isEmpty()) appendLine("No log messages recorded.")
            else patcherLogLines.forEach { appendLine(it) }
        }
    }

    fun exportLogsToUri(
        context: Context,
        key: String,
        target: Uri?,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        if (target == null) {
            onResult(false)
            return@launch
        }
        val content = getLogContent(context, key)
        val success = runCatching {
            withContext(Dispatchers.IO) {
                app.contentResolver.openOutputStream(target, "wt")
                    ?.bufferedWriter(StandardCharsets.UTF_8)
                    ?.use { it.write(content) }
                    ?: throw IOException("Could not open output stream for log export")
            }
        }.isSuccess
        app.toast(
            app.getString(
                if (success) R.string.patcher_log_export_success
                else R.string.patcher_log_export_failed
            )
        )
        onResult(success)
    }

    fun exportLogsToPath(
        context: Context,
        key: String,
        target: Path,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        val content = getLogContent(context, key)
        val success = runCatching {
            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.newBufferedWriter(
                    target,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING
                ).use { it.write(content) }
            }
        }.isSuccess
        app.toast(
            app.getString(
                if (success) R.string.patcher_log_export_success
                else R.string.patcher_log_export_failed
            )
        )
        onResult(success)
    }

    private fun patchedFile(key: String): File? =
        state.value?.items
            ?.firstOrNull { it.key == key }
            ?.patchedFile
            ?.takeIf(File::isFile)

    internal fun updateConfiguration(
        key: String,
        selection: PatchSelection,
        followsDefaults: Boolean,
        allowUniversal: Boolean,
        options: Options,
        edit: PickerSelectionEdit,
    ) {
        val plan = state.value ?: return
        val item = plan.items.firstOrNull { it.key == key } ?: return
        if (plan.phase != BatchPhase.PREFLIGHT || !item.canEditPatches) return
        if (editingReview !== item.patchReview || staleManualReview) return
        coordinator.updateConfiguration(key, selection, options, followsDefaults,
            edit.remainingPendingOptions(item.pendingMorpheOptions), editingReview, allowUniversal)
        if (ownsManualQueue) {
            val updated = state.value?.items?.firstOrNull { it.key == key } ?: return
            manualQueue.withCurrentReview(manualReviewRevision) {
                manualQueue.updateConfiguration(key, updated.selection, updated.requestOptions, updated.preserveOnAttach,
                    updated.pendingMorpheOptions, updated.downloadScope)
            }
        }
    }

    fun retryFailed() {
        coordinator.retryFailed(
            manualEntries = if (ownsManualQueue) {
                manualQueue.withCurrentReview(manualReviewRevision) {
                    manualQueue.retainReviewInputs(manualInputOwner)
                    it.toList()
                }
            } else null
        )
    }

    fun cancelInstall() = viewModelScope.launch {
        coordinator.cancelInstall()
    }

    fun cancel() = viewModelScope.launch {
        coordinator.cancel()
    }

    fun cancelAndLeave(onCancelled: () -> Unit) {
        viewModelScope.launch {
            coordinator.cancel()
            if (clearPlan()) onCancelled()
        }
    }

    fun leave(onLeave: () -> Unit) {
        if (!clearPlan(explicitLeave = true)) return
        cancelPluginAction()
        attachTarget = null
        onLeave()
    }

    fun clear() { clearPlan() }

    private fun clearPlan(explicitLeave: Boolean = false): Boolean {
        // A new route may show the previous result, but only Save or Leave can discard it.
        val current = state.value
        if (!explicitLeave && current?.phase == BatchPhase.FINISHED &&
            !current.scheduled && current.unsavedPatchedItems.isNotEmpty()
        ) return false
        if (localAttachment != null || !coordinator.clear()) return false
        resetPlanState()
        cleanupOwnedWorkspaceFiles()
        return true
    }

    private fun resetPlanState() {
        manualQueue.releaseReviewInputs(manualInputOwner)
        initialized = false
        manualPlan = false
        manualReviewRevision = null
        activeRequestKey = null
    }

    private suspend fun copyToWorkspace(uri: Uri): File {
        val displayName = app.contentResolver.query(uri, null, null, null, null)
            ?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && column >= 0) cursor.getString(column) else null
            }
        return copyToWorkspace(displayName?.substringAfterLast('.', "")) {
            app.contentResolver.openInputStream(uri)
        }
    }

    private suspend fun copyToWorkspace(file: File): File =
        copyToWorkspace(file.extension) { file.inputStream() }

    private suspend fun copyToWorkspace(extension: String?, open: () -> InputStream?): File {
        val suffix = extension?.lowercase()?.takeIf { it in APK_FILE_EXTENSIONS } ?: "apk"
        val target = File.createTempFile("batch_input_", ".$suffix", fs.tempDir)
        try {
            val stream = open() ?: throw IOException("Could not open selected APK")
            stream.use { input -> target.outputStream().use { input.copyInstallPayloadTo(it) } }
            if (target.length() == 0L) throw IOException("Selected APK is empty")
            return target.materializeStagedInput(fs.tempDir)
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }

    private suspend fun finishAttachment(
        target: BatchPatchItem,
        resolved: BatchPatchItem?,
        expectedEntry: ManualBatchPatchEntry?,
        copied: File? = null,
    ) {
        if (copied != null && resolved?.input == null) deleteOwnedFile(copied)
        if (resolved == null) return // Stale result: the old input can still be needed by a worker.
        val retained = try {
            syncManualQueueEntry(resolved, expectedEntry, copied)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "Could not retain batch attachment", error)
            app.toast(app.getString(R.string.failed_to_load_apk))
            false
        }
        if (!retained) {
            // Restore only our own update. A worker or a newer attachment may already use the file.
            if (coordinator.replacePreflightAttachment(resolved, target)) copied?.let(::deleteOwnedFile)
            return
        }
        deleteOwnedInput(target.input, except = (resolved.input as? SelectedApp.Local)?.file)
    }

    private suspend fun syncManualQueueEntry(
        item: BatchPatchItem,
        expectedEntry: ManualBatchPatchEntry?,
        ownedFile: File?,
    ): Boolean {
        if (expectedEntry == null) return !ownsManualQueue
        if (!ownsManualQueue || staleManualReview) return false
        val input = item.input ?: return true
        val queueInput = if (
            input is SelectedApp.Local &&
            ownedFile != null &&
            canonicalPath(input.file) == canonicalPath(ownedFile)
        ) {
            input.copy(temporary = true)
        } else {
            input
        }
        // Replace this item's own entry, keeping its signature workflow and saved-app source.
        return manualQueue.upsert(
            expectedEntry = expectedEntry,
            input = queueInput,
            selection = item.selection,
            options = item.requestOptions,
            useMount = item.useMount,
            signatureWorkflow = item.signatureWorkflow,
            sourceEntryKey = item.sourceEntryKey,
            key = item.key,
            pendingMorpheOptions = item.pendingMorpheOptions,
            downloadScope = item.downloadScope,
            preserveOnAttach = item.preserveOnAttach,
        )
    }

    private fun ownWorkspaceFile(file: File, replacing: File? = null) {
        synchronized(ownedWorkspacePaths) {
            if (replacing != null) ownedWorkspacePaths.remove(canonicalPath(replacing))
            ownedWorkspacePaths += canonicalPath(file)
        }
    }

    private fun deleteOwnedInput(input: SelectedApp?, except: File? = null) {
        val file = (input as? SelectedApp.Local)?.file ?: return
        if (except != null && canonicalPath(file) == canonicalPath(except)) return
        deleteOwnedFile(file)
    }

    private fun deleteOwnedFile(file: File) {
        val path = canonicalPath(file)
        val owned = synchronized(ownedWorkspacePaths) {
            ownedWorkspacePaths.remove(path)
        }
        if (owned) runCatching { file.delete() }
    }

    private fun cleanupOwnedWorkspaceFiles() {
        val paths = synchronized(ownedWorkspacePaths) {
            ownedWorkspacePaths.toList().also { ownedWorkspacePaths.clear() }
        }
        paths.forEach { path -> runCatching { File(path).delete() } }
    }

    private fun canonicalPath(file: File): String =
        runCatching(file::getCanonicalPath).getOrElse { file.absolutePath }

    override fun onCleared() {
        cancelPluginAction()
        rootDowngradeRequest?.completion?.complete(false)
        rootDowngradeRequest = null
        fallbackInstallRequest?.completion?.complete(false)
        fallbackInstallRequest = null
        pendingActivityRequests.cancelAll(
            ActivityResult(Activity.RESULT_CANCELED, null)
        )
        val pendingAttachment = localAttachment
        cleanupScope.launch {
            try {
                pendingAttachment?.join()
                coordinator.shutdown()
            } finally {
                manualQueue.releaseReviewInputs(manualInputOwner)
                cleanupOwnedWorkspaceFiles()
            }
        }
        super.onCleared()
    }

    private companion object {
        const val TAG = "BatchPatcherViewModel"
        const val ACTIVITY_REQUEST_TIMEOUT_MS = 5L * 60L * 1_000L
    }
}
