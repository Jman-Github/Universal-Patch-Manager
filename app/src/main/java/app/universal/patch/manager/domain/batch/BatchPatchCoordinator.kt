/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.data.platform.SharedApkFiles
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.util.Log
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.work.WorkInfo
import app.universal.patch.manager.R
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.platform.patchedSelectionFile
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.patcher.worker.forOutputWithoutRevisionRecord
import app.universal.patch.manager.patcher.worker.readPatchedSelection
import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.domain.installer.InstallCancelledException
import app.universal.patch.manager.domain.installer.InstallResult
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.installer.installerTokenMatchesPatchMode
import app.universal.patch.manager.domain.installer.installerTokenSelectableForPatchedOutput
import app.universal.patch.manager.domain.installer.packageInfoIsCompleteSingleApk
import app.universal.patch.manager.domain.installer.patchedOutputSupportsRootMount
import app.universal.patch.manager.domain.installer.rootMountStockIdentityUsable
import app.universal.patch.manager.service.RootMountTaskService
import app.universal.patch.manager.domain.installer.rootMountStockReplacementRequired
import app.universal.patch.manager.domain.installer.shouldUseConfiguredInstallerWithoutPrompt
import app.universal.patch.manager.domain.installer.RootInstaller
import app.universal.patch.manager.domain.installer.SessionInstaller
import app.universal.patch.manager.domain.installer.ShizukuInstaller
import app.universal.patch.manager.domain.installer.root.AndroidPackageStateReader
import app.universal.patch.manager.domain.installer.root.LibsuRootShellGateway
import app.universal.patch.manager.domain.installer.root.RootMountOperation
import app.universal.patch.manager.domain.installer.root.RootMountRequest
import app.universal.patch.manager.domain.installer.root.RootMountResult
import app.universal.patch.manager.domain.installer.root.RootMountSuspension
import app.universal.patch.manager.domain.installer.root.RootMountTransactionCoordinator
import app.universal.patch.manager.domain.installer.root.RootRecoveryState
import app.universal.patch.manager.domain.installer.root.describeOutcome
import app.universal.patch.manager.domain.installer.root.enableProcessDeathRecovery
import app.universal.patch.manager.domain.installer.root.installAsPlayStoreWithMountRollback
import app.universal.patch.manager.domain.installer.root.reinstallMountedStockAsPlayStore
import app.universal.patch.manager.domain.installer.root.restore
import app.universal.patch.manager.domain.installer.root.retire
import app.universal.patch.manager.domain.installer.root.requireSuccess
import app.universal.patch.manager.domain.installer.root.suspendRootMountForPackageInstall
import app.universal.patch.manager.domain.installer.root.verifiedStockSet
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.manager.SignatureMetadataInjectionMode
import app.universal.patch.manager.domain.manager.SignatureMetadataInjectorManager
import app.universal.patch.manager.domain.manager.SignatureMetadataWorkflowProgress
import app.universal.patch.manager.domain.manager.SignatureMetadataSigningMode
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.domain.storage.PatcherWorkspaceGate
import app.universal.patch.manager.domain.repository.InstalledAppRepository
import app.universal.patch.manager.domain.repository.PendingHistoricalSavedEntry
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.withSavedAppMutation
import app.universal.patch.manager.domain.repository.PatchOptionInputManager
import app.universal.patch.manager.domain.repository.PendingPatchOptionInputOwnership
import app.universal.patch.manager.domain.worker.UniqueWorkAlreadyRunningException
import app.universal.patch.manager.domain.worker.WorkerRepository
import app.universal.patch.manager.patcher.StepId
import app.universal.patch.manager.patcher.PatcherSessionInfo
import app.universal.patch.manager.patcher.updatedFromLog
import app.universal.patch.manager.patcher.logger.LogLevel
import app.universal.patch.manager.patcher.logger.PatchRunWarnings
import app.universal.patch.manager.patcher.logger.Logger
import app.universal.patch.manager.patcher.logger.isVerbosePatcherExportLog
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.installerTypeFor
import app.universal.patch.manager.patcher.patch.isCompatibleWithInstallerRules
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.patcher.worker.PatcherWorker
import app.universal.patch.manager.ui.model.PatcherProgressTracker
import app.universal.patch.manager.ui.model.forPreflight
import app.universal.patch.manager.ui.model.morpheStepLabels
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.ui.model.StepDetail
import app.universal.patch.manager.ui.viewmodel.PatcherViewModel
import app.universal.patch.manager.ui.viewmodel.PendingPatchedAppReplacement
import app.universal.patch.manager.ui.viewmodel.attributePatchedMount
import app.universal.patch.manager.ui.viewmodel.executePatchedMount
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.PLAY_STORE_INSTALLER_PACKAGE
import app.universal.patch.manager.util.buildSavedAppEntryKey
import app.universal.patch.manager.util.buildSavedAppVariantIdentity
import app.universal.patch.manager.util.isSavedAppEntryForPackage
import app.universal.patch.manager.util.sha256OrNull
import app.universal.patch.manager.util.simpleMessage
import app.universal.patch.manager.util.showInstallProgressToast
import app.universal.patch.manager.util.versionCodeFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class BatchActivityRequest(
    val requestId: String,
    val intent: Intent,
    val completion: CompletableDeferred<ActivityResult>,
    val rootRecoveryRequestId: String? = null,
    val callerWillFinalize: CompletableDeferred<Boolean>? = null
)

internal data class BatchRootDowngradeRequest(
    val appName: String,
    val reason: String,
    val completion: CompletableDeferred<Boolean>
)

internal data class BatchFallbackInstallRequest(
    val failureMessage: String,
    val fallbackLabel: String,
    val completion: CompletableDeferred<Boolean>
)

internal data class BatchInstallAttempt(
    val failure: String? = null,
    val allowFallback: Boolean = true,
    val warning: String? = null,
    val playStoreAttributionFailed: Boolean = false
) {
    constructor(error: Exception) : this(
        failure = error.message ?: "Install failed",
        allowFallback = error !is InstallCancelledException
    )

    val succeeded: Boolean get() = failure == null
}

private data class BatchPatchWorkerResult(
    val succeeded: Boolean,
    val inputVersionName: String? = null,
    val inputVersionCode: Long? = null,
    val repatchSourcePath: String? = null,
    val hadPatchFailures: Boolean = false,
    val patchWarnings: PatchRunWarnings = PatchRunWarnings()
)

private data class PersistedBatchPatchedItem(
    val file: File,
    val repatchSourcePath: String?,
    val sourceEntryKey: String?,
    val savedOutput: BatchSavedOutput? = null,
    val selectionPayload: PatchProfilePayload? = null
)

private class PendingExternalInstallerLease(
    val requestId: String,
    val completion: CompletableDeferred<ActivityResult>,
    val plan: InstallerManager.InstallPlan.External
) {
    val timedOut = AtomicBoolean(false)
    val released = CompletableDeferred<Unit>()
}

// The live queue has its own owner. Other plans must acquire files before the picker is popped.
internal fun PendingPatchOptionInputOwnership.reconcileBatchInputs(
    state: BatchRunState?, paths: (Any?) -> Set<String>,
) {
    if (state == null || state.queueOrigin == BatchQueueOrigin.LIVE_MANUAL) {
        releaseAll()
        return
    }
    val rows = state.items + state.resultBeforeRetry?.items.orEmpty()
    reconcile(paths(rows.map { listOf(it.requestOptions, it.pendingMorpheOptions, it.patchReview?.options) }))
}

internal fun canLaunchExternalBatchInstaller(pending: Boolean): Boolean = !pending

internal fun shouldWaitForExternalBatchInstaller(
    pending: Boolean,
    timedOut: Boolean
): Boolean = pending && timedOut

internal fun canDeleteReplacedSavedEntry(targetMigrationSucceeded: Boolean): Boolean =
    targetMigrationSucceeded

internal fun matchesSavedBatchPayload(
    current: PatchProfilePayload?,
    published: PatchProfilePayload?
): Boolean {
    if (current == published) return true
    if (current == null || published == null) return false

    // A local bundle remap can refresh both names without changing the saved patch inputs.
    fun PatchProfilePayload.withoutLocalNames() = copy(
        bundles = bundles.map { bundle ->
            if (bundle.sourceEndpoint == null) bundle.copy(displayName = null, sourceName = null) else bundle
        }
    )
    return current.withoutLocalNames() == published.withoutLocalNames()
}

internal fun batchForcedUseMount(
    scheduled: Boolean,
    autoInstallWithShizuku: Boolean
): Boolean? = false.takeIf { scheduled && autoInstallWithShizuku }

internal fun batchInstallPlanToken(
    plan: InstallerManager.InstallPlan
): InstallerManager.Token = when (plan) {
    is InstallerManager.InstallPlan.Internal -> InstallerManager.Token.Internal
    is InstallerManager.InstallPlan.RootPlayStore -> InstallerManager.Token.RootPlayStore
    is InstallerManager.InstallPlan.Mount -> if (plan.installAsPlayStore) {
        InstallerManager.Token.RootPlayStore
    } else {
        InstallerManager.Token.AutoSaved
    }
    is InstallerManager.InstallPlan.Shizuku -> plan.token
    is InstallerManager.InstallPlan.External -> plan.token
}

internal fun batchInstallerTokensEqual(
    first: InstallerManager.Token,
    second: InstallerManager.Token
): Boolean = when {
    first === second -> true
    first is InstallerManager.Token.Component && second is InstallerManager.Token.Component ->
        first.componentName == second.componentName
    else -> false
}

internal fun shouldOfferBatchFallback(
    scheduled: Boolean,
    chooseInstallerPerInstall: Boolean,
    explicitInstaller: Boolean,
    attemptedToken: InstallerManager.Token,
    primaryToken: InstallerManager.Token,
    fallbackToken: InstallerManager.Token
): Boolean = !scheduled &&
    !chooseInstallerPerInstall &&
    !explicitInstaller &&
    batchInstallerTokensEqual(attemptedToken, primaryToken) &&
    fallbackToken != InstallerManager.Token.None &&
    !batchInstallerTokensEqual(primaryToken, fallbackToken)

internal fun rootMountAllowsBatchFallback(result: RootMountResult): Boolean = when (result) {
    is RootMountResult.Success -> false
    is RootMountResult.RequiresDowngradeConfirmation -> false
    is RootMountResult.RequiresRepatch -> true
    is RootMountResult.Busy -> false
    is RootMountResult.RecoveredToPreviousMount -> false
    is RootMountResult.RecoveredToStock -> true
    is RootMountResult.Failure -> result.recoveryState == RootRecoveryState.STOCK
}

// Code adapted from Morphe, see third-party/NOTICE for more information
// https://github.com/MorpheApp/morphe-manager/pull/795
class BatchPatchCoordinator(
    private val app: Application,
    private val resolver: BatchPlanResolver,
    private val workerRepository: WorkerRepository,
    private val fs: Filesystem,
    private val pm: PM,
    private val prefs: PreferencesManager,
    private val signatureMetadataInjector: SignatureMetadataInjectorManager,
    private val installerManager: InstallerManager,
    private val rootInstaller: RootInstaller,
    private val rootMountCoordinator: RootMountTransactionCoordinator,
    private val sessionInstaller: SessionInstaller,
    private val installedAppRepository: InstalledAppRepository,
    private val patchBundleRepository: PatchBundleRepository,
    private val patchOptionInputManager: PatchOptionInputManager,
    private val executionGate: BatchExecutionGate,
    private val apkDownloader: BatchApkDownloader,
    private val json: Json
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val executionOwner = Any()
    private val optionInputs = patchOptionInputManager.pendingInputOwnership()
    private val closed = AtomicBoolean(false)
    private val mutableState = MutableStateFlow<BatchRunState?>(null)
    val state = mutableState.asStateFlow()
    private val activityRequestChannel = Channel<BatchActivityRequest>()
    internal val activityRequests = activityRequestChannel.receiveAsFlow()
    private val rootDowngradeRequestChannel = Channel<BatchRootDowngradeRequest>()
    internal val rootDowngradeRequests = rootDowngradeRequestChannel.receiveAsFlow()
    private val fallbackInstallRequestChannel = Channel<BatchFallbackInstallRequest>()
    internal val fallbackInstallRequests = fallbackInstallRequestChannel.receiveAsFlow()
    private var job: Job? = null
    private var installJob: Job? = null
    private var installProgressToastJob: Job? = null
    private var installProgressToast: Toast? = null
    private var cancellation: CompletableDeferred<Unit>? = null
    private val pendingExternalInstaller =
        AtomicReference<PendingExternalInstallerLease?>(null)
    @Volatile
    private var liveScheduledExecution = false

    private fun tryAcquireExecution(): Boolean =
        !closed.get() && cancellation == null && executionGate.tryAcquire(executionOwner)

    private fun releaseExecution() {
        executionGate.release(executionOwner)
    }

    @Synchronized
    fun plan(
        packageNames: List<String>,
        policy: BatchInstallPolicy = BatchInstallPolicy.SAVE_ONLY,
        scheduled: Boolean = false,
        requestId: String? = null
    ): Boolean {
        if (
            job?.isActive == true ||
            installJob?.isActive == true ||
            !tryAcquireExecution()
        ) return false
        liveScheduledExecution = scheduled
        mutableState.value = BatchRunState(
            items = emptyList(),
            phase = BatchPhase.PLANNING,
            policy = policy,
            scheduled = scheduled,
            requestId = requestId
        )
        job = scope.launch {
            var nextPhase = BatchPhase.PREFLIGHT
            val items = try {
                val forcedMount = batchForcedUseMount(scheduled, prefs.autoPatchInstallWithShizuku.get())
                val enabled = prefs.downloadMissingBatchApks.get()
                resolver.resolve(packageNames, forcedUseMount = forcedMount, planDownloads = enabled)
                    .fillMissingBatchApks(enabled) { item ->
                        apkDownloader.fetch(item) { file ->
                            resolver.resolve(item.key, attachedFile = file, forcedUseMount = forcedMount)
                                .copy(key = item.key)
                        }
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                nextPhase = BatchPhase.FINISHED
                packageNames.distinct().map { packageName ->
                    BatchPatchItem(
                        packageName = packageName,
                        appName = packageName,
                        version = null,
                        versionCode = null,
                        input = null,
                        selection = emptyMap(),
                        options = emptyMap(),
                        bundles = emptyList(),
                        state = BatchItemState.FAILED,
                        message = error.message ?: "Unable to prepare batch patch"
                    )
                }
            }
            val plannedState = BatchRunState(
                items = items,
                phase = nextPhase,
                policy = policy,
                scheduled = scheduled,
                requestId = requestId
            )
            if (nextPhase == BatchPhase.FINISHED) {
                finish(plannedState)
            } else {
                publishPlan(plannedState)
            }
        }
        return true
    }

    @Synchronized
    fun planManual(
        entries: List<ManualBatchPatchEntry>,
        policy: BatchInstallPolicy = BatchInstallPolicy.SAVE_ONLY,
        requestId: String? = null
    ): Boolean {
        if (
            job?.isActive == true ||
            installJob?.isActive == true ||
            !tryAcquireExecution()
        ) return false
        liveScheduledExecution = false
        mutableState.value = BatchRunState(
            items = emptyList(),
            phase = BatchPhase.PLANNING,
            policy = policy,
            queueOrigin = BatchQueueOrigin.LIVE_MANUAL,
            requestId = requestId
        )
        job = scope.launch {
            var nextPhase = BatchPhase.PREFLIGHT
            val items = try {
                resolver.resolveManual(entries)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                nextPhase = BatchPhase.FINISHED
                val message = error.message ?: "Unable to prepare batch patch"
                entries.distinctBy { it.key }.map { it.failedPlanItem(message) }
            }
            val plannedState = BatchRunState(
                items = items,
                phase = nextPhase,
                policy = policy,
                queueOrigin = BatchQueueOrigin.LIVE_MANUAL,
                requestId = requestId
            )
            if (nextPhase == BatchPhase.FINISHED) {
                finish(plannedState)
            } else {
                publishPlan(plannedState)
            }
        }
        return true
    }

    @Synchronized
    private fun publishPlan(state: BatchRunState) {
        if (cancellation == null) mutableState.value = state
    }

    @Synchronized
    fun retryFailed(
        manualEntries: List<ManualBatchPatchEntry>? = null
    ): Boolean {
        if (closed.get() || cancellation != null || job?.isActive == true || installJob?.isActive == true) return false
        val snapshot = executionGate.claimRetry(executionOwner, mutableState) ?: return false
        val retryKeys = snapshot.items.filter {
            it.state == BatchItemState.FAILED || it.state == BatchItemState.CANCELLED
        }.mapTo(mutableSetOf()) { it.key }

        job = scope.launch {
            val replacements = try {
                if (snapshot.queueOrigin == BatchQueueOrigin.PLANNED) {
                    // Keep the exact planned target, including a saved variant identifier.
                    resolver.resolveRetry(
                        snapshot.items.filter { it.key in retryKeys },
                        retry = snapshot,
                        forcedUseMount = batchForcedUseMount(
                            snapshot.scheduled,
                            prefs.autoPatchInstallWithShizuku.get()
                        )
                    )
                } else if (snapshot.queueOrigin == BatchQueueOrigin.RESTORED_MANUAL || manualEntries == null) {
                    // Detached results never own the live queue. A later retry may already have an attached APK.
                    val rows = snapshot.items.filter { it.key in retryKeys }
                    resolver.resolveManual(rows.mapNotNull { it.toManualRetryEntry() }, retry = snapshot) +
                        rows.filter { it.input == null }.mapNotNull { it.forRestoredManualRetry() }
                } else {
                    resolver.resolveManual(
                        manualEntries.filter { it.key in retryKeys },
                        retry = snapshot,
                    )
                }
            } catch (cancelled: CancellationException) {
                publishFinished(snapshot)
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Unable to prepare retry", error)
                emptyList()
            }.associateBy { it.key }

            // A retry that never reached preflight must not overwrite the completed result.
            if (retryKeys.none { replacements[it]?.canAttachInput == true }) {
                publishFinished(snapshot)
                return@launch
            }

            val items = snapshot.items.map { item ->
                if (item.key !in retryKeys) {
                    item.forRetryPreflight()
                } else {
                    replacements[item.key] ?: item.copy(
                        state = BatchItemState.FAILED,
                        message = "The retry source is no longer available"
                    )
                }
            }
            publishPlan(snapshot.copy(
                items = items,
                phase = BatchPhase.PREFLIGHT,
                resultBeforeRetry = snapshot.copy(resultBeforeRetry = null),
                // A result link can reuse live outputs without owning the queue or its picker files.
                queueOrigin = if (manualEntries == null && snapshot.queueOrigin == BatchQueueOrigin.LIVE_MANUAL) {
                    BatchQueueOrigin.RESTORED_MANUAL
                } else snapshot.queueOrigin,
                activeIndex = null,
                progress = 0f,
                detail = null,
                restored = false
            ))
        }
        return true
    }

    @Synchronized
    fun start() {
        if (mutableState.value?.canStartBatchPatch() != true || !tryAcquireExecution()) return
        val initial = mutableState.claimBatchStart() ?: return
        job = scope.launch { runQueue(initial) }
    }

    fun reorder(keys: List<String>) {
        mutableState.update { current ->
            current?.takeIf { it.phase == BatchPhase.PREFLIGHT }?.let { snapshot ->
                snapshot.copy(items = reorderBatchItems(snapshot.items, keys))
            } ?: current
        }
    }

    private suspend fun runQueue(initial: BatchRunState) {
        val indexes = initial.items.indices.filter { initial.items[it].state == BatchItemState.READY }

        try {
            indexes.forEachIndexed { queueIndex, itemIndex ->
                val item = mutableState.value?.items?.getOrNull(itemIndex) ?: return@forEachIndexed
                updateItem(itemIndex) {
                    it.copy(
                        state = BatchItemState.RUNNING,
                        message = null,
                        patcherSessionInfo = PatcherSessionInfo(
                            patchCount = item.patchCount
                        ),
                        progressEvents = emptyList(),
                        patcherProgress = null,
                        memoryUsageSamples = emptyList(),
                        logLines = emptyList(),
                        patchWarnings = PatchRunWarnings(),
                        signatureInjection = SignatureMetadataWorkflowProgress(
                            logSessionId = it.signatureInjection.logSessionId + 1L
                        )
                    )
                }
                mutableState.update {
                    it?.copy(
                        activeIndex = itemIndex,
                        progress = queueIndex.toFloat() / indexes.size.coerceAtLeast(1),
                        detail = item.appName
                    )
                }

                try {
                    val output = fs.createBatchPatchOutputFile(item.packageName)
                    val signatureMetadataSource = if (item.signatureWorkflow.enabled) {
                        fs.tempDir.resolve("signature-source-${UUID.randomUUID()}.zip")
                    } else null
                    var keepOutput = false
                    var repatchSourcePath: String? = null
                    var keepRepatchSource = false
                    var enqueueRejected = false
                    try {
                        val patchResult = runPatcher(
                            item,
                            output,
                            itemIndex,
                            queueIndex,
                            indexes.size,
                            signatureMetadataSource,
                            onEnqueueRejected = { enqueueRejected = true }
                        )
                        repatchSourcePath = patchResult.repatchSourcePath
                        if (patchResult.succeeded) {
                            var resolvedItem = item.copy(
                                version = patchResult.inputVersionName ?: item.version,
                                versionCode = patchResult.inputVersionCode ?: item.versionCode,
                                selectionPayload = output.readPatchedSelection()
                                    ?: item.selectionPayload?.forOutputWithoutRevisionRecord(output),
                                repatchSourcePath = patchResult.repatchSourcePath,
                                hadPatchFailures = patchResult.hadPatchFailures
                            )
                            if (resolvedItem.signatureWorkflow.enabled) {
                                injectSourceSignatureIntoPatchedOutput(
                                    requireNotNull(signatureMetadataSource),
                                    output,
                                    itemIndex
                                )
                            }
                            val canRememberSignatureWorkflow =
                                resolvedItem.signatureWorkflow.remembered &&
                                    (resolvedItem.signatureWorkflow.enabled ||
                                        hasOriginalSignatureMetadata(resolvedItem))
                            resolvedItem = resolvedItem.copy(
                                signatureWorkflow = resolvedItem.signatureWorkflow.copy(
                                    remembered = canRememberSignatureWorkflow,
                                    injected = resolvedItem.signatureWorkflow.enabled
                                )
                            )
                            val persistImmediately =
                                shouldPersistBatchOutputImmediately(initial.scheduled)
                            var saveError: String? = null
                            val persistedItem = if (persistImmediately) {
                                try {
                                    persistPatchedItem(resolvedItem, output)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    Log.e(
                                        TAG,
                                        "Failed to save automatically repatched APK for ${resolvedItem.packageName}",
                                        error
                                    )
                                    saveError = error.message ?: "Unable to save the patched APK"
                                    null
                                }
                            } else {
                                null
                            } ?: run {
                                keepOutput = true
                                PersistedBatchPatchedItem(
                                    file = output,
                                    repatchSourcePath = resolvedItem.repatchSourcePath,
                                    sourceEntryKey = resolvedItem.sourceEntryKey
                                )
                            }
                            val savedForLater = persistImmediately && saveError == null
                            updateItem(itemIndex) {
                                it.copy(
                                    state = BatchItemState.SUCCEEDED,
                                    version = resolvedItem.version,
                                    versionCode = resolvedItem.versionCode,
                                    selectionPayload = if (savedForLater) {
                                        persistedItem.selectionPayload
                                    } else {
                                        resolvedItem.selectionPayload
                                    },
                                    savedOutput = persistedItem.savedOutput,
                                    repatchSourcePath = persistedItem.repatchSourcePath,
                                    sourceEntryKey = persistedItem.sourceEntryKey,
                                    patchedFile = persistedItem.file,
                                    savedForLater = savedForLater,
                                    signatureWorkflow = resolvedItem.signatureWorkflow,
                                    hadPatchFailures = resolvedItem.hadPatchFailures,
                                    patchWarnings = patchResult.patchWarnings,
                                    message = saveError
                                )
                            }
                            keepRepatchSource = !savedForLater
                        } else {
                            updateItem(itemIndex) {
                                it.copy(
                                    state = BatchItemState.FAILED,
                                    message = it.message ?: "Patching failed"
                                )
                            }
                        }
                    } finally {
                        // WorkManager can report cancellation while the worker is still publishing files.
                        withContext(NonCancellable + Dispatchers.IO) {
                            fun cleanup() {
                                signatureMetadataSource?.delete()
                                output.patchedSelectionFile().delete()
                                if (!keepOutput) output.delete()
                                if (!keepRepatchSource) fs.deleteRepatchInputStagingFile(repatchSourcePath)
                            }
                            // Only a definitive rejection excludes a worker writing these unique paths.
                            if (enqueueRejected) cleanup() else PatcherWorkspaceGate.withWorkspace { cleanup() }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    updateItem(itemIndex) {
                        it.copy(
                            state = BatchItemState.FAILED,
                            message = error.message ?: "Patching failed"
                        )
                    }
                }
            }

            // Close per-app install admission before waiting, so queue completion cannot race
            // a new installation. Keep the execution lease until both operations finish.
            val pendingInstall = synchronized(this) {
                mutableState.update { current ->
                    current?.takeIf { it.phase == BatchPhase.RUNNING }?.copy(
                        phase = BatchPhase.INSTALLING,
                        activeIndex = current.activeInstallKey?.let { key ->
                            current.items.indexOfFirst { it.key == key }
                        },
                        detail = null
                    ) ?: current
                }
                installJob
            }
            pendingInstall?.join()
            val afterPatch = mutableState.value ?: return
            val installAll = afterPatch.policy == BatchInstallPolicy.INSTALL_AFTER
            if (
                installAll &&
                shouldUseConfiguredInstallerWithoutPrompt(
                    prefs.chooseInstallerPerInstall.get()
                )
            ) {
                installAllItems(afterPatch)
            } else {
                finish(
                    afterPatch.copy(
                        phase = BatchPhase.FINISHED,
                        activeIndex = null,
                        activeInstallKey = null,
                        progress = 1f,
                        detail = null
                    )
                )
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { installJob?.cancelAndJoin() }
            if (mutableState.value?.phase == BatchPhase.INSTALLING) {
                finishInterruptedInstall(cancelled)
            } else {
                mutableState.update { current ->
                    if (current?.phase == BatchPhase.CANCELLING) current else current?.cancelledResult()
                }
            }
            throw cancelled
        }
    }

    private suspend fun hasOriginalSignatureMetadata(item: BatchPatchItem): Boolean {
        val source = item.repatchSourcePath?.let { SharedApkFiles.resolve(File(it)) }?.takeIf(File::isFile) ?: return false
        return try {
            signatureMetadataInjector.analyzeSignatureSource(source)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun injectSourceSignatureIntoPatchedOutput(
        source: File,
        output: File,
        itemIndex: Int
    ) {
        updateItem(itemIndex) {
            it.copy(signatureInjection = SignatureMetadataWorkflowProgress(
                running = true,
                logSessionId = it.signatureInjection.logSessionId + 1L
            ))
        }
        appendSignatureInjectionLog(itemIndex, "Started signature metadata injection")
        try {
            check(source.isFile && source.length() > 0L) {
                app.getString(R.string.patcher_signature_workflow_source_missing)
            }
            check(output.isFile && output.length() > 0L) {
                app.getString(R.string.patcher_signature_workflow_output_missing)
            }
            appendSignatureInjectionLog(itemIndex, "Using original signature metadata cached before patching")
            val outputDirectory = requireNotNull(output.absoluteFile.parentFile)
            val injected = outputDirectory.resolve(
                ".${output.nameWithoutExtension}-signature-${UUID.randomUUID()}.apk"
            )
            val backup = outputDirectory.resolve(
                ".${output.nameWithoutExtension}-before-signature-${UUID.randomUUID()}.apk"
            )
            try {
                CacheCleanupGuard.withCacheInUse {
                    signatureMetadataInjector.inject(
                        signatureSource = source,
                        targetApk = output,
                        outputApk = injected,
                        mode = SignatureMetadataInjectionMode.REPLACE_EXISTING,
                        signingMode = SignatureMetadataSigningMode.APPLY_SUPPLIED_SIGNATURE,
                        onProgress = { progress ->
                            updateItem(itemIndex) {
                                it.copy(signatureInjection = it.signatureInjection.copy(stage = progress.stage))
                            }
                        },
                        onLog = { message -> appendSignatureInjectionLog(itemIndex, message) }
                    )
                    withContext(Dispatchers.IO) {
                        Files.copy(output.toPath(), backup.toPath())
                        try {
                            Files.move(
                                injected.toPath(),
                                output.toPath(),
                                StandardCopyOption.REPLACE_EXISTING
                            )
                            backup.delete()
                        } catch (error: Exception) {
                            Files.copy(
                                backup.toPath(),
                                output.toPath(),
                                StandardCopyOption.REPLACE_EXISTING
                            )
                            backup.delete()
                            throw error
                        }
                    }
                }
            } finally {
                injected.delete()
            }
            updateItem(itemIndex) {
                it.copy(signatureInjection = it.signatureInjection.copy(completed = true))
            }
            appendSignatureInjectionLog(itemIndex, "Signature metadata injection complete")
        } catch (cancelled: CancellationException) {
            updateItem(itemIndex) {
                it.copy(signatureInjection = it.signatureInjection.copy(
                    error = app.getString(R.string.tools_signature_metadata_injector_cancelled)
                ))
            }
            appendSignatureInjectionLog(itemIndex, "Signature metadata injection cancelled")
            throw cancelled
        } catch (error: Exception) {
            updateItem(itemIndex) {
                it.copy(signatureInjection = it.signatureInjection.copy(
                    error = error.message ?: app.getString(R.string.tools_signature_metadata_injector_failed)
                ))
            }
            appendSignatureInjectionLog(itemIndex, "Signature metadata injection failed: ${error.message}")
            throw error
        } finally {
            updateItem(itemIndex) {
                it.copy(signatureInjection = it.signatureInjection.copy(running = false))
            }
        }
    }

    private fun appendSignatureInjectionLog(itemIndex: Int, message: String) {
        mutableState.update { state ->
            state?.copy(
                detail = message.takeLast(180),
                items = state.items.mapIndexed { index, item ->
                    if (index != itemIndex) item else item.copy(
                        signatureInjection = item.signatureInjection.appendLog(message),
                        logLines = (item.logLines + "[INFO]: Signature metadata: ${message.take(8_000)}")
                            .takeLast(MAX_LOG_LINES)
                    )
                }
            )
        }
    }

    private suspend fun runPatcher(
        item: BatchPatchItem,
        output: File,
        itemIndex: Int,
        queueIndex: Int,
        queueSize: Int,
        signatureMetadataSource: File?,
        onEnqueueRejected: () -> Unit
    ): BatchPatchWorkerResult {
        if (!item.state.isRunnable || item.selection.requiresBatchApk(item.apkRequiredPatchKeys)) {
            return BatchPatchWorkerResult(succeeded = false)
        }
        val input = item.input ?: return BatchPatchWorkerResult(succeeded = false)
        val backgroundExecution = mutableState.value?.scheduled == true
        val skipSigning = prefs.skipApkSigning.get()
        val bundleType = patchBundleRepository.selectionBundleType(item.selection)
        val preserveSplitApks = bundleType == PatchBundleType.RESEAM
        val patchLabels = if (bundleType == PatchBundleType.MORPHE) {
            item.selection.morpheStepLabels(patchBundleRepository.allBundlesInfoFlow.first())
        } else emptyMap()
        val progressSteps = PatcherViewModel.generateSteps(
            app, input, item.selection,
            splitStepActive = false,
            skipApkSigning = skipSigning,
            injectSignatureMetadata = item.signatureWorkflow.enabled,
            preserveSplitApks = preserveSplitApks,
            patchLabels = patchLabels
        ).toMutableStateList()
        val progressLock = Any()
        val visualProgress = PatcherProgressTracker(
            steps = progressSteps,
            stepSubSteps = mutableMapOf<StepId, SnapshotStateList<StepDetail>>(),
            isMorpheSelection = {
                mutableState.value?.items?.getOrNull(itemIndex)?.patcherSessionInfo?.bundleType
                    ?.let { it == PatchBundleType.MORPHE.name }
                    ?: item.patcherEngine?.contains("Morphe", ignoreCase = true) == true
            },
            onSplitStepRequired = {
                val splitStep = PatcherViewModel.generateSteps(
                    app, input, item.selection, splitStepActive = true,
                    skipApkSigning = skipSigning,
                    injectSignatureMetadata = item.signatureWorkflow.enabled,
                    preserveSplitApks = preserveSplitApks,
                    patchLabels = patchLabels
                ).first { it.id == StepId.PrepareSplitApk }
                val loadIndex = progressSteps.indexOfFirst { it.id == StepId.LoadPatches }
                val insertIndex = if (loadIndex >= 0) {
                    loadIndex
                } else {
                    progressSteps.indexOfFirst { it.id == StepId.ReadAPK }
                        .takeIf { it >= 0 } ?: progressSteps.size
                }
                progressSteps.add(insertIndex, splitStep)
            }
        )
        visualProgress.markInitialStepRunning()
        output.parentFile?.mkdirs()
        val logger = object : Logger() {
            override fun log(level: LogLevel, message: String) {
                if (level.ordinal < LogLevel.INFO.ordinal) return
                val line = "[${level.name}]: $message"
                val retainInLog = !isVerbosePatcherExportLog(level, message)
                mutableState.update { state ->
                    state?.copy(
                        detail = message.takeLast(180),
                        items = state.items.mapIndexed { index, currentItem ->
                            if (index != itemIndex) {
                                currentItem
                            } else {
                                currentItem.copy(
                                    patcherSessionInfo =
                                        currentItem.patcherSessionInfo.updatedFromLog(message),
                                    logLines = if (retainInLog) {
                                        (currentItem.logLines + line).takeLast(MAX_LOG_LINES)
                                    } else {
                                        currentItem.logLines
                                    }
                                )
                            }
                        }
                    )
                }
            }
        }
        // A cancelled worker can finish unwinding after its queue entry has been retried.
        // Keep its callback local; publish only with this worker's confirmed success.
        val report = AtomicReference(PatchRunWarnings())
        val args = PatcherWorker.Args(
            input = input,
            output = output.path,
            selectedPatches = item.selection,
            options = item.options,
            skipApkSigning = skipSigning,
            logger = logger,
            onPatchWarnings = report::set,
            preparedInput = null,
            splitSelection = null,
            signatureMetadataOutput = signatureMetadataSource?.path,
            handleStartActivityRequest = { _, intent ->
                if (allowsInteractiveBatchActivity(mutableState.value?.scheduled == true)) {
                    requestActivityResult(intent)
                } else {
                    ActivityResult(Activity.RESULT_CANCELED, null)
                }
            },
            setInputFile = { _, _, _ -> },
            queuePosition = queueIndex + 1,
            queueSize = queueSize,
            appName = item.appName,
            allowBackgroundExecution = backgroundExecution,
            onEvent = { update ->
                synchronized(progressLock) {
                    val current = update.notificationProgressCurrent
                    val max = update.notificationProgressMax
                    visualProgress.applyPatchExecutionOrder(update.patchExecutionOrder)
                    update.event?.let(visualProgress::processProgressEventLocked)
                    val progressSnapshot = visualProgress.snapshot()
                    mutableState.update { state ->
                        state?.copy(
                            items = state.items.mapIndexed { index, currentItem ->
                                if (index != itemIndex) {
                                    currentItem
                                } else {
                                    currentItem.copy(
                                        patcherProgress = progressSnapshot,
                                        progressEvents = update.event?.let { event ->
                                            (currentItem.progressEvents + event)
                                                .takeLast(MAX_PROGRESS_EVENTS)
                                        } ?: currentItem.progressEvents,
                                        memoryUsageSamples = update.memoryUsage
                                            ?.takeIf { update.isMemorySample }
                                            ?.let { sample ->
                                                val normalized = sample.copy(
                                                    usedMb = sample.usedMb.coerceAtLeast(0L),
                                                    maxMb = sample.maxMb.coerceAtLeast(1L),
                                                    requestedMaxMb = sample.requestedMaxMb.coerceAtLeast(1L)
                                                )
                                                if (
                                                    currentItem.memoryUsageSamples.lastOrNull()
                                                        ?.sampledAtElapsedRealtimeMs
                                                        ?.let {
                                                            it >= normalized.sampledAtElapsedRealtimeMs
                                                        } == true
                                                ) {
                                                    currentItem.memoryUsageSamples
                                                } else {
                                                    (currentItem.memoryUsageSamples + normalized)
                                                        .takeLast(MAX_MEMORY_SAMPLES)
                                                }
                                            } ?: currentItem.memoryUsageSamples
                                    )
                                }
                            },
                            progress = if (current != null && max != null && max > 0) {
                                val itemProgress = current.toFloat() / max
                                (queueIndex + itemProgress) / queueSize.coerceAtLeast(1)
                            } else {
                                state.progress
                            }
                        )
                    }
                }
            }
        )

        if (backgroundExecution) {
            PatcherWorker.markBackgroundExecutionRequested()
        }
        val id = try {
            workerRepository.launchExpedited<PatcherWorker, PatcherWorker.Args>(
                PatcherWorker.UNIQUE_WORK_NAME,
                args
            )
        } catch (error: UniqueWorkAlreadyRunningException) {
            onEnqueueRejected()
            if (backgroundExecution) {
                PatcherWorker.clearBackgroundExecutionRequested()
            }
            throw IllegalStateException(
                app.getString(R.string.patcher_already_running),
                error
            )
        } catch (error: Throwable) {
            if (backgroundExecution) {
                PatcherWorker.clearBackgroundExecutionRequested()
            }
            throw error
        }
        return try {
            PatcherWorker.showInitialNotification(
                context = app,
                appName = item.appName,
                queuePosition = queueIndex + 1,
                queueSize = queueSize
            )
            var info: WorkInfo? = null
            while (info?.state?.isFinished != true) {
                info = withContext(Dispatchers.IO) {
                    workerRepository.workManager.getWorkInfoById(id).get()
                }
                if (info?.state?.isFinished != true) delay(250)
            }
            val succeeded =
                info.state == WorkInfo.State.SUCCEEDED && output.isFile && output.length() > 0L
            BatchPatchWorkerResult(
                succeeded = succeeded,
                inputVersionName = info.outputData
                    .getString(PatcherWorker.INPUT_VERSION_NAME_KEY)
                    ?.takeIf(String::isNotBlank),
                inputVersionCode = if (
                    info.outputData.keyValueMap.containsKey(PatcherWorker.INPUT_VERSION_CODE_KEY)
                ) {
                    info.outputData.getLong(PatcherWorker.INPUT_VERSION_CODE_KEY, 0L)
                } else {
                    null
                },
                repatchSourcePath = info.outputData
                    .getString(PatcherWorker.REPATCH_SOURCE_PATH_KEY)
                    ?.takeIf(String::isNotBlank),
                hadPatchFailures = info.outputData
                    .getIntArray(PatcherWorker.FAILED_PATCH_INDEXES_KEY)
                    ?.isNotEmpty() == true,
                patchWarnings = report.get()
            )
        } catch (error: Throwable) {
            // The observer owns the exact ID, even if cancellation raced enqueue completion.
            if (workerRepository.cancelUniqueWork(PatcherWorker.UNIQUE_WORK_NAME, expectedId = id)) {
                PatcherWorker.clearNotification(app)
            }
            throw error
        } finally {
            if (backgroundExecution) {
                PatcherWorker.clearBackgroundExecutionRequested()
            }
        }
    }

    private suspend fun requestActivityResult(intent: Intent): ActivityResult {
        val completion = CompletableDeferred<ActivityResult>()
        val cancelledResult = ActivityResult(Activity.RESULT_CANCELED, null)
        return awaitBatchRequest(
            timeoutMs = INTERACTIVE_ACTIVITY_TIMEOUT_MS,
            completion = completion,
            timeoutResult = cancelledResult
        ) {
            activityRequestChannel.send(
                BatchActivityRequest(
                    requestId = UUID.randomUUID().toString(),
                    intent = intent,
                    completion = completion
                )
            )
        }
    }

    private suspend fun requestFallbackInstall(
        failureMessage: String,
        fallbackLabel: String
    ): Boolean {
        val completion = CompletableDeferred<Boolean>()
        return awaitBatchRequest(
            timeoutMs = INTERACTIVE_ACTIVITY_TIMEOUT_MS,
            completion = completion,
            timeoutResult = false
        ) {
            fallbackInstallRequestChannel.send(
                BatchFallbackInstallRequest(
                    failureMessage = failureMessage,
                    fallbackLabel = fallbackLabel,
                    completion = completion
                )
            )
        }
    }

    private suspend fun persistPatchedItem(
        item: BatchPatchItem,
        output: File
    ): PersistedBatchPatchedItem {
        val info = pm.getPackageInfo(output)
        val version = info?.versionName?.takeIf(String::isNotBlank)
            ?: item.version
            ?: "unknown"
        val finalPackageName = info?.packageName ?: item.packageName
        return withSavedAppMutation(item.sourceEntryKey ?: finalPackageName, finalPackageName) {
            persistPatchedItemLocked(item, output, finalPackageName, version, info?.versionCodeFor(version))
        }
    }

    private suspend fun persistPatchedItemLocked(
        item: BatchPatchItem,
        output: File,
        finalPackageName: String,
        version: String,
        versionCode: Long?
    ): PersistedBatchPatchedItem {
        val selectionPayload = persistedSelectionPayload(item, output)
        val identity = buildSavedAppVariantIdentity(
            version,
            selectionPayload,
            item.selection,
            item.useMount
        )
        val batch = mutableState.value?.resultForSaveAndLeave()
        // Automatic repatching updates its source entry even when manual saves keep variants.
        val overwriteDisabled = batch?.scheduled != true &&
            prefs.enableSavedApps.get() && prefs.disableSavedAppOverwrite.get()
        val sourceEntry = item.sourceEntryKey?.let { installedAppRepository.get(it) }
        val retainedEntry = if (overwriteDisabled) null else {
            installedAppRepository.retainedCopyAfterUninstall(installedAppRepository.get(finalPackageName))
        }
        val automaticSourceIdentity = sourceEntry
            ?.takeIf { batch?.scheduled == true }
            ?.let { savedVariantIdentity(it) }
        val sourceSavedEntry = sourceEntry
            // The same app queued with several bundle sets shares one source entry; each output
            // then keeps its own saved entry instead of replacing that source in turn.
            ?.takeUnless { sharesBatchSourceEntry(batch?.items.orEmpty(), item) }
            ?.takeIf { sourceEntry ->
                (sourceEntry.installType == InstallType.SAVED ||
                    sourceEntry.currentPackageName == retainedEntry?.currentPackageName) &&
                    (
                        isSavedAppEntryForPackage(
                            sourceEntry.currentPackageName,
                            finalPackageName
                        ) ||
                            sourceEntry.originalPackageName == item.packageName ||
                            sourceEntry.originalPackageName == finalPackageName
                    )
            }
        val replacementSourceSavedEntry = sourceSavedEntry
            ?.takeUnless { overwriteDisabled }
        val matchingEntryKey = if (overwriteDisabled) {
            null
        } else {
            val candidates = (installedAppRepository.getByInstallType(InstallType.SAVED)
                .filter { isSavedAppEntryForPackage(it.currentPackageName, finalPackageName) } + listOfNotNull(retainedEntry))
                .sortedByDescending { it.createdAt }
            val configuration = buildSavedAppVariantIdentity(
                version, selectionPayload, item.selection, item.useMount, includeVersions = false
            )
            replacementSourceSavedEntry?.currentPackageName
                ?: candidates.firstOrNull {
                    savedVariantIdentity(it) in setOfNotNull(identity, automaticSourceIdentity) &&
                        installedAppRepository.savedApkMatchesPackage(it, finalPackageName)
                }?.currentPackageName
                ?: findSavedEntryWithMatchingConfiguration(item, candidates, finalPackageName, configuration)
                    ?.currentPackageName
        }
        val candidateEntryKey = selectBatchSavedEntryKey(
            packageName = finalPackageName,
            variantIdentity = identity,
            overwriteDisabled = overwriteDisabled,
            matchingEntryKey = matchingEntryKey,
            uniqueSuffix = UUID.randomUUID().toString().replace("-", "").take(8)
        )
        val savedEntryKey = matchingEntryKey
            ?: installedAppRepository.availableSavedEntryKey(candidateEntryKey)
        val replacedSavedEntry = replacementSourceSavedEntry
            ?: matchingEntryKey?.let { installedAppRepository.get(it) }
        // Bind the private patch output, not a later read of the reusable saved path.
        val outputHash = withContext(Dispatchers.IO) {
            checkNotNull(output.sha256OrNull()) { "Patched APK is unavailable" }
        }
        val savedOutput = fs.getPatchedAppFile(savedEntryKey, version)
        val copiedOutput = output.absolutePath != savedOutput.absolutePath
        publishBatchApk(installedAppRepository.patchedAppFilesMutex, output, savedOutput) {
            installedAppRepository.addOrUpdate(
                currentPackageName = savedEntryKey,
                originalPackageName = item.packageName,
                version = version,
                installType = InstallType.SAVED,
                patchSelection = item.selection,
                selectionPayload = selectionPayload,
                useMount = item.useMount,
                resetCreatedAt = true,
                repatchSourcePath = item.repatchSourcePath,
                updateRepatchSource = true,
                versionCode = versionCode,
                updateVersionCode = true
            )
        }
        installedAppRepository.pruneRepatchInputs()

        val persistedSavedEntry = installedAppRepository.get(savedEntryKey)
        val sourceSavedEntryHasRetainedRepatchInput = sourceSavedEntry
            ?.repatchSourcePath
            ?.takeIf(String::isNotBlank)
            ?.let(::File)
            ?.isFile == true
        val persistedSavedEntryHasRetainedRepatchInput = persistedSavedEntry
            ?.repatchSourcePath
            ?.takeIf(String::isNotBlank)
            ?.let(::File)
            ?.isFile == true
        val preserveSourceSavedEntry =
            sourceSavedEntry?.currentPackageName != savedEntryKey &&
                sourceSavedEntryHasRetainedRepatchInput &&
                !persistedSavedEntryHasRetainedRepatchInput
        if (preserveSourceSavedEntry) {
            Log.w(
                TAG,
                "Keeping saved entry ${sourceSavedEntry.currentPackageName} because its Repatch input was not retained for $savedEntryKey"
            )
        }
        var sourceMigrationSucceeded = true
        sourceSavedEntry
            ?.takeUnless { preserveSourceSavedEntry }
            ?.let { sourceEntry ->
                sourceMigrationSucceeded = runPostCommitStep(
                    "Failed to migrate automatic patch target from ${sourceEntry.currentPackageName} to $savedEntryKey"
                ) {
                    installedAppRepository.migrateAutoPatchTarget(
                        sourceEntry.currentPackageName,
                        savedEntryKey
                    )
                }
            }
        replacedSavedEntry
            ?.takeUnless { preserveSourceSavedEntry && it == sourceSavedEntry }
            ?.takeIf { canDeleteReplacedSavedEntry(sourceMigrationSucceeded) }
            ?.let { sourceEntry ->
                runPostCommitStep(
                    "Failed to clean up replaced saved entry ${sourceEntry.currentPackageName}"
                ) {
                    if (sourceEntry.currentPackageName != savedEntryKey) {
                        installedAppRepository.delete(sourceEntry)
                    }
                    if (
                        sourceEntry.currentPackageName != savedEntryKey ||
                        sourceEntry.version != version
                    ) {
                        fs.getPatchedAppFile(
                            sourceEntry.currentPackageName,
                            sourceEntry.version
                        ).takeIf { oldFile ->
                            oldFile.exists() &&
                                !oldFile.absolutePath.equals(
                                    savedOutput.absolutePath,
                                    ignoreCase = true
                                )
                        }?.let { oldFile ->
                            check(oldFile.delete() || !oldFile.exists()) {
                                "The replaced saved APK could not be removed"
                            }
                        }
                    }
                }
            }
        runPostCommitStep("Failed to prune retained original APKs") {
            installedAppRepository.pruneRetainedOriginals()
        }
        val retainedSourceOwner = sourceSavedEntry
            ?.takeIf { preserveSourceSavedEntry }
            ?: persistedSavedEntry
        if (copiedOutput) {
            runPostCommitStep("Failed to remove the temporary batch patched APK") {
                fs.deleteTemporaryBatchPatchOutput(output)
            }
        }
        return PersistedBatchPatchedItem(
            file = savedOutput,
            repatchSourcePath = retainedSourceOwner?.repatchSourcePath,
            sourceEntryKey = retainedSourceOwner?.currentPackageName ?: savedEntryKey,
            selectionPayload = selectionPayload,
            savedOutput = persistedSavedEntry?.let { row ->
                BatchSavedOutput(
                    entryKey = savedEntryKey,
                    packageName = finalPackageName,
                    version = version,
                    versionCode = versionCode,
                    createdAt = row.createdAt,
                    sha256 = outputHash,
                    repatchSourcePath = row.repatchSourcePath
                )
            }
        )
    }

    suspend fun saveForLater(key: String): Boolean = saveResult(key)

    suspend fun saveAllForLater(): Boolean = saveResult(null)

    private suspend fun saveResult(key: String?): Boolean {
        val claim = synchronized(this) {
            if (closed.get() || cancellation != null || installJob?.isActive == true) return false
            executionGate.claimResultSave(executionOwner, mutableState, key, liveScheduledExecution) ?: return false
        }
        return try {
            claim.persist(::saveAndPersistResult)
        } finally {
            // Shutdown can race a cancelled save that would otherwise retain the retry lease.
            if (closed.get()) releaseExecution()
        }
    }

    private suspend fun saveAndPersistResult(keys: Set<String>): Boolean {
        var allSaved = true
        keys.forEach { key ->
            val currentItem = mutableState.value?.resultForSaveAndLeave()?.items
                ?.firstOrNull { it.key == key }
                ?: return@forEach
            if (!currentItem.needsSaveBeforeLeaving) return@forEach
            val sourceFile = currentItem.patchedFile?.takeIf(File::isFile)
            if (sourceFile == null) {
                allSaved = false
                return@forEach
            }
            try {
                val persistedItem = persistPatchedItem(currentItem, sourceFile)
                updateSavedItem(key) {
                    it.copy(
                        patchedFile = persistedItem.file,
                        repatchSourcePath = persistedItem.repatchSourcePath,
                        sourceEntryKey = persistedItem.sourceEntryKey,
                        savedForLater = true,
                        selectionPayload = persistedItem.selectionPayload,
                        savedOutput = persistedItem.savedOutput,
                        message = null
                    )
                }
                fs.deleteRepatchInputStagingFile(currentItem.repatchSourcePath)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                allSaved = false
                Log.e(TAG, "Failed to save batch patched APK for ${currentItem.packageName}", error)
                updateSavedItem(key) {
                    it.copy(message = error.message ?: "Unable to save the patched APK")
                }
            }
        }
        mutableState.value?.resultForSaveAndLeave()?.let { persistResult(it) }
        return allSaved
    }

    fun discardUnsavedPatchedFiles() {
        val snapshot = mutableState.value ?: return
        snapshot.unsavedPatchedItems.forEach { item ->
            item.patchedFile?.takeIf(File::isFile)?.delete()
            fs.deleteRepatchInputStagingFile(item.repatchSourcePath)
        }
        mutableState.update { current ->
            current?.copy(
                items = current.items.map { item ->
                    if (item.needsSaveBeforeLeaving) {
                        item.copy(
                            patchedFile = null,
                            repatchSourcePath = null,
                            saving = false
                        )
                    } else {
                        item.copy(saving = false)
                    }
                }
            )
        }
    }

    fun setPolicy(policy: BatchInstallPolicy) {
        mutableState.update { it?.copy(policy = policy) }
    }

    fun toggleExcluded(key: String) {
        mutableState.update { state ->
            if (state?.phase != BatchPhase.PREFLIGHT) return@update state
            state?.copy(items = state.items.map { item ->
                if (item.key != key) item
                else if (item.state == BatchItemState.EXCLUDED) {
                    item.copy(
                        state = item.restoreState ?: BatchItemState.READY,
                        restoreState = null
                    )
                } else if (item.state == BatchItemState.READY || item.state.needsAttention) {
                    item.copy(state = BatchItemState.EXCLUDED, restoreState = item.state)
                } else item
            })
        }
    }

    fun forceVersion(key: String) {
        mutableState.update { state ->
            if (state?.phase != BatchPhase.PREFLIGHT) return@update state
            state?.copy(items = state.items.map { item ->
                if (item.key == key) item.withVersionOverride() else item
            })
        }
    }

    @Synchronized
    fun updateConfiguration(
        key: String,
        selection: app.universal.patch.manager.util.PatchSelection,
        options: app.universal.patch.manager.util.Options,
        followsDefaults: Boolean,
        pendingOptions: PatchProfilePayload?,
        reviewed: BatchPatchReview?,
        allowUniversal: Boolean,
    ) {
        val normalizedSelection = selection.filterValues { it.isNotEmpty() }
        mutableState.update { state ->
            if (state?.phase != BatchPhase.PREFLIGHT) return@update state
            state.copy(items = state.items.map { item ->
                if (item.key != key || !item.canEditPatches || item.patchReview !== reviewed) item
                else item.withPickerConfiguration(normalizedSelection, options, followsDefaults, pendingOptions,
                    reviewed, allowUniversal)
            })
        }
        reconcileOptionInputs()
    }

    @Synchronized
    private fun reconcileOptionInputs() {
        if (!closed.get()) optionInputs.reconcileBatchInputs(mutableState.value, patchOptionInputManager::pendingInputsIn)
    }

    suspend fun attachApk(target: BatchPatchItem, file: File): BatchPatchItem? =
        attach(target) { resolver.reattach(target, file) }

    suspend fun attachSource(target: BatchPatchItem, input: app.universal.patch.manager.ui.model.SelectedApp): BatchPatchItem? =
        attach(target) { resolver.reattach(target, input).takeIf { it.acceptsAttachment(input) } }

    private suspend fun attach(target: BatchPatchItem, resolve: suspend () -> BatchPatchItem?): BatchPatchItem? {
        val initial = mutableState.value ?: return null
        if (initial.phase != BatchPhase.PREFLIGHT || !target.canAttachInput || initial.items.none { it === target }) return null
        return resolve()?.takeIf { replacePreflightAttachment(target, it) }
    }

    internal fun replacePreflightAttachment(target: BatchPatchItem, replacement: BatchPatchItem): Boolean {
        while (true) {
            val current = mutableState.value ?: return false
            val next = current.withResolvedAttachment(target, replacement) ?: return false
            if (mutableState.compareAndSet(current, next)) {
                reconcileOptionInputs()
                return true
            }
        }
    }

    @Synchronized
    fun installAll(forceShizuku: Boolean = false) {
        val snapshot = mutableState.value ?: return
        if (snapshot.phase != BatchPhase.FINISHED || installJob?.isActive == true) return
        if (
            !forceShizuku &&
            !shouldUseConfiguredInstallerWithoutPrompt(
                prefs.chooseInstallerPerInstall.getBlocking()
            )
        ) return
        val keys = snapshot.patchedItems
            .filter { it.installOutcome != BatchInstallOutcome.INSTALLED }
            .map { it.key }
        if (keys.isEmpty() || !tryAcquireExecution()) return
        mutableState.value = snapshot.copy(
            phase = BatchPhase.INSTALLING,
            items = snapshot.items.map { item ->
                item.copy(installing = item.key in keys)
            }
        )
        installJob = launchInstall {
            installAllItems(forceShizuku = forceShizuku)
        }
    }

    private suspend fun installAllItems(
        initial: BatchRunState? = null,
        forceShizuku: Boolean = false
    ) {
        val snapshot = initial ?: mutableState.value ?: return
        val keys = snapshot.patchedItems
            .filter { it.installOutcome != BatchInstallOutcome.INSTALLED }
            .map { it.key }
        synchronized(this) {
            if (cancellation != null) return
            mutableState.value = snapshot.copy(
                phase = BatchPhase.INSTALLING,
                activeIndex = null,
                detail = null,
                items = snapshot.items.map { item ->
                    item.copy(installing = item.key in keys)
                }
            )
        }
        for (key in keys) {
            installOne(key, forceShizuku = forceShizuku)
        }
        val finished = mutableState.value?.copy(
            phase = BatchPhase.FINISHED,
            activeIndex = null,
            activeInstallKey = null,
            detail = null,
            items = mutableState.value?.items.orEmpty().map { it.copy(installing = false) }
        ) ?: return
        finish(finished)
    }

    @Synchronized
    fun install(
        key: String,
        installerToken: InstallerManager.Token? = null
    ) {
        val snapshot = mutableState.value ?: return
        val item = snapshot.items.firstOrNull { it.key == key } ?: return
        if (
            !snapshot.canInstallBatchItem(item) ||
            installJob?.isActive == true ||
            !tryAcquireExecution()
        ) return
        val whilePatching = snapshot.phase == BatchPhase.RUNNING
        mutableState.update { current ->
            current?.copy(
                phase = if (whilePatching) current.phase else BatchPhase.INSTALLING,
                activeIndex = if (whilePatching) current.activeIndex
                    else current.items.indexOfFirst { it.key == key },
                activeInstallKey = key,
                items = current.items.map {
                    if (it.key == key) it.copy(installing = true) else it
                }
            )
        }
        installJob = launchInstall(
            concurrentKey = key.takeIf { whilePatching }
        ) {
            installOne(key, installerToken = installerToken)
            if (!whilePatching) {
                val current = mutableState.value ?: return@launchInstall
                finish(current.copy(
                    phase = BatchPhase.FINISHED,
                    activeIndex = null,
                    activeInstallKey = null,
                    detail = null,
                    items = current.items.map { it.copy(installing = false) }
                ))
            }
        }
    }

    private fun launchInstall(
        concurrentKey: String? = null,
        block: suspend () -> Unit
    ): Job = scope.launch {
        suspend fun interrupted(error: Throwable) {
            if (concurrentKey == null) {
                finishInterruptedInstall(error)
            } else {
                withContext(NonCancellable) {
                    val message = if (error is CancellationException) {
                        app.getString(R.string.installer_hint_aborted)
                    } else {
                        error.message?.takeIf(String::isNotBlank)
                            ?: app.getString(R.string.installer_hint_aborted)
                    }
                    mutableState.update { current ->
                        current?.let {
                            interruptBatchItemInstall(it, concurrentKey, message)
                        }
                    }
                }
            }
        }
        try {
            block()
        } catch (cancelled: CancellationException) {
            interrupted(cancelled)
            throw cancelled
        } catch (error: Throwable) {
            Log.e(TAG, "Batch installation stopped unexpectedly", error)
            interrupted(error)
        } finally {
            mutableState.update { current ->
                current?.copy(activeInstallKey = null)
            }
        }
    }

    private fun startInstallProgressToasts(mounting: Boolean) {
        if (installProgressToastJob?.isActive == true) return
        installProgressToastJob = scope.launch(Dispatchers.Main.immediate) {
            val messageRes = if (mounting) R.string.mounting_ellipsis else R.string.installing_ellipsis
            while (true) {
                installProgressToast?.cancel()
                installProgressToast = app.showInstallProgressToast(app.getString(messageRes))
                delay(INSTALL_PROGRESS_TOAST_INTERVAL_MS)
            }
        }
    }

    private fun stopInstallProgressToasts() {
        installProgressToastJob?.cancel()
        installProgressToastJob = null
        installProgressToast?.cancel()
        installProgressToast = null
    }

    private suspend fun finishInterruptedInstall(error: Throwable) {
        withContext(NonCancellable) {
            val current = mutableState.value ?: return@withContext
            if (
                current.phase == BatchPhase.CANCELLING ||
                current.phase == BatchPhase.FINISHED
            ) return@withContext

            val message = if (error is CancellationException) {
                app.getString(R.string.installer_hint_aborted)
            } else {
                error.message?.takeIf(String::isNotBlank)
                    ?: app.getString(R.string.installer_hint_aborted)
            }
            finish(finishInterruptedInstallState(current, message))
        }
    }

    private fun stockSourceCandidates(
        item: BatchPatchItem,
        packageName: String,
        sourceVersionName: String,
        sourceVersionCode: Long
    ): List<File> {
        val retainedOriginals = fs.findOriginalAppFiles(
            packageName = packageName,
            version = sourceVersionName,
            versionCode = sourceVersionCode
        )
        val repatchSource = item.repatchSourcePath?.let { SharedApkFiles.resolve(File(it)) }
        val localSource = (item.input as? SelectedApp.Local)?.file
        return (sequenceOf(repatchSource, localSource).filterNotNull() + retainedOriginals.asSequence())
            .distinctBy { it.absolutePath }
            .toList()
    }

    private fun verifiedStandaloneStockCandidates(
        item: BatchPatchItem,
        packageName: String = item.packageName
    ): List<File> {
        val sourceVersionName = item.version?.takeIf(String::isNotBlank) ?: return emptyList()
        val sourceVersionCode = item.versionCode ?: return emptyList()
        return stockSourceCandidates(item, packageName, sourceVersionName, sourceVersionCode)
            .filter { candidate ->
                if (
                    !candidate.isFile ||
                    fs.isManagedPatchedAppFile(candidate) ||
                    SplitApkPreparer.isSplitArchive(candidate)
                ) {
                    return@filter false
                }
                val info = pm.getPackageInfo(candidate, includeSigning = true)
                    ?: return@filter false
                info.packageName == packageName &&
                    info.versionName == sourceVersionName &&
                    pm.getVersionCode(info) == sourceVersionCode &&
                    info.sharedUserId == null &&
                    packageInfoIsCompleteSingleApk(info) &&
                    pm.getSignature(info) != null
            }
    }

    private suspend fun verifiedSplitStockSource(
        item: BatchPatchItem,
        installedInfo: android.content.pm.PackageInfo?,
        sourceVersionName: String,
        sourceVersionCode: Long
    ): Pair<Boolean, File?> {
        val packageStateReader = AndroidPackageStateReader(
            pm = pm,
            shell = LibsuRootShellGateway(rootInstaller)
        )
        var hasVerifiedSource = false
        for (candidate in stockSourceCandidates(item, item.packageName, sourceVersionName, sourceVersionCode)) {
            if (
                !candidate.isFile ||
                fs.isManagedPatchedAppFile(candidate) ||
                !SplitApkPreparer.isSplitArchive(candidate)
            ) {
                continue
            }

            val workspace = File(app.cacheDir, "root-stock-check-${System.nanoTime()}")
            try {
                val verifiedSet = try {
                    val extracted = SplitApkPreparer.extractEntriesForProcessing(candidate, workspace)
                        .map { it.file }
                    verifiedStockSet(extracted.map(packageStateReader::inspect))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                } ?: continue
                val base = verifiedSet.singleOrNull() ?: continue
                val baseInfo = pm.getPackageInfo(File(base.path), includeSigning = true)
                    ?: continue
                val verified = base.packageName == item.packageName &&
                    base.versionName == sourceVersionName &&
                    base.versionCode == sourceVersionCode &&
                    baseInfo.sharedUserId == null &&
                    pm.getSignature(baseInfo) != null
                if (!verified) continue
                hasVerifiedSource = true
                if (installedSignerMatchesStockSource(installedInfo, baseInfo)) {
                    return true to candidate
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { workspace.deleteRecursively() }
            }
        }
        return hasVerifiedSource to null
    }

    private suspend fun installedSignerMatchesStockSource(
        installedInfo: android.content.pm.PackageInfo?,
        stockSource: File
    ): Boolean {
        val stockArchive = pm.getPackageInfo(stockSource, includeSigning = true)
            ?: return false
        return installedSignerMatchesStockSource(installedInfo, stockArchive)
    }

    private suspend fun installedSignerMatchesStockSource(
        installedInfo: android.content.pm.PackageInfo?,
        stockArchive: android.content.pm.PackageInfo
    ): Boolean {
        val stockSigner = pm.getSignature(stockArchive)?.toByteArray()
            ?: return false
        if (installedInfo == null) return true
        val installedSigner = runCatching {
            pm.getSignature(installedInfo.packageName).toByteArray()
        }.getOrNull() ?: return false
        return installedSigner.contentEquals(stockSigner) ||
            (rootInstaller.peekRootAccess() == true && rootMountCoordinator.matchesCommittedStockSigner(
                installedInfo.packageName, android.os.Process.myUid() / 100_000, stockSigner
            ))
    }

    private fun installedPackageMatchesSourceVersion(
        installedInfo: android.content.pm.PackageInfo?,
        sourceVersionName: String,
        sourceVersionCode: Long
    ): Boolean {
        val installed = installedInfo ?: return false
        return installed.versionName == sourceVersionName &&
            pm.getVersionCode(installed) == sourceVersionCode &&
            !installed.applicationInfo?.sourceDir.isNullOrBlank()
    }

    private suspend fun patchSelectionSupportsRootMountModeOverride(
        item: BatchPatchItem
    ): Boolean {
        if (item.hadPatchFailures) return false
        val availabilityEnabled = prefs.patchAvailabilityEnabled.get()
        val removeGmsCore = installerManager.baseInstallerToken(
            installerManager.getPrimaryToken()
        ) == InstallerManager.Token.AutoSaved &&
            prefs.removeGmsCoreForPrimaryMount.get()
        if (!availabilityEnabled && !removeGmsCore) return true

        val bundles = patchBundleRepository.scopedBundleInfoFlow(
            item.packageName,
            item.version,
            item.versionCode, item.input
        ).first()
        if (item.selection.isNotEmpty() && bundles.isEmpty()) return false
        val allowUniversal = prefs.disableUniversalPatchCheck.get()
        val selectableByBundle = item.bundles.associate { it.uid to it.patchNames }
        val patchesByBundle = bundles.associate { bundle ->
            val selectable = selectableByBundle[bundle.uid].orEmpty()
            bundle.uid to bundle.forPreflight(allowUniversal, item.downloadScope).patches
                .filter { it.name in selectable }
                .associateBy { it.name }
        }
        return item.selection.isCompatibleWithInstallerRules(
            installerType = installerTypeFor(useMount = true),
            eligibleBundlePatches = patchesByBundle,
            availabilityEnabled = availabilityEnabled,
            removeGmsCore = removeGmsCore
        )
    }

    private suspend fun canSelectRootMountForPatchedOutput(
        item: BatchPatchItem,
        patchedFile: File
    ): Boolean {
        if (!patchSelectionSupportsRootMountModeOverride(item)) return false
        val patched = pm.getPackageInfo(patchedFile, includeSigning = true) ?: return false
        val patchedArtifact = runCatching {
            AndroidPackageStateReader(pm, LibsuRootShellGateway(rootInstaller)).inspect(patchedFile)
        }.getOrNull() ?: return false
        val sourceVersionName = item.version?.takeIf(String::isNotBlank) ?: return false
        val sourceVersionCode = item.versionCode ?: return false
        val installedInfo = pm.getPackageInfo(item.packageName)
        val stockCandidates = verifiedStandaloneStockCandidates(item)
        val stockSource = stockCandidates.firstOrNull {
            installedSignerMatchesStockSource(installedInfo, it)
        }
        val (hasSplitStockSource, compatibleSplitStockSource) = verifiedSplitStockSource(
            item = item,
            installedInfo = installedInfo,
            sourceVersionName = sourceVersionName,
            sourceVersionCode = sourceVersionCode
        )
        val splitStockIdentityCompatible = compatibleSplitStockSource != null
        val installedMatchesSourceVersion = installedPackageMatchesSourceVersion(
            installedInfo,
            sourceVersionName,
            sourceVersionCode
        )
        val installedHasSigningCertificate = installedInfo?.let { installed ->
            runCatching { pm.getSignature(installed.packageName) }.getOrNull() != null
        } == true
        val hasUsableStockIdentity = rootMountStockIdentityUsable(
            installedMatchesSourceVersion = installedMatchesSourceVersion,
            installedHasSigningCertificate = installedHasSigningCertificate,
            hasStockSource = stockCandidates.isNotEmpty() || hasSplitStockSource,
            stockIdentityCompatible = stockSource != null || splitStockIdentityCompatible
        )
        val installedHasSplitApks = installedInfo?.let(pm::hasSplitApks) == true
        val hasUsableSplitStockIdentity =
            installedHasSplitApks && installedMatchesSourceVersion && installedHasSigningCertificate ||
                !installedMatchesSourceVersion && splitStockIdentityCompatible
        return patchedOutputSupportsRootMount(
            patchedPackageName = patched.packageName,
            originalPackageName = item.packageName,
            patchedIsCompleteSingleApk = patchedArtifact.splitName == null && patchedArtifact.topology == "SINGLE",
            patchedIsSplitDependentBase = patchedArtifact.splitName == null && patchedArtifact.topology == "SPLIT",
            patchedHasSigningCertificate = !patchedArtifact.signerSha256.isNullOrBlank(),
            installedHasSharedUserId = installedInfo?.sharedUserId != null,
            hasUsableStockIdentity = hasUsableStockIdentity,
            hasUsableSplitStockIdentity = hasUsableSplitStockIdentity,
            patchedVersionMatchesSource = patched.versionName == sourceVersionName
        )
    }

    suspend fun supportsRootMountModeOverride(key: String): Boolean {
        val item = mutableState.value?.items?.firstOrNull { it.key == key }
            ?: return false
        val patchedFile = item.patchedFile?.takeIf(File::isFile) ?: return false
        if (!item.savedForLater) return canSelectRootMountForPatchedOutput(item, patchedFile)
        val saved = item.savedOutput ?: return false
        return withSavedAppMutation(item.sourceEntryKey ?: saved.entryKey, saved.packageName) {
            matchesSavedOutput(item, patchedFile, pm.getPackageInfo(patchedFile)) &&
                canSelectRootMountForPatchedOutput(item, patchedFile)
        }
    }

    private suspend fun installOne(
        key: String,
        forceShizuku: Boolean = false,
        installerToken: InstallerManager.Token? = null
    ) {
        val state = mutableState.value ?: return
        val index = state.items.indexOfFirst { it.key == key }
        val item = state.items.getOrNull(index) ?: return
        mutableState.update { current ->
            current?.copy(
                activeIndex = if (current.phase == BatchPhase.RUNNING) current.activeIndex else index,
                activeInstallKey = key
            )
        }
        val info = item.patchedFile?.takeIf(File::isFile)?.let(pm::getPackageInfo)
        val targetPackage = item.savedOutput?.packageName ?: info?.packageName ?: item.packageName
        // Keep the selected APK stable through activation, publication and saved-row cleanup.
        withSavedAppMutation(item.sourceEntryKey ?: targetPackage, targetPackage) {
            installOneLocked(state, index, info, forceShizuku, installerToken)
        }
    }

    private suspend fun installOneLocked(
        state: BatchRunState,
        index: Int,
        initialInfo: PackageInfo?,
        forceShizuku: Boolean = false,
        installerToken: InstallerManager.Token?
    ) {
        val item = state.items[index]
        val targetPackage = initialInfo?.packageName ?: item.packageName
        val allowAutomaticUninstall = state.scheduled &&
            forceShizuku &&
            prefs.autoPatchUninstallOnConflictWithShizuku.get()
        val file = item.patchedFile?.takeIf(File::isFile)
        // A saved file could have moved to another package while waiting for the locks.
        val patchedPackageInfo = if (item.savedForLater) file?.let(pm::getPackageInfo) else initialInfo
        if (file == null || patchedPackageInfo?.packageName != initialInfo?.packageName ||
            !matchesSavedOutput(item, file, patchedPackageInfo)
        ) {
            updateItem(index) {
                it.copy(
                    installOutcome = BatchInstallOutcome.FAILED,
                    installMessage = "Patched APK is unavailable",
                    installing = false
                )
            }
            return
        }
        currentCoroutineContext().ensureActive()
        var successfulInstallType = InstallType.DEFAULT
        var successfulCustomInstallerPackageName: String? = null

        fun recordInstalledItem(
            persistedInstalledItem: PersistedBatchPatchedItem,
            installMessage: String?,
            metadataSaved: Boolean
        ) {
            if (metadataSaved) {
                fs.deleteRepatchInputStagingFile(item.repatchSourcePath)
            }
            updateItem(index) {
                it.copy(
                    installOutcome = BatchInstallOutcome.INSTALLED,
                    installMessage = installMessage,
                    installedPackageName = targetPackage,
                    repatchSourcePath = persistedInstalledItem.repatchSourcePath,
                    sourceEntryKey = persistedInstalledItem.sourceEntryKey,
                    patchedFile = persistedInstalledItem.file,
                    savedOutput = null,
                    installing = false
                )
            }
        }

        suspend fun attemptShizukuInstall(
            installerPackageNameOverride: String?
        ): ShizukuInstaller.OperationResult =
            try {
                installerManager.installWithShizuku(
                    file,
                    targetPackage,
                    installerPackageNameOverride
                )
            } catch (error: ShizukuInstaller.InstallerOperationException) {
                ShizukuInstaller.OperationResult(
                    error.status,
                    error.message
                )
            }

        val explicitToken = when {
            installerToken != null -> installerToken
            forceShizuku -> installerManager.withPlayStoreSource(
                InstallerManager.Token.Shizuku,
                prefs.shizukuInstallAsPlayStore.get()
            )
            item.profileInstallerToken != null ->
                installerManager.withPlayStoreSource(
                    installerManager.parseToken(item.profileInstallerToken),
                    prefs.shizukuInstallAsPlayStore.get()
                )
            else -> null
        }
        val resolvedToken = explicitToken
            ?: InstallerManager.Token.AutoSaved.takeIf { item.useMount }
        val supportsRootMount = targetPackage == item.packageName
        val requestedMount = resolvedToken?.let(installerManager::baseInstallerToken) ==
            InstallerManager.Token.AutoSaved
        val crossModeMountRequested = installerToken != null && !item.useMount && requestedMount
        val supportsRootMountModeOverride = crossModeMountRequested &&
            canSelectRootMountForPatchedOutput(
                item = item,
                patchedFile = file
            )
        if (requestedMount && SplitApkPreparer.isSplitArchive(file)) {
            updateItem(index) {
                it.copy(
                    installOutcome = BatchInstallOutcome.FAILED,
                    installMessage = app.getString(R.string.root_mount_incompatible_output),
                    installedPackageName = targetPackage,
                    installing = false
                )
            }
            return
        }
        if (requestedMount && !supportsRootMount) {
            updateItem(index) {
                it.copy(
                    installOutcome = BatchInstallOutcome.FAILED,
                    installMessage = app.getString(
                        R.string.root_mount_renamed_package_not_supported
                    ),
                    installedPackageName = targetPackage,
                    installing = false
                )
            }
            return
        }
        if (crossModeMountRequested && !supportsRootMountModeOverride) {
            updateItem(index) {
                it.copy(
                    installOutcome = BatchInstallOutcome.FAILED,
                    installMessage = app.getString(R.string.root_mount_incompatible_output),
                    installedPackageName = targetPackage,
                    installing = false
                )
            }
            return
        }
        val tokenAllowed = if (resolvedToken == null) {
            true
        } else if (installerToken != null) {
            installerTokenSelectableForPatchedOutput(
                token = resolvedToken,
                useMount = item.useMount,
                supportsRootMount = supportsRootMountModeOverride
            )
        } else {
            installerTokenMatchesPatchMode(resolvedToken, item.useMount)
        }
        if (!tokenAllowed) {
            updateItem(index) {
                it.copy(
                    installOutcome = BatchInstallOutcome.FAILED,
                    installMessage = app.getString(R.string.installer_patch_mode_mismatch),
                    installedPackageName = targetPackage,
                    installing = false
                )
            }
            return
        }
        val explicitInstaller = explicitToken != null || item.useMount
        val plan = try {
            if (resolvedToken != null) {
                installerManager.resolvePlanForToken(
                    token = resolvedToken,
                    target = InstallerManager.InstallTarget.PATCHER,
                    sourceFile = file,
                    expectedPackage = targetPackage,
                    sourceLabel = item.appName,
                    allowMount = requestedMount && supportsRootMount
                )
            } else {
                installerManager.resolvePlan(
                    target = InstallerManager.InstallTarget.PATCHER,
                    sourceFile = file,
                    expectedPackage = targetPackage,
                    sourceLabel = item.appName,
                    allowMount = item.useMount && targetPackage == item.packageName
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            updateItem(index) {
                it.copy(
                    installOutcome = BatchInstallOutcome.FAILED,
                    installMessage = error.message ?: "Unable to prepare installer",
                    installedPackageName = targetPackage,
                    installing = false
                )
            }
            return
        }
        if (plan == null) {
            updateItem(index) {
                it.copy(
                    installOutcome = BatchInstallOutcome.FAILED,
                    installMessage = "The selected installer is unavailable",
                    installedPackageName = targetPackage,
                    installing = false
                )
            }
            return
        }

        var installed = false
        var result: String? = null

        if (plan !is InstallerManager.InstallPlan.Internal) {
            startInstallProgressToasts(plan is InstallerManager.InstallPlan.Mount)
        }
        val attempt = try {
            when (plan) {
                    is InstallerManager.InstallPlan.Internal -> {
                        when (
                            val install = sessionInstaller.install(
                                file,
                                targetPackage
                            ) { startInstallProgressToasts(mounting = false) }
                        ) {
                            InstallResult.Success -> {
                                successfulInstallType = InstallType.DEFAULT
                                BatchInstallAttempt()
                            }
                            is InstallResult.Conflict -> BatchInstallAttempt(
                                installerManager.formatFailureHint(PackageInstaller.STATUS_FAILURE_CONFLICT, install.message, targetPackage)
                            )
                            is InstallResult.Failure -> BatchInstallAttempt(
                                install.message ?: "Install failed"
                            )
                        }
                    }

                    is InstallerManager.InstallPlan.Shizuku -> {
                        var operation = attemptShizukuInstall(
                            plan.installerPackageNameOverride
                        )
                        var automaticUninstallBlockedMessage: String? = null
                        if (
                            operation.status != PackageInstaller.STATUS_SUCCESS &&
                            allowAutomaticUninstall &&
                            installerManager.apkSignatureChecksEnabled &&
                            installerManager.isSignatureMismatch(operation.message)
                        ) {
                            val installedPackageInfo = pm.getPackageInfo(targetPackage)
                            val downgradeWouldOccur = installedPackageInfo != null &&
                                patchedPackageInfo != null &&
                                pm.getVersionCode(patchedPackageInfo) <
                                pm.getVersionCode(installedPackageInfo)
                            val retained = installerManager.retainedPackageHint(targetPackage)
                            if (retained != null) {
                                automaticUninstallBlockedMessage = retained
                            } else if (downgradeWouldOccur) {
                                automaticUninstallBlockedMessage = app.getString(
                                    R.string.auto_patch_shizuku_downgrade_blocked
                                )
                            } else {
                                val uninstall = installerManager.uninstallWithShizuku(
                                    targetPackage
                                )
                                if (uninstall.status == PackageInstaller.STATUS_SUCCESS) {
                                    operation = if (waitUntilPackageRemoved(targetPackage)) {
                                        attemptShizukuInstall(
                                            plan.installerPackageNameOverride
                                        )
                                    } else {
                                        ShizukuInstaller.OperationResult(
                                            PackageInstaller.STATUS_FAILURE_TIMEOUT,
                                            "Timed out waiting for the package to be removed"
                                        )
                                    }
                                }
                            }
                        }
                        if (operation.status == PackageInstaller.STATUS_SUCCESS) {
                            successfulInstallType = if (
                                plan.installerPackageNameOverride ==
                                ShizukuInstaller.GOOGLE_PLAY_PACKAGE
                            ) {
                                InstallType.SHIZUKU_PLAY_STORE
                            } else {
                                InstallType.SHIZUKU
                            }
                            BatchInstallAttempt()
                        } else {
                            BatchInstallAttempt(
                                automaticUninstallBlockedMessage
                                    ?: installerManager.formatShizukuFailure(
                                        operation.status,
                                        operation.message, targetPackage
                                    )
                            )
                        }
                    }

                    // Code adapted from Morphe, see third-party/NOTICE for more information
                    // https://github.com/MorpheApp/morphe-manager/commit/7e24461c1454b712da4df21440db6f417c94ce58
                    is InstallerManager.InstallPlan.RootPlayStore -> {
                        installAsPlayStoreWithMountRollback(
                            rootInstaller = rootInstaller,
                            rootMountCoordinator = rootMountCoordinator,
                            apkFile = file,
                            packageName = targetPackage,
                            userId = android.os.Process.myUid() / 100_000
                        )
                        successfulInstallType = InstallType.ROOT_PLAY_STORE
                        BatchInstallAttempt()
                    }

                    is InstallerManager.InstallPlan.Mount -> {
                        installWithRootMount(
                            item = item,
                            patchedFile = file,
                            targetPackage = targetPackage,
                            installAsPlayStore = plan.installAsPlayStore,
                            onInterrupted = {
                                val persisted = persistInstalledPatchedItem(
                                    item, file, targetPackage, InstallType.MOUNT, customInstallerPackageName = null
                                )
                                recordInstalledItem(persisted, installMessage = null, metadataSaved = true)
                            }
                        ).also { mountAttempt ->
                            if (mountAttempt.succeeded) {
                                successfulInstallType = InstallType.MOUNT
                                successfulCustomInstallerPackageName =
                                    PLAY_STORE_INSTALLER_PACKAGE.takeIf {
                                        plan.installAsPlayStore &&
                                            !mountAttempt.playStoreAttributionFailed
                                    }
                            }
                        }
                    }

                    is InstallerManager.InstallPlan.External ->
                        installWithExternalInstaller(
                            plan = plan,
                            targetPackage = targetPackage
                        ).also { externalAttempt ->
                            if (externalAttempt.succeeded) {
                                successfulInstallType = if (
                                    plan.token == InstallerManager.Token.PlayStore
                                ) InstallType.PLAY_STORE else InstallType.CUSTOM
                                successfulCustomInstallerPackageName =
                                    (plan.token as? InstallerManager.Token.Component)
                                        ?.componentName
                                        ?.packageName
                            }
                        }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            BatchInstallAttempt(error)
        } finally {
            stopInstallProgressToasts()
        }

        installed = attempt.succeeded
        result = attempt.failure
        val installWarning = attempt.warning
        if (
            successfulInstallType == InstallType.PLAY_STORE &&
            attempt.playStoreAttributionFailed
        ) {
            successfulInstallType = InstallType.DEFAULT
        }
        if (!installed && attempt.allowFallback) {
            val primaryToken = installerManager.getPrimaryToken()
            val fallbackToken = installerManager.getFallbackToken()
            val canOfferFallback = shouldOfferBatchFallback(
                scheduled = state.scheduled,
                chooseInstallerPerInstall = prefs.chooseInstallerPerInstall.get(),
                explicitInstaller = explicitInstaller,
                attemptedToken = batchInstallPlanToken(plan),
                primaryToken = primaryToken,
                fallbackToken = fallbackToken
            ) && installerTokenMatchesPatchMode(
                fallbackToken,
                item.useMount
            ) && !(
                installerManager.baseInstallerToken(fallbackToken) ==
                    InstallerManager.Token.AutoSaved &&
                    targetPackage != item.packageName
                )
            val fallbackEntry = fallbackToken
                .takeIf { canOfferFallback }
                ?.let {
                    installerManager.describeEntry(
                        it,
                        InstallerManager.InstallTarget.PATCHER
                    )
                }
                ?.takeIf { it.availability.available }
            if (
                fallbackEntry != null &&
                requestFallbackInstall(
                    failureMessage = result ?: "Install failed",
                    fallbackLabel = fallbackEntry.label
                )
            ) {
                // The fallback uses the same item and already owns both mutation keys.
                installOneLocked(state, index, patchedPackageInfo, installerToken = fallbackToken)
                return
            }
        }
        if (!installed && result == null) {
            result = if (forceShizuku) "Shizuku is unavailable" else "Install failed"
        }

        if (installed) {
            withContext(NonCancellable) {
                var installMessage = installWarning
                var metadataSaved = true
                val persistedInstalledItem = try {
                    persistInstalledPatchedItem(
                        item = item,
                        sourceFile = file,
                        targetPackage = targetPackage,
                        installType = successfulInstallType,
                        customInstallerPackageName = successfulCustomInstallerPackageName
                    )
                } catch (error: Exception) {
                    if (successfulInstallType == InstallType.MOUNT && error is CancellationException) throw error
                    Log.e(
                        TAG,
                        "Installed ${item.packageName}, but failed to update its saved app metadata",
                        error
                    )
                    metadataSaved = false
                    val metadataWarning = app.getString(
                        R.string.batch_patch_metadata_save_failed,
                        error.message ?: error.javaClass.simpleName
                    )
                    installMessage = listOfNotNull(installMessage, metadataWarning)
                        .joinToString("\n")
                    PersistedBatchPatchedItem(
                        file = file,
                        repatchSourcePath = item.repatchSourcePath,
                        sourceEntryKey = item.sourceEntryKey
                    )
                }
                recordInstalledItem(persistedInstalledItem, installMessage, metadataSaved)
            }
            if (successfulInstallType == InstallType.MOUNT) currentCoroutineContext().ensureActive()
        } else {
            updateItem(index) {
                it.copy(
                    installOutcome = BatchInstallOutcome.FAILED,
                    installMessage = result,
                    installedPackageName = targetPackage,
                    patchedFile = file,
                    installing = false
                )
            }
        }
    }

    private suspend fun installWithRootMount(
        item: BatchPatchItem,
        patchedFile: File,
        targetPackage: String,
        installAsPlayStore: Boolean,
        onInterrupted: suspend () -> Unit
    ): BatchInstallAttempt {
        if (targetPackage != item.packageName) {
            return BatchInstallAttempt(
                app.getString(R.string.root_mount_renamed_package_not_supported)
            )
        }
        if (!withContext(Dispatchers.IO) { rootInstaller.hasRootAccess() }) {
            return BatchInstallAttempt(app.getString(R.string.installer_status_requires_root))
        }

        RootMountTaskService.protect(app, currentCoroutineContext())
        val patchedInfo = pm.getPackageInfo(patchedFile)
            ?: return BatchInstallAttempt(app.getString(R.string.installer_hint_invalid))
        val patchedVersionCode = pm.getVersionCode(patchedInfo)
        val stockVersionName = item.version?.takeIf(String::isNotBlank)
            ?: return BatchInstallAttempt("Patched APK source version name is unavailable")
        val stockVersionCode = item.versionCode
            ?: return BatchInstallAttempt("Patched APK source version code is unavailable")
        val installedInfo = pm.getPackageInfo(targetPackage)
        val appMounted = installedInfo != null && rootInstaller.isAppMounted(targetPackage)
        val installedMatchesSourceVersion = installedInfo != null &&
            installedInfo.versionName == stockVersionName &&
            pm.getVersionCode(installedInfo) == stockVersionCode
        val stockNeedsReplacement = rootMountStockReplacementRequired(
            installedMatchesSourceVersion = installedMatchesSourceVersion
        )
        val installedStock = if (!stockNeedsReplacement && !appMounted) {
            installedInfo?.applicationInfo?.sourceDir
                ?.let(::File)
                ?.takeIf(File::isFile)
        } else null
        val splitSource = if (stockNeedsReplacement) {
            verifiedSplitStockSource(
                item = item,
                installedInfo = installedInfo,
                sourceVersionName = stockVersionName,
                sourceVersionCode = stockVersionCode
            ).second
        } else null
        val splitWorkspace = splitSource?.let { File(app.cacheDir, "root-stock-${System.nanoTime()}") }
        try {
            val splitStock = if (splitSource != null && splitWorkspace != null) {
                SplitApkPreparer.extractEntriesForProcessing(splitSource, splitWorkspace).map { it.file }
            } else emptyList()
            val verifiedRetainedStock = if (
                splitStock.isEmpty() && (stockNeedsReplacement || installedStock == null && !appMounted)
            ) {
                verifiedStandaloneStockCandidates(item, targetPackage)
                    .firstOrNull { candidate ->
                        installedSignerMatchesStockSource(installedInfo, candidate)
                    }
            } else null
            val stockFile = when {
                stockNeedsReplacement -> verifiedRetainedStock
                appMounted -> null
                else -> installedStock ?: verifiedRetainedStock
            }
            if (splitStock.isEmpty() && stockFile == null && (stockNeedsReplacement || !appMounted)) {
                return BatchInstallAttempt(app.getString(R.string.install_app_fail_missing_stock))
            }

            val request = RootMountRequest(
                packageName = targetPackage,
                userId = android.os.Process.myUid() / 100_000,
                operation = if (stockNeedsReplacement) {
                    RootMountOperation.REPLACE_STOCK_AND_MOUNT
                } else {
                    RootMountOperation.SWITCH_PATCHED_BUILD
                },
                patchedApk = patchedFile,
                stockApks = splitStock.ifEmpty { listOfNotNull(stockFile) },
                expectedVersionName = patchedInfo.versionName,
                expectedVersionCode = patchedVersionCode,
                expectedStockVersionCode = stockVersionCode,
                label = item.appName
            )

            var mountResult = executeRootMount(request, item, onInterrupted)
            val downgradeRequest =
                mountResult as? RootMountResult.RequiresDowngradeConfirmation
            if (downgradeRequest != null) {
                val reason = downgradeRequest.reason
                val completion = CompletableDeferred<Boolean>()
                val confirmed = awaitBatchRequest(
                    timeoutMs = INTERACTIVE_ACTIVITY_TIMEOUT_MS,
                    completion = completion,
                    timeoutResult = false
                ) {
                    rootDowngradeRequestChannel.send(
                        BatchRootDowngradeRequest(
                            appName = item.appName,
                            reason = reason,
                            completion = completion
                        )
                    )
                }
                if (!confirmed) {
                    return BatchInstallAttempt(
                        failure = reason,
                        allowFallback = false
                    )
                }
                mountResult = executeRootMount(
                    request.copy(downgradeFallbackConfirmed = true),
                    item,
                    onInterrupted
                )
            }
            val attempt = BatchInstallAttempt(
                failure = rootMountFailureMessage(mountResult),
                allowFallback = rootMountAllowsBatchFallback(mountResult)
            )
            if (attempt.succeeded && installAsPlayStore) {
                val attributionError = attributePatchedMount(
                    probe = { rootInstaller.isAppMounted(targetPackage) },
                    onRestored = onInterrupted
                ) {
                    reinstallMountedStockAsPlayStore(
                        context = app,
                        rootInstaller = rootInstaller,
                        rootMountCoordinator = rootMountCoordinator,
                        packageName = targetPackage,
                        userId = android.os.Process.myUid() / 100_000
                    )
                }
                if (attributionError != null) {
                    Log.w(TAG, "Failed to record Play Store as the installation source", attributionError)
                    return attempt.copy(
                        warning = app.getString(
                            R.string.installer_play_store_attribution_failed,
                            attributionError.simpleMessage()
                                ?: attributionError.javaClass.simpleName.orEmpty()
                        ),
                        playStoreAttributionFailed = true
                    )
                }
            }
            return attempt
        } finally {
            // Switching dispatchers on return must not discard the attempt before publication.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { splitWorkspace?.deleteRecursively() }
            }
        }
    }

    private suspend fun executeRootMount(
        request: RootMountRequest,
        item: BatchPatchItem,
        onInterrupted: suspend () -> Unit
    ): RootMountResult = executePatchedMount(
        execute = { observe ->
            rootMountCoordinator.execute(request) { phase ->
                observe(phase)
                mutableState.update { state ->
                    state?.copy(
                        detail = "${item.appName}: " +
                            phase.name.lowercase().replace('_', ' ')
                    )
                }
            }
        },
        onCommittedCancellation = onInterrupted
    )

    private fun rootMountFailureMessage(result: RootMountResult): String? = when (result) {
        is RootMountResult.Success -> null
        is RootMountResult.RequiresDowngradeConfirmation -> result.reason
        is RootMountResult.RequiresRepatch -> result.reason
        is RootMountResult.Busy -> result.reason
            ?: "Root mount is busy (${result.phase?.name?.lowercase() ?: "preparing"})"
        is RootMountResult.RecoveredToPreviousMount -> buildString {
            append(result.reason.orEmpty())
            if (isNotEmpty()) append(' ')
            append("The previous patched build was restored. Diagnostic ${result.diagnosticId}.")
        }
        is RootMountResult.RecoveredToStock -> buildString {
            append(result.reason.orEmpty())
            if (isNotEmpty()) append(' ')
            append("The stock app was restored. Diagnostic ${result.diagnosticId}.")
        }
        is RootMountResult.Failure ->
            "${result.message} ${result.describeOutcome()} " +
                "Diagnostic ${result.diagnosticId}."
    }

    private suspend fun acquireExternalInstallerLease(
        lease: PendingExternalInstallerLease
    ): Boolean {
        while (true) {
            val existing = pendingExternalInstaller.get()
            if (existing == null) {
                if (pendingExternalInstaller.compareAndSet(null, lease)) return true
                continue
            }
            if (
                !shouldWaitForExternalBatchInstaller(
                    pending = true,
                    timedOut = existing.timedOut.get()
                )
            ) return false

            val released = withTimeoutOrNull(EXTERNAL_INSTALL_PENDING_WAIT_MS) {
                existing.released.await()
                true
            } ?: false
            if (!released) return false
        }
    }

    private suspend fun installWithExternalInstaller(
        plan: InstallerManager.InstallPlan.External,
        targetPackage: String
    ): BatchInstallAttempt {
        val baseline = pm.getPackageInfo(targetPackage)?.let { packageInfo ->
            pm.getVersionCode(packageInfo) to packageInfo.lastUpdateTime
        }
        val requestId = UUID.randomUUID().toString()
        val completion = CompletableDeferred<ActivityResult>()
        val lease = PendingExternalInstallerLease(requestId, completion, plan)
        if (!acquireExternalInstallerLease(lease)) {
            installerManager.cleanup(plan)
            return BatchInstallAttempt(app.getString(R.string.batch_external_installer_pending))
        }

        var timedOut = false
        var installerRequestQueued = false
        var suspendedMount: RootMountSuspension? = null
        return try {
            suspendedMount = if (plan.token == InstallerManager.Token.PlayStore) {
                suspendRootMountForPackageInstall(
                    rootInstaller = rootInstaller,
                    rootMountCoordinator = rootMountCoordinator,
                    packageName = targetPackage,
                    userId = android.os.Process.myUid() / 100_000,
                    recoveryContext = app
                )
            } else {
                null
            }
            val launchAndAwaitResult: suspend () -> Unit = {
                val recoveryRequestId = suspendedMount?.enableProcessDeathRecovery(
                    context = app,
                    cleanupFile = plan.sharedFile,
                    grantedUri = plan.uri
                )
                val callerWillFinalize = recoveryRequestId?.let {
                    CompletableDeferred<Boolean>()
                }
                try {
                    activityRequestChannel.send(
                        BatchActivityRequest(
                            requestId = requestId,
                            intent = plan.intent,
                            completion = completion,
                            rootRecoveryRequestId = recoveryRequestId,
                            callerWillFinalize = callerWillFinalize
                        )
                    )
                    installerRequestQueued = true
                    completion.await()
                    callerWillFinalize?.complete(true)
                } catch (error: Throwable) {
                    callerWillFinalize?.complete(false)
                    throw error
                }
            }
            val rootMount = suspendedMount
            if (rootMount != null) {
                withTimeout(EXTERNAL_INSTALL_ACTIVITY_TIMEOUT_MS) {
                    launchAndAwaitResult()
                }
                withContext(NonCancellable) {
                    val installed = waitForExternalInstall(targetPackage, baseline)
                    suspendedMount = null
                    if (installed) {
                        rootMount.retire()
                        playStoreAttributionAttempt(plan)
                    } else {
                        rootMount.restore()
                        BatchInstallAttempt(
                            app.getString(
                                R.string.installer_external_finished_no_change,
                                plan.installerLabel
                            )
                        )
                    }
                }
            } else {
                withTimeout(EXTERNAL_INSTALL_ACTIVITY_TIMEOUT_MS) {
                    launchAndAwaitResult()
                }
                if (waitForExternalInstall(targetPackage, baseline)) {
                    playStoreAttributionAttempt(plan)
                } else {
                    BatchInstallAttempt(
                        app.getString(
                            R.string.installer_external_finished_no_change,
                            plan.installerLabel
                        )
                    )
                }
            }
        } catch (_: TimeoutCancellationException) {
            timedOut = true
            lease.timedOut.set(true)
            completion.invokeOnCompletion {
                releaseExternalInstallerLease(lease)
            }
            scheduleExternalInstallerLeaseRelease(
                lease = lease,
                cleanupPlan = suspendedMount == null
            )
            suspendedMount = null
            BatchInstallAttempt(
                failure = app.getString(
                    R.string.installer_external_timeout,
                    plan.installerLabel
                )
            )
        } catch (error: Throwable) {
            if (
                error is CancellationException &&
                installerRequestQueued &&
                suspendedMount != null
            ) {
                timedOut = true
                lease.timedOut.set(true)
                completion.invokeOnCompletion {
                    releaseExternalInstallerLease(lease)
                }
                scheduleExternalInstallerLeaseRelease(
                    lease = lease,
                    cleanupPlan = false
                )
                suspendedMount = null
                throw error
            }
            val mount = suspendedMount
            if (mount != null) {
                val restoreError = withContext(NonCancellable) {
                    runCatching { mount.restore() }.exceptionOrNull()
                }
                restoreError?.let(error::addSuppressed)
            }
            throw error
        } finally {
            if (!timedOut) {
                releaseExternalInstallerLease(
                    lease,
                    "External installation stopped"
                )
            }
        }
    }

    private suspend fun playStoreAttributionAttempt(
        plan: InstallerManager.InstallPlan.External
    ): BatchInstallAttempt {
        val error = installerManager.tryFinalizePlayStoreAttribution(plan)
            ?: return BatchInstallAttempt()
        Log.w(TAG, "Failed to record Play Store as the installation source", error)
        return BatchInstallAttempt(
            warning = app.getString(
                R.string.installer_play_store_attribution_failed,
                error.simpleMessage() ?: error.javaClass.simpleName.orEmpty()
            ),
            playStoreAttributionFailed = true
        )
    }

    private fun releaseExternalInstallerLease(
        lease: PendingExternalInstallerLease,
        cancellationMessage: String? = null,
        cleanupPlan: Boolean = true
    ): Boolean {
        if (!pendingExternalInstaller.compareAndSet(lease, null)) return false
        try {
            if (cancellationMessage != null && !lease.completion.isCompleted) {
                lease.completion.cancel(CancellationException(cancellationMessage))
            }
            if (cleanupPlan) installerManager.cleanup(lease.plan)
        } finally {
            lease.released.complete(Unit)
        }
        return true
    }

    private fun scheduleExternalInstallerLeaseRelease(
        lease: PendingExternalInstallerLease,
        cleanupPlan: Boolean
    ) {
        CoroutineScope(Dispatchers.IO).launch {
            delay(EXTERNAL_INSTALL_PENDING_GRACE_MS)
            releaseExternalInstallerLease(
                lease = lease,
                cancellationMessage = "External installer response grace period expired",
                cleanupPlan = cleanupPlan
            )
        }
    }

    private suspend fun waitForExternalInstall(
        packageName: String,
        baseline: Pair<Long, Long>?
    ): Boolean {
        val deadline = System.currentTimeMillis() + EXTERNAL_INSTALL_VERIFY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val current = pm.getPackageInfo(packageName)
            if (current != null) {
                val changed = baseline == null ||
                    pm.getVersionCode(current) != baseline.first ||
                    current.lastUpdateTime > baseline.second
                if (changed) return true
            }
            delay(EXTERNAL_INSTALL_VERIFY_POLL_MS)
        }
        return false
    }

    private suspend fun waitUntilPackageRemoved(packageName: String): Boolean {
        val deadline = System.currentTimeMillis() + SHIZUKU_UNINSTALL_VERIFY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (pm.getPackageInfo(packageName) == null) return true
            delay(SHIZUKU_UNINSTALL_VERIFY_POLL_MS)
        }
        return pm.getPackageInfo(packageName) == null
    }

    private suspend fun persistedSelectionPayload(
        item: BatchPatchItem, output: File?, preflight: Boolean = false,
    ): PatchProfilePayload? {
        if (item.savedForLater) return item.selectionPayload
        val selection = if (preflight) item.preflightSelection else item.selection
        val payload = item.selectionPayload ?: patchBundleRepository.snapshotSelection(selection, item.options)
            ?.let { if (output == null) it else it.forOutputWithoutRevisionRecord(output) }
        return payload?.withPatchTimeIfMissing(output?.lastModified() ?: 0L)
            ?.copy(signatureWorkflow = item.signatureWorkflow)
    }

    // Called with both mutation keys held, including on a fallback installer attempt.
    private suspend fun matchesSavedOutput(
        item: BatchPatchItem,
        file: File,
        info: PackageInfo?
    ): Boolean {
        if (!item.savedForLater) return item.savedOutput == null
        val saved = item.savedOutput ?: return false
        if (info == null || info.packageName != saved.packageName ||
            (info.versionName?.takeIf(String::isNotBlank) ?: item.version ?: "unknown") != saved.version ||
            info.versionCodeFor(saved.version) != saved.versionCode ||
            fs.getPatchedAppFile(saved.entryKey, saved.version).absoluteFile != file.absoluteFile
        ) return false
        // A retained Repatch input can have a different owner from the saved output.
        if (saved.entryKey != item.sourceEntryKey &&
            !isSavedAppEntryForPackage(saved.entryKey, saved.packageName)
        ) return false
        return try {
            val row = installedAppRepository.get(saved.entryKey) ?: return false
            row.installType == InstallType.SAVED &&
                row.currentPackageName == saved.entryKey && row.originalPackageName == item.packageName &&
                row.version == saved.version && row.versionCode == saved.versionCode &&
                row.createdAt == saved.createdAt && row.useMount == item.useMount &&
                row.repatchSourcePath == saved.repatchSourcePath &&
                matchesSavedBatchPayload(row.selectionPayload, item.selectionPayload) &&
                installedAppRepository.getAppliedPatches(saved.entryKey) ==
                    item.selection.filterValues { it.isNotEmpty() } &&
                withContext(Dispatchers.IO) { file.sha256OrNull() == saved.sha256 }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Failed to verify the saved batch output for ${item.key}", error)
            false
        }
    }

    private suspend fun persistInstalledPatchedItem(
        item: BatchPatchItem,
        sourceFile: File,
        targetPackage: String,
        installType: InstallType,
        customInstallerPackageName: String?
    ): PersistedBatchPatchedItem {
        val info = pm.getPackageInfo(sourceFile)
        check(matchesSavedOutput(item, sourceFile, info)) { "Patched APK is unavailable" }
        val version = info?.versionName?.takeIf(String::isNotBlank)
            ?: item.version
            ?: "unknown"
        val selectionPayload = persistedSelectionPayload(item, sourceFile)
        val variantIdentity = buildSavedAppVariantIdentity(
            version,
            selectionPayload,
            item.selection,
            item.useMount
        )
        val replacementTimestamp = System.currentTimeMillis()
        val sourceSavedEntry = (item.savedOutput?.entryKey ?: item.sourceEntryKey)
            ?.let { installedAppRepository.get(it) }
            ?.takeIf { sourceEntry ->
                sourceEntry.installType == InstallType.SAVED &&
                    (
                        isSavedAppEntryForPackage(
                            sourceEntry.currentPackageName,
                            targetPackage
                        ) || sourceEntry.originalPackageName == item.packageName
                    )
            }
        val overwriteDisabled = mutableState.value?.scheduled != true &&
            prefs.enableSavedApps.get() && prefs.disableSavedAppOverwrite.get()
        // Installing a saved result only consumes its own publication, never a sibling variant.
        val matchingSavedEntries = if (item.savedForLater) {
            listOfNotNull(sourceSavedEntry)
        } else if (overwriteDisabled) {
            emptyList()
        } else {
            // A shared original package does not grant ownership of another legacy key.
            // The explicit source, including a renamed source, is added separately below.
            val candidates = installedAppRepository.getByInstallType(InstallType.SAVED)
                .filter { isSavedAppEntryForPackage(it.currentPackageName, targetPackage) }
            val exactMatches = candidates.filter {
                savedVariantIdentity(it) == variantIdentity &&
                    installedAppRepository.savedApkMatchesPackage(it, targetPackage)
            }
            val matches = (exactMatches + listOfNotNull(sourceSavedEntry))
                .distinctBy(InstalledApp::currentPackageName)
            matches.ifEmpty {
                val configuration = buildSavedAppVariantIdentity(
                    version, selectionPayload, item.selection, item.useMount, includeVersions = false
                )
                val candidatesForPackage = candidates.sortedByDescending { it.createdAt }
                listOfNotNull(
                    findSavedEntryWithMatchingConfiguration(item, candidatesForPackage, targetPackage, configuration)
                )
            }
        }
        val existingTargetEntry = installedAppRepository.get(targetPackage)
        val replacementSortOrder = existingTargetEntry?.sortOrder
            ?: matchingSavedEntries.minByOrNull(InstalledApp::sortOrder)?.sortOrder

        val installedCopy = fs.getPatchedAppFile(targetPackage, version)
        val copiedInstalledOutput = !sourceFile.absolutePath.equals(
            installedCopy.absolutePath,
            ignoreCase = true
        )
        val pendingHistoricalEntry = if (
            existingTargetEntry != null && mutableState.value?.scheduled != true &&
            (copiedInstalledOutput || existingTargetEntry.version != version) &&
            matchingSavedEntries.none { it.currentPackageName == targetPackage }
        ) {
            prepareReplacedInstalledVariant(existingTargetEntry, variantIdentity, overwriteDisabled)
        } else {
            null
        }
        try {
            publishBatchApk(installedAppRepository.patchedAppFilesMutex, sourceFile, installedCopy) {
                installedCopy.setLastModified(replacementTimestamp)
                val persistReplacement: suspend () -> Unit = {
                    installedAppRepository.addOrUpdate(
                        currentPackageName = targetPackage,
                        originalPackageName = item.packageName,
                        version = version,
                        installType = installType,
                        patchSelection = item.selection,
                        selectionPayload = selectionPayload,
                        useMount = item.useMount,
                        createdAtOverride = replacementTimestamp,
                        sortOrderOverride = replacementSortOrder,
                        customInstallerPackageName = customInstallerPackageName,
                        repatchSourcePath = item.repatchSourcePath,
                        updateRepatchSource = true,
                        versionCode = info?.versionCodeFor(version),
                        updateVersionCode = true
                    )
                }
                if (pendingHistoricalEntry != null) {
                    pendingHistoricalEntry.commitWith(targetPackage, persistReplacement)
                } else {
                    persistReplacement()
                }
            }
        } finally {
            pendingHistoricalEntry?.discard()
        }
        if (pendingHistoricalEntry == null) {
            installedAppRepository.pruneRepatchInputs()
        }
        val persistedTargetEntry = installedAppRepository.get(targetPackage)
        val persistedTargetHasRetainedRepatchInput = persistedTargetEntry
            ?.repatchSourcePath
            ?.takeIf(String::isNotBlank)
            ?.let(::File)
            ?.isFile == true
        val preservedSavedEntry = if (!persistedTargetHasRetainedRepatchInput) {
            sequenceOf(sourceSavedEntry)
                .plus(matchingSavedEntries.asSequence())
                .filterNotNull()
                .distinctBy(InstalledApp::currentPackageName)
                .firstOrNull { savedEntry ->
                    savedEntry.currentPackageName != targetPackage &&
                        savedEntry.repatchSourcePath
                            ?.takeIf(String::isNotBlank)
                            ?.let(::File)
                            ?.isFile == true
                }
        } else {
            null
        }
        val preservedSavedEntryKey = preservedSavedEntry?.currentPackageName
        if (preservedSavedEntryKey != null) {
            Log.w(
                TAG,
                "Keeping saved entry $preservedSavedEntryKey because its Repatch input was not retained for $targetPackage"
            )
        }
        val savedEntryCleanupTarget = preservedSavedEntryKey ?: targetPackage
        matchingSavedEntries.forEach { savedEntry ->
            if (savedEntry.currentPackageName == preservedSavedEntryKey) return@forEach
            if (item.savedForLater && savedEntry.currentPackageName != targetPackage &&
                !matchesSavedOutput(item, sourceFile, info)
            ) return@forEach
            val migrationSucceeded = runPostCommitStep(
                "Failed to migrate automatic patch target from ${savedEntry.currentPackageName} to $savedEntryCleanupTarget"
            ) {
                installedAppRepository.migrateAutoPatchTarget(
                    savedEntry.currentPackageName,
                    savedEntryCleanupTarget
                )
            }
            if (migrationSucceeded) {
                runPostCommitStep(
                    "Failed to clean up installed saved entry ${savedEntry.currentPackageName}"
                ) {
                    if (savedEntry.currentPackageName != targetPackage) {
                        installedAppRepository.delete(savedEntry)
                    }
                    fs.getPatchedAppFile(
                        savedEntry.currentPackageName,
                        savedEntry.version
                    ).takeIf { savedFile ->
                        savedFile.exists() &&
                            !savedFile.absolutePath.equals(
                                installedCopy.absolutePath,
                                ignoreCase = true
                            )
                    }?.let { savedFile ->
                        check(savedFile.delete() || !savedFile.exists()) {
                            "The replaced saved APK could not be removed"
                        }
                    }
                }
            }
        }

        if (copiedInstalledOutput) {
            runPostCommitStep("Failed to remove the temporary installed batch APK") {
                fs.deleteTemporaryBatchPatchOutput(sourceFile)
            }
        }
        runPostCommitStep("Failed to prune retained original APKs") {
            installedAppRepository.pruneRetainedOriginals()
        }
        return PersistedBatchPatchedItem(
            file = installedCopy,
            repatchSourcePath = persistedTargetEntry?.repatchSourcePath,
            sourceEntryKey = targetPackage
        )
    }

    private suspend fun prepareReplacedInstalledVariant(
        existingTargetEntry: InstalledApp,
        newVariantIdentity: String,
        keepPreviousCopy: Boolean
    ): PendingHistoricalSavedEntry? {
        val targetPackage = existingTargetEntry.currentPackageName
        val previousIdentity = savedVariantIdentity(existingTargetEntry)
        if (!keepPreviousCopy) {
            if (previousIdentity == newVariantIdentity &&
                installedAppRepository.savedApkMatchesPackage(existingTargetEntry, targetPackage)
            ) return null
            val previousVariantIsSaved = installedAppRepository.getByInstallType(InstallType.SAVED)
                .any { savedEntry ->
                    savedEntry.currentPackageName != targetPackage &&
                        isSavedAppEntryForPackage(savedEntry.currentPackageName, targetPackage) &&
                        savedVariantIdentity(savedEntry) == previousIdentity &&
                        installedAppRepository.savedApkMatchesPackage(savedEntry, targetPackage)
                }
            if (previousVariantIsSaved) return null
        }
        return installedAppRepository.prepareHistoricalSavedEntry(
            sourceApp = existingTargetEntry,
            targetPackageName = buildSavedAppEntryKey(targetPackage, previousIdentity)
        )
    }

    private suspend fun findSavedEntryWithMatchingConfiguration(
        item: BatchPatchItem,
        candidates: List<InstalledApp>,
        packageName: String,
        configuration: String
    ): InstalledApp? {
        // Another item can still refer to this APK even when its patch configuration matches.
        val otherOutputPaths = mutableState.value?.items.orEmpty()
            .asSequence()
            .filter { it.key != item.key && it.hasAvailablePatchedFile }
            .mapNotNull { it.patchedFile?.absolutePath }
            .toSet()
        return candidates.firstOrNull { entry ->
            fs.getPatchedAppFile(entry.currentPackageName, entry.version).absolutePath !in otherOutputPaths &&
                savedVariantIdentity(entry, includeVersions = false) == configuration &&
                installedAppRepository.savedApkMatchesPackage(entry, packageName)
        }
    }

    private suspend fun savedVariantIdentity(savedApp: InstalledApp, includeVersions: Boolean = true): String =
        buildSavedAppVariantIdentity(
            appVersion = savedApp.version,
            selectionPayload = savedApp.selectionPayload,
            patchSelection = installedAppRepository.getAppliedPatches(
                savedApp.currentPackageName
            ),
            useMount = savedApp.useMount,
            includeVersions = includeVersions
        )

    private suspend fun runPostCommitStep(
        description: String,
        block: suspend () -> Unit
    ): Boolean = withContext(NonCancellable) {
        try {
            block()
            true
        } catch (error: Exception) {
            Log.w(TAG, description, error)
            false
        }
    }

    suspend fun cancelInstall() {
        val standaloneInstallJob = installJob?.takeIf { it.isActive }
        if (standaloneInstallJob != null) {
            standaloneInstallJob.cancelAndJoin()
            return
        }
        if (mutableState.value?.phase == BatchPhase.INSTALLING) {
            job?.takeIf { it.isActive }?.cancelAndJoin()
        }
    }

    suspend fun cancel() {
        val done = CompletableDeferred<Unit>()
        val pending = synchronized(this) {
            if (executionGate.isSavingFor(executionOwner)) return
            val previous = cancellation
            if (previous == null) {
                cancellation = done
                mutableState.update { current -> current?.copy(phase = BatchPhase.CANCELLING) }
            }
            previous
        }
        if (pending != null) return pending.await()

        withContext(NonCancellable) {
            var result: BatchRunState? = null
            try {
                job?.cancelAndJoin()
                installJob?.cancelAndJoin()
                result = mutableState.value?.cancelledResult()
                if (result != null) persistResult(result)
            } finally {
                synchronized(this@BatchPatchCoordinator) {
                    // A retry can reuse this owner's lease as soon as FINISHED is visible.
                    releaseExecution()
                    cancellation = null
                    if (result != null) mutableState.value = result
                }
                done.complete(Unit)
            }
        }
    }

    private fun BatchRunState.cancelledResult() = copy(
        phase = BatchPhase.FINISHED,
        activeIndex = null,
        activeInstallKey = null,
        detail = null,
        items = items.map { item ->
            if (item.state == BatchItemState.RUNNING || item.state == BatchItemState.READY) {
                item.copy(state = BatchItemState.CANCELLED, installing = false)
            } else {
                item.copy(installing = false)
            }
        }
    )

    @Synchronized
    fun clear(): Boolean {
        if (cancellation != null || job?.isActive == true || installJob?.isActive == true ||
            executionGate.isSavingFor(executionOwner) ||
            mutableState.value?.items?.any { it.saving } == true) return false
        val snapshot = mutableState.value
        discardUnsavedPatchedFiles()
        snapshot?.items?.forEach { item ->
            fs.deleteRepatchInputStagingFile(item.repatchSourcePath)
        }
        mutableState.value = null
        apkDownloader.clear()
        optionInputs.releaseAll()
        liveScheduledExecution = false
        releaseExecution()
        return true
    }

    suspend fun finishPreflight(): BatchRunState? {
        val snapshot = mutableState.value ?: return null
        if (snapshot.phase == BatchPhase.FINISHED) return snapshot
        if (snapshot.phase != BatchPhase.PREFLIGHT) return null

        val finished = snapshot.copy(
            phase = BatchPhase.FINISHED,
            activeIndex = null,
            detail = null
        )
        finish(finished)
        return finished
    }

    @Synchronized
    internal fun restoreLastResult(request: BatchPlanRequestKey): Boolean {
        if (cancellation != null) return false
        val serialized = when (batchResultStore(request.scheduled)) {
            BatchResultStore.USER -> prefs.lastBatchPatchResult.getBlocking()
            BatchResultStore.AUTOMATIC -> prefs.lastAutoPatchResult.getBlocking()
        }
        val snapshot = runCatching {
            json.decodeFromString<BatchResultSnapshot>(serialized)
        }.getOrNull() ?: return false
        val restored = restoreBatchRunState(
            snapshot.forRequest(request),
            request.manualQueue,
            fs::getPatchedAppFile
        ) {
            app.getString(R.string.batch_patch_result_unavailable)
        }
        if (!restored.matchesRequest(request)) return false
        liveScheduledExecution = false
        mutableState.value = restored
        return true
    }

    @Synchronized
    fun showUnavailableResult(packageNames: List<String>, message: String) {
        if (cancellation != null) return
        liveScheduledExecution = false
        mutableState.value = unavailableBatchResult(packageNames, message)
    }

    private suspend fun finish(state: BatchRunState) {
        persistResult(state)
        publishFinished(state)
    }

    @Synchronized
    private fun publishFinished(state: BatchRunState) {
        if (cancellation != null) return
        // A finished state admits new installs; release the old lease before publishing it.
        if (!shouldRetainBatchExecutionAfterFinish(
                scheduled = state.scheduled,
                liveScheduledExecution = liveScheduledExecution
            )
        ) {
            releaseExecution()
        }
        mutableState.value = state
    }

    private suspend fun persistResult(state: BatchRunState) {
        val perItemLogBudget = MAX_RESULT_LOG_CHARACTERS /
            state.items.size.coerceAtLeast(1)
        var snapshot = BatchResultSnapshot(
            completedAt = System.currentTimeMillis(),
            policy = state.policy.name,
            scheduled = state.scheduled,
            items = state.items.map { item ->
                val warnings = item.patchWarnings.withinBudget(perItemLogBudget / 2)
                BatchResultItemSnapshot(
                    key = item.key,
                    packageName = item.packageName,
                    appName = item.appName,
                    version = item.version,
                    versionCode = item.versionCode,
                    selectionPayload = try {
                        val preflight = item.state != BatchItemState.SUCCEEDED &&
                            (item.preserveOnAttach || item.followsPickerDefaults)
                        persistedSelectionPayload(item, item.patchedFile, preflight)?.let { payload ->
                            if (preflight) payload.withBatchPreflightOptions(item) else payload
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(TAG, "Failed to retain the applied batch selection for ${item.key}", error)
                        null
                    },
                    bundles = item.bundles,
                    state = item.state.name,
                    preserveOnAttach = item.preserveOnAttach,
                    followsPickerDefaults = item.followsPickerDefaults,
                    downloadScope = item.downloadScope,
                    message = item.message?.take(MAX_RESULT_MESSAGE_LENGTH),
                    patchedFilePath = item.patchedFile?.absolutePath,
                    installOutcome = item.installOutcome?.name,
                    installMessage = item.installMessage?.take(MAX_RESULT_MESSAGE_LENGTH),
                    installedPackageName = item.installedPackageName,
                    savedForLater = item.savedForLater,
                    savedOutput = item.savedOutput,
                    repatchSourcePath = item.repatchSourcePath,
                    sourceEntryKey = item.sourceEntryKey,
                    profileInstallerToken = item.profileInstallerToken,
                    useMount = item.useMount,
                    hadPatchFailures = item.hadPatchFailures,
                    patcherEngine = item.patcherEngine,
                    patcherSessionInfo = item.patcherSessionInfo,
                    patchWarnings = warnings,
                    logLines = takeLastWithinCharacterBudget(
                        item.logLines.takeLast(MAX_LOG_LINES),
                        perItemLogBudget - warnings.details.sumOf(String::length)
                    )
                )
            },
            requestId = state.requestId,
            manualQueue = state.queueOrigin != BatchQueueOrigin.PLANNED
        )
        var serialized = try {
            json.encodeToString(snapshot)
        } catch (error: Exception) {
            Log.e(TAG, "Failed to serialize the batch patch result", error)
            return
        }
        if (serialized.toByteArray(Charsets.UTF_8).size > MAX_RESULT_SERIALIZED_BYTES) {
            snapshot = snapshot.copy(
                items = snapshot.items.map { item -> item.copy(logLines = emptyList()) }
            )
            serialized = try {
                json.encodeToString(snapshot)
            } catch (error: Exception) {
                Log.e(TAG, "Failed to serialize the trimmed batch patch result", error)
                return
            }
        }
        if (serialized.toByteArray(Charsets.UTF_8).size > MAX_RESULT_SERIALIZED_BYTES) {
            snapshot = snapshot.copy(
                items = snapshot.items.map { item ->
                    item.copy(
                        patchWarnings = item.patchWarnings.copy(details = emptyList()),
                        bundles = item.bundles.map { bundle ->
                            bundle.copy(patchNames = emptySet())
                        }
                    )
                }
            )
            serialized = try {
                json.encodeToString(snapshot)
            } catch (error: Exception) {
                Log.e(TAG, "Failed to serialize the compact batch patch result", error)
                return
            }
        }
        if (serialized.toByteArray(Charsets.UTF_8).size > MAX_RESULT_SERIALIZED_BYTES) {
            Log.w(
                TAG,
                "Batch patch result is too large to persist safely (${serialized.length} characters)"
            )
            return
        }
        try {
            patchOptionInputManager.updateReferences {
                when (batchResultStore(state.scheduled)) {
                    BatchResultStore.USER -> prefs.lastBatchPatchResult.update(serialized)
                    BatchResultStore.AUTOMATIC -> prefs.lastAutoPatchResult.update(serialized)
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Failed to persist the batch patch result", error)
            return
        }
        prunePersistedBatchOutputs()
    }

    private suspend fun prunePersistedBatchOutputs() {
        try {
            fs.pruneBatchPatchOutputFiles(
                retainedBatchOutputPaths(
                    json,
                    listOf(
                        prefs.lastBatchPatchResult.get(),
                        prefs.lastAutoPatchResult.get()
                    )
                )
            )
        } catch (error: Exception) {
            Log.w(TAG, "Failed to prune stale batch patch outputs", error)
        }
    }

    private fun updateItem(index: Int, transform: (BatchPatchItem) -> BatchPatchItem) {
        mutableState.update { state ->
            state?.copy(items = state.items.mapIndexed { itemIndex, item ->
                if (itemIndex == index) transform(item) else item
            })
        }
    }

    private fun updateSavedItem(
        key: String,
        transform: (BatchPatchItem) -> BatchPatchItem
    ) {
        // A saved output may already have moved when the next sibling fails or is cancelled.
        fun List<BatchPatchItem>.updated() = map { item -> if (item.key == key) transform(item) else item }
        mutableState.update { state ->
            state?.copy(
                items = state.items.updated(),
                resultBeforeRetry = state.resultBeforeRetry?.let { it.copy(items = it.items.updated()) }
            )
        }
    }

    suspend fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        try {
            val phase = mutableState.value?.phase
            val shouldCancel =
                job?.isActive == true ||
                    installJob?.isActive == true ||
                    phase == BatchPhase.PLANNING ||
                    phase == BatchPhase.PREFLIGHT ||
                    phase == BatchPhase.RUNNING ||
                    phase == BatchPhase.INSTALLING ||
                    phase == BatchPhase.CANCELLING
            if (shouldCancel) {
                cancel()
                discardUnsavedPatchedFiles()
            } else {
                // Keep automatic outputs available for recovery if saving failed.
                if (mutableState.value?.scheduled != true) discardUnsavedPatchedFiles()
                releaseExecution()
            }
        } finally {
            pendingExternalInstaller.get()?.let { lease ->
                if (!lease.timedOut.get()) {
                    releaseExternalInstallerLease(
                        lease,
                        "Batch patch coordinator shut down"
                    )
                }
            }
            apkDownloader.clear()
            synchronized(this) { optionInputs.releaseAll() }
            activityRequestChannel.close()
            rootDowngradeRequestChannel.close()
            fallbackInstallRequestChannel.close()
            scope.cancel()
        }
    }

    private companion object {
        const val TAG = "BatchPatchCoordinator"
        const val MAX_PROGRESS_EVENTS = 2_000
        const val MAX_MEMORY_SAMPLES = 2_000
        const val MAX_RESULT_MESSAGE_LENGTH = 2_000
        const val MAX_RESULT_LOG_CHARACTERS = 250_000
        const val MAX_RESULT_SERIALIZED_BYTES = 512_000
        const val INTERACTIVE_ACTIVITY_TIMEOUT_MS = 5L * 60L * 1_000L
        const val EXTERNAL_INSTALL_ACTIVITY_TIMEOUT_MS = 5L * 60L * 1_000L
        const val EXTERNAL_INSTALL_PENDING_GRACE_MS = 60_000L
        const val EXTERNAL_INSTALL_PENDING_WAIT_MS =
            EXTERNAL_INSTALL_PENDING_GRACE_MS + 5_000L
        const val EXTERNAL_INSTALL_VERIFY_TIMEOUT_MS = 15_000L
        const val EXTERNAL_INSTALL_VERIFY_POLL_MS = 250L
        const val INSTALL_PROGRESS_TOAST_INTERVAL_MS = 2_500L
        const val SHIZUKU_UNINSTALL_VERIFY_TIMEOUT_MS = 15_000L
        const val SHIZUKU_UNINSTALL_VERIFY_POLL_MS = 250L
    }
}

private const val MAX_LOG_LINES = 2_000

internal fun restoreBatchRunState(
    snapshot: BatchResultSnapshot,
    fromManualRoute: Boolean,
    patchedAppFile: ((String, String) -> File)? = null,
    unavailableMessage: () -> String
): BatchRunState = BatchRunState(
    items = snapshot.items.map { item ->
        val restoredState = runCatching { BatchItemState.valueOf(item.state) }
            .getOrDefault(BatchItemState.FAILED)
        val installOutcome = item.installOutcome?.let { outcome ->
            runCatching { BatchInstallOutcome.valueOf(outcome) }.getOrNull()
        }
        val patchedFile = item.patchedFilePath?.let(::File)
        val restoredSelection = restoreBatchSelection(item.selectionPayload)
        val patchedFileMissing = restoredState == BatchItemState.SUCCEEDED &&
            installOutcome != BatchInstallOutcome.INSTALLED &&
            patchedFile?.isFile != true
        // Older records may omit even savedForLater. Never trust a managed path alone.
        val unboundSavedFile = installOutcome != BatchInstallOutcome.INSTALLED &&
            item.savedOutput == null &&
            (item.savedForLater || (patchedFile != null && patchedAppFile != null &&
                patchedFile.absoluteFile.parentFile ==
                patchedAppFile(item.packageName, item.version.orEmpty()).absoluteFile.parentFile))
        val metadataMissing = restoredState == BatchItemState.SUCCEEDED &&
            installOutcome != BatchInstallOutcome.INSTALLED &&
            (item.selectionPayload == null || unboundSavedFile)
        BatchPatchItem(
            key = item.key ?: item.packageName,
            packageName = item.packageName,
            appName = item.appName,
            version = item.version,
            versionCode = item.versionCode,
            input = null,
            selection = restoredSelection,
            options = emptyMap(),
            // No APK is restored. Resolve raw options on the next actual attachment.
            pendingMorpheOptions = item.selectionPayload.takeIf { !restoredState.isTerminal || item.preserveOnAttach || item.followsPickerDefaults },
            preserveOnAttach = item.preserveOnAttach,
            followsPickerDefaults = item.followsPickerDefaults,
            downloadScope = item.downloadScope,
            selectionPayload = item.selectionPayload,
            signatureWorkflow = item.selectionPayload?.signatureWorkflow
                ?: PatchProfilePayload.SignatureWorkflow(),
            bundles = item.bundles.ifEmpty {
                restoreBatchBundleRefs(item.selectionPayload)
            },
            state = if (patchedFileMissing || metadataMissing) {
                BatchItemState.FAILED
            } else {
                restoredState
            },
            patcherEngine = item.patcherEngine,
            patcherSessionInfo = item.patcherSessionInfo,
            message = if (patchedFileMissing || metadataMissing) {
                unavailableMessage()
            } else {
                item.message
            },
            patchedFile = patchedFile?.takeIf { !unboundSavedFile && it.isFile },
            installOutcome = installOutcome,
            installMessage = item.installMessage,
            installedPackageName = item.installedPackageName,
            savedForLater = item.savedForLater || item.savedOutput != null,
            savedOutput = item.savedOutput,
            repatchSourcePath = item.repatchSourcePath,
            sourceEntryKey = item.sourceEntryKey,
            profileInstallerToken = item.profileInstallerToken,
            useMount = item.useMount,
            hadPatchFailures = item.hadPatchFailures,
            patchWarnings = item.patchWarnings,
            logLines = item.logLines.takeLast(MAX_LOG_LINES)
        )
    },
    phase = BatchPhase.FINISHED,
    policy = runCatching { BatchInstallPolicy.valueOf(snapshot.policy) }
        .getOrDefault(BatchInstallPolicy.SAVE_ONLY),
    scheduled = snapshot.scheduled,
    queueOrigin = snapshot.restoredQueueOrigin(fromManualRoute),
    requestId = snapshot.requestId,
    progress = 1f,
    restored = true
)

internal fun selectBatchSavedEntryKey(
    packageName: String,
    variantIdentity: String,
    overwriteDisabled: Boolean,
    matchingEntryKey: String?,
    uniqueSuffix: String
): String {
    val baseKey = buildSavedAppEntryKey(packageName, variantIdentity)
    return when {
        overwriteDisabled -> "${baseKey}__${uniqueSuffix}"
        matchingEntryKey != null -> matchingEntryKey
        else -> baseKey
    }
}

// A directory sweep must see the old APK or the committed replacement, never an untracked copy.
internal suspend fun publishBatchApk(
    filesMutex: Mutex,
    source: File,
    target: File,
    persist: suspend () -> Unit
) = filesMutex.withLock {
    PendingPatchedAppReplacement.persistSavedInstall(source, target, persist)
}
