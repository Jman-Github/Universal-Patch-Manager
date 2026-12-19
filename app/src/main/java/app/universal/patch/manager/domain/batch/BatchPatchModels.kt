/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.manager.SignatureMetadataWorkflowProgress
import app.universal.patch.manager.domain.repository.includingStoredOptionRows
import app.universal.patch.manager.patcher.PatcherSessionInfo
import app.universal.patch.manager.patcher.logger.PatchRunWarnings
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.patcherEngineDisplayName
import app.universal.patch.manager.patcher.ProgressEvent
import app.universal.patch.manager.patcher.worker.PatcherMemoryUsage
import app.universal.patch.manager.ui.model.PatcherProgressSnapshot
import app.universal.patch.manager.ui.model.DownloadPatchScope
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.ui.model.missingDownloadOptions
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.PatchSelection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.File

// Code adapted from Morphe, see third-party/NOTICE for more information
// https://github.com/MorpheApp/morphe-manager/pull/795
enum class BatchItemState {
    READY, NEEDS_APK, MISSING_PATCHES, VERSION_MISMATCH, NO_PATCHES, EXCLUDED,
    RUNNING, SUCCEEDED, FAILED, CANCELLED;

    val isRunnable get() = this == READY
    val needsAttention get() =
        this == NEEDS_APK || this == MISSING_PATCHES || this == VERSION_MISMATCH || this == NO_PATCHES
    val isTerminal get() = this == SUCCEEDED || this == FAILED || this == CANCELLED
}

enum class BatchInstallOutcome { INSTALLED, FAILED }

@Serializable
data class BatchBundleRef(
    val uid: Int,
    val name: String,
    val version: String?,
    val patchNames: Set<String>,
    val bundleType: PatchBundleType? = null,
    val usesRevancedPatcher22: Boolean = false,
)

// The saved path can be reused by a later patch of the same package and version.
@Serializable
data class BatchSavedOutput(
    val entryKey: String,
    val packageName: String,
    val version: String,
    val versionCode: Long?,
    val createdAt: Long,
    val sha256: String,
    val repatchSourcePath: String? = null
)

/** Resolve the label from the same preflight snapshot as the picker, without another row update. */
internal fun List<BatchBundleRef>.engineFor(selection: PatchSelection): String? = selection
    .filterValues { it.isNotEmpty() }.keys
    .map { uid -> firstOrNull { it.uid == uid }?.let { it.bundleType to it.usesRevancedPatcher22 } }
    .distinct().singleOrNull()?.let { (type, v22) -> patcherEngineDisplayName(type, v22) }

sealed interface BatchSelectionIssue {
    data object MixedBundles : BatchSelectionIssue
    data object MixedRevancedVersions : BatchSelectionIssue
    data class RequiredOptions(val patches: List<String>) : BatchSelectionIssue
}

/** Only the picker sees this draft. The queue keeps the complete request until Save. */
data class BatchPatchReview(
    val selection: PatchSelection,
    val options: Options,
    val missing: PatchSelection,
    val versionMismatch: Boolean = false,
    val missingSources: PatchSelection = emptyMap(),
    val issue: BatchSelectionIssue? = null,
)

/** Check the final worker selection, including defaults and patches added by installer rules. */
internal fun List<BatchBundleRef>.selectionReview(
    selection: PatchSelection, options: Options, scoped: Map<Int, PatchBundleInfo.Scoped>,
): BatchPatchReview? {
    val active = filter { !selection[it.uid].isNullOrEmpty() }
    fun BatchBundleRef.type() = bundleType ?: scoped[uid]?.bundleType
    val issue = when {
        active.mapNotNull { it.type() }.distinct().size > 1 -> BatchSelectionIssue.MixedBundles
        active.filter { it.type() == PatchBundleType.REVANCED }
            .map { it.usesRevancedPatcher22 }.distinct().size > 1 -> BatchSelectionIssue.MixedRevancedVersions
        else -> selection.missingDownloadOptions(scoped, options).takeIf { it.isNotEmpty() }
            ?.let { BatchSelectionIssue.RequiredOptions(it) }
    } ?: return null
    return BatchPatchReview(selection, options, emptyMap(), issue = issue)
}

data class BatchPatchItem(
    val packageName: String,
    val appName: String,
    val version: String?,
    val versionCode: Long?,
    val input: SelectedApp?,
    val selection: PatchSelection,
    val options: Options,
    val selectionPayload: PatchProfilePayload? = null,
    val bundles: List<BatchBundleRef>,
    val state: BatchItemState,
    val patcherEngine: String? = null,
    val patcherSessionInfo: PatcherSessionInfo = PatcherSessionInfo(),
    val message: String? = null,
    val forceVersionMismatch: Boolean = false,
    val restoreState: BatchItemState? = null,
    val patchedFile: File? = null,
    val installOutcome: BatchInstallOutcome? = null,
    val installMessage: String? = null,
    val installedPackageName: String? = null,
    val installing: Boolean = false,
    val saving: Boolean = false,
    val savedForLater: Boolean = false,
    val repatchSourcePath: String? = null,
    val sourceEntryKey: String? = null,
    val profileInstallerToken: String? = null,
    val signatureWorkflow: PatchProfilePayload.SignatureWorkflow =
        PatchProfilePayload.SignatureWorkflow(),
    val useMount: Boolean = false,
    val hadPatchFailures: Boolean = false,
    val progressEvents: List<ProgressEvent> = emptyList(),
    val patcherProgress: PatcherProgressSnapshot? = null,
    val memoryUsageSamples: List<PatcherMemoryUsage> = emptyList(),
    val logLines: List<String> = emptyList(),
    val signatureInjection: SignatureMetadataWorkflowProgress = SignatureMetadataWorkflowProgress(),
    // The requested target (possibly a saved variant), or the unique row key in a manual queue.
    val key: String = packageName,
    val savedOutput: BatchSavedOutput? = null,
    val patchWarnings: PatchRunWarnings = PatchRunWarnings(),
    // Preflight only; raw legacy options must never be submitted to the worker.
    val pendingMorpheOptions: PatchProfilePayload? = null,
    val apkRequiredPatchKeys: PatchSelection = emptyMap(),
    val patchReview: BatchPatchReview? = null,
    val preserveOnAttach: Boolean = false,
    val followsPickerDefaults: Boolean = false,
    // An unedited restored request can be attached again after source IDs change.
    val restoredRequest: PatchProfilePayload? = null,
    val downloadScope: DownloadPatchScope? = null,
    // Picker saves and version overrides must use the option schema of the attached APK.
    val optionBundles: Map<Int, PatchBundleInfo.Scoped> = emptyMap(),
    // These patches work with the attached build, but a metadata-only replacement would lose it.
    val downloadBuildPatchKeys: PatchSelection = emptyMap(),
    // A picker save replaces this draft, including edits to patches that are now unchecked.
    val optionDraft: Options? = null,
    // Preflight handled this missing input. Only ready items will run.
    val batchDownloadHandled: Boolean = false,
) {
    val batchDownloadFailed get() = batchDownloadHandled && input == null && state == BatchItemState.NEEDS_APK
    internal val canReviewBatchDownload get() = state == BatchItemState.MISSING_PATCHES && canEditPatches &&
        patchReview?.issue != null && !patchReview.versionMismatch && patchReview.missing.isEmpty() &&
        patchReview.missingSources.isEmpty()
    internal val requestOptions: Options get() = optionDraft ?: options
    internal val pickerOptions: Options get() = patchReview?.options ?: requestOptions
    // Null tells the picker to keep following defaults, not to pin the current APK’s patch list.
    internal val pickerSelection: PatchSelection? get() = if (followsPickerDefaults) null else patchReview?.selection ?: selection
    val patchCount get() = selection.values.sumOf { it.size }
    val canAttachInput get() = state.isRunnable || state.needsAttention
    val canEditPatches get() = canAttachInput && input != null && bundles.isNotEmpty() &&
        (state != BatchItemState.NEEDS_APK || patchReview?.missing?.isEmpty() == true)
    val canReplaceInput get() = canAttachInput && input != null && state != BatchItemState.NEEDS_APK
    val canAttachDownloader get() = canAttachInput && (state != BatchItemState.NEEDS_APK || input == null) &&
        !selection.requiresBatchApk(apkRequiredPatchKeys) && !selection.requiresBatchApk(downloadBuildPatchKeys)
    val hasPatchWarnings get() = state == BatchItemState.SUCCEEDED && patchWarnings.count > 0
    val hasAvailablePatchedFile get() =
        state == BatchItemState.SUCCEEDED && patchedFile?.isFile == true
    val needsSaveBeforeLeaving get() =
        hasAvailablePatchedFile &&
            installOutcome != BatchInstallOutcome.INSTALLED &&
            !savedForLater
    val hasProgressDetails get() =
        state == BatchItemState.RUNNING ||
            progressEvents.isNotEmpty() ||
            (state.isTerminal && (
                selectionPayload != null ||
                    hasPatchWarnings ||
                    logLines.isNotEmpty() ||
                    patcherEngine != null ||
                    patcherSessionInfo != PatcherSessionInfo()
                ))
}

/** True when another item in the batch was resolved from the same source entry as [item]. */
internal fun sharesBatchSourceEntry(items: List<BatchPatchItem>, item: BatchPatchItem): Boolean {
    val source = item.sourceEntryKey ?: return false
    return items.any { it.key != item.key && it.sourceEntryKey == source }
}

/** Names of the bundles this item patches with, which tell apart entries for the same app. */
internal fun BatchPatchItem.selectedBundleNames(): String = bundles
    .filter { it.uid in selection.keys }
    .joinToString(", ") { it.name }

enum class BatchInstallPolicy { SAVE_ONLY, INSTALL_AFTER }

enum class BatchPhase { PLANNING, PREFLIGHT, RUNNING, INSTALLING, CANCELLING, FINISHED }

enum class BatchResultStore { USER, AUTOMATIC }

internal data class BatchPlanRequestKey(
    val packageNames: List<String>,
    val manualQueue: Boolean,
    val showExistingResult: Boolean,
    val scheduled: Boolean,
    val requestId: String?
)

internal fun batchPlanRequestKey(
    packageNames: List<String>,
    manualQueue: Boolean = false,
    showExistingResult: Boolean = false,
    scheduled: Boolean = false,
    requestId: String? = null
) = BatchPlanRequestKey(
    packageNames = packageNames.distinct(),
    manualQueue = manualQueue,
    showExistingResult = showExistingResult,
    scheduled = scheduled,
    requestId = requestId
)

internal val BatchPhase.blocksBatchReplacement: Boolean
    get() = this != BatchPhase.FINISHED

internal fun canOpenBatchPlan(
    current: BatchRunState?,
    currentRequestKey: BatchPlanRequestKey?,
    requestedKey: BatchPlanRequestKey
): Boolean {
    if (current == null || !current.phase.blocksBatchReplacement) return true
    return currentRequestKey?.matchesBatchPlanRequest(requestedKey) ?: current.matchesRequest(requestedKey)
}

internal fun BatchPlanRequestKey.matchesBatchPlanRequest(
    requested: BatchPlanRequestKey
): Boolean = packageNames == requested.packageNames &&
    manualQueue == requested.manualQueue &&
    showExistingResult == requested.showExistingResult &&
    scheduled == requested.scheduled &&
    (requested.requestId == null || requestId == requested.requestId)

internal fun batchResultStore(scheduled: Boolean): BatchResultStore =
    if (scheduled) BatchResultStore.AUTOMATIC else BatchResultStore.USER

internal fun allowsInteractiveBatchActivity(scheduled: Boolean): Boolean = !scheduled

internal fun shouldPersistBatchOutputImmediately(scheduled: Boolean): Boolean = scheduled

enum class BatchQueueOrigin { PLANNED, LIVE_MANUAL, RESTORED_MANUAL }

data class BatchRunState(
    val items: List<BatchPatchItem>,
    val phase: BatchPhase,
    val policy: BatchInstallPolicy,
    val scheduled: Boolean = false,
    val requestId: String? = null,
    val activeIndex: Int? = null,
    val progress: Float = 0f,
    val detail: String? = null,
    val restored: Boolean = false,
    val activeInstallKey: String? = null,
    // Keep the completed outcome until Start; Save-and-leave must not persist an unrun retry.
    val resultBeforeRetry: BatchRunState? = null,
    val queueOrigin: BatchQueueOrigin = BatchQueueOrigin.PLANNED,
    // Unavailable-result rows describe a navigation error, not a patch request.
    val resultUnavailable: Boolean = false,
) {
    val canRetry get() = phase == BatchPhase.FINISHED && !resultUnavailable && items.any {
        it.state == BatchItemState.FAILED || it.state == BatchItemState.CANCELLED
    }
    val activeItem get() = activeIndex?.let(items::getOrNull)
    val runnable get() = items.filter { it.state.isRunnable }
    val succeeded get() = items.count { it.state == BatchItemState.SUCCEEDED }
    val failed get() = items.count { it.state == BatchItemState.FAILED }
    val skipped get() = items.count {
        it.state.needsAttention || it.state == BatchItemState.EXCLUDED
    }
    val processed get() = items.count { it.state.isTerminal }
    val total get() = items.count {
        it.state.isRunnable || it.state.isTerminal || it.state == BatchItemState.RUNNING
    }
    val patchedItems get() = items.filter(BatchPatchItem::hasAvailablePatchedFile)
    val unsavedPatchedItems get() = items.filter(BatchPatchItem::needsSaveBeforeLeaving)
}

internal fun unavailableBatchResult(packageNames: List<String>, message: String) = BatchRunState(
    items = packageNames.distinct().map { packageName ->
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
            message = message
        )
    },
    phase = BatchPhase.FINISHED,
    policy = BatchInstallPolicy.SAVE_ONLY,
    restored = true,
    resultUnavailable = true,
)

/** Planned screens carry the original target keys. Manual screens and result notifications carry
 * input package names (manual row keys may be package#N). A notification's navigation UUID
 * identifies the new screen, not the result stored by the worker. */
internal fun BatchRunState.matchesRequest(request: BatchPlanRequestKey): Boolean {
    if (scheduled != request.scheduled) return false
    if (request.showExistingResult) {
        if (phase != BatchPhase.FINISHED) return false
    } else if (request.manualQueue != (queueOrigin != BatchQueueOrigin.PLANNED) ||
        !matchesBatchResultSession(requestId, request.requestId)
    ) return false
    val byPackage = request.manualQueue || request.showExistingResult
    return items.mapTo(mutableSetOf()) { if (byPackage) it.packageName else it.key } == request.packageNames.toSet()
}

internal fun BatchRunState.canInstallBatchItem(item: BatchPatchItem): Boolean =
    (phase == BatchPhase.RUNNING || phase == BatchPhase.FINISHED) &&
        item.hasAvailablePatchedFile &&
        !item.saving &&
        item.installOutcome != BatchInstallOutcome.INSTALLED &&
        items.none { it.installing } &&
        !(phase == BatchPhase.RUNNING && items.any { other ->
            // Installing now would replace the installed app another entry still patches from.
            other.key != item.key &&
                other.packageName == item.packageName &&
                other.input is SelectedApp.Installed &&
                (other.state == BatchItemState.READY || other.state == BatchItemState.RUNNING)
        })

internal fun interruptBatchItemInstall(
    state: BatchRunState,
    key: String,
    message: String
): BatchRunState = state.copy(
    activeInstallKey = null,
    items = state.items.map { item ->
        if (item.key == key && item.installing) {
            item.copy(
                installOutcome = BatchInstallOutcome.FAILED,
                installMessage = message,
                installing = false
            )
        } else item
    }
)

private fun BatchRunState.installedDuringBatch(packageName: String): Boolean = items.any {
    it.installOutcome == BatchInstallOutcome.INSTALLED &&
        (it.installedPackageName?.takeIf(String::isNotBlank) ?: it.packageName) == packageName
}

/** Installed inputs are reopened by package name. Even an identical version can now be a sibling's output. */
internal fun BatchRunState.installedInputForRetry(
    queued: SelectedApp.Installed,
    current: SelectedApp.Installed?,
    managedInstall: Boolean,
    retainedOriginal: SelectedApp.Local?,
): SelectedApp? {
    if (queued.version.isBlank() || queued.versionCode == null) return null
    if (current == queued && !managedInstall && !installedDuringBatch(queued.packageName)) return queued
    return retainedOriginal?.takeIf {
        it.packageName == queued.packageName && it.version == queued.version && it.versionCode == queued.versionCode
    }
}

internal fun BatchRunState.canStartBatchPatch(): Boolean =
    phase == BatchPhase.PREFLIGHT &&
        items.none { it.saving } &&
        runnable.isNotEmpty() &&
        // An excluded sibling can also be re-enabled after retry planning.
        (resultBeforeRetry == null || runnable.none {
            it.input is SelectedApp.Installed && resultBeforeRetry.installedDuringBatch(it.input.packageName)
        }) &&
        // A retry belongs to the original batch; successful siblings must not be patched again.
        (scheduled || isUserBatchSelectionAllowed(if (resultBeforeRetry != null) items.size else items.count {
            it.state.isRunnable || it.batchDownloadFailed || (it.batchDownloadHandled && it.canReviewBatchDownload)
        }))

/** Claim preflight before dispatching the worker; a second Start must not replace its job. */
internal fun MutableStateFlow<BatchRunState?>.claimBatchStart(): BatchRunState? = getAndUpdate { state ->
    if (state?.canStartBatchPatch() == true) state.copy(phase = BatchPhase.RUNNING, progress = 0f, resultBeforeRetry = null) else state
}?.takeIf { it.canStartBatchPatch() }

internal fun BatchRunState.resultForSaveAndLeave(): BatchRunState =
    if (phase == BatchPhase.PREFLIGHT) resultBeforeRetry ?: this else this

// Check the new plan, not the old picker snapshot. Restored requests may have no build metadata yet.
internal fun BatchPatchItem.acceptsAttachment(source: SelectedApp): Boolean =
    state != BatchItemState.NEEDS_APK || (source !is SelectedApp.Download && source !is SelectedApp.Search)

/** A resolved attachment may return after the queue moved, the item changed, or patching started. */
internal fun BatchRunState.withResolvedAttachment(target: BatchPatchItem, resolved: BatchPatchItem): BatchRunState? {
    if (phase != BatchPhase.PREFLIGHT || !target.canAttachInput || target.key != resolved.key) return null
    val index = items.indexOfFirst { it === target }
    if (index < 0) return null
    return copy(items = items.toMutableList().apply { this[index] = resolved })
}

internal fun reorderBatchItems(
    items: List<BatchPatchItem>,
    keys: List<String>
): List<BatchPatchItem> {
    val order = keys.distinct().withIndex().associate { it.value to it.index }
    return items.withIndex()
        .sortedWith(
            compareBy<IndexedValue<BatchPatchItem>> {
                order[it.value.key] ?: Int.MAX_VALUE
            }.thenBy { it.index }
        )
        .map { it.value }
}

internal fun finishInterruptedInstallState(
    state: BatchRunState,
    message: String
): BatchRunState {
    if (state.phase == BatchPhase.CANCELLING || state.phase == BatchPhase.FINISHED) {
        return state
    }
    val interruptedKey = state.activeInstallKey
        ?: state.activeItem?.key
    return state.copy(
        phase = BatchPhase.FINISHED,
        activeIndex = null,
        activeInstallKey = null,
        detail = null,
        items = state.items.map { item ->
            if (item.key == interruptedKey && item.installing) {
                item.copy(
                    installOutcome = BatchInstallOutcome.FAILED,
                    installMessage = message,
                    installing = false
                )
            } else {
                item.copy(installing = false)
            }
        }
    )
}

@Serializable
data class BatchResultSnapshot(
    val completedAt: Long,
    val policy: String,
    val scheduled: Boolean,
    val items: List<BatchResultItemSnapshot>,
    val requestId: String? = null,
    val manualQueue: Boolean? = null,
)

internal fun BatchResultSnapshot.restoredQueueOrigin(fromManualRoute: Boolean): BatchQueueOrigin {
    // Older snapshots didn't record their origin. Only manual queues use package#N item keys.
    val manual = manualQueue ?: (fromManualRoute || items.any { row -> row.key?.startsWith(row.packageName + "#") == true })
    return if (!scheduled && manual) BatchQueueOrigin.RESTORED_MANUAL else BatchQueueOrigin.PLANNED
}

/** Old planned snapshots stored the input package as the row key. Recover an exact route
 * target only when the stored source is evidence for it; never guess between sibling variants. */
internal fun BatchResultSnapshot.forRequest(request: BatchPlanRequestKey): BatchResultSnapshot {
    if (manualQueue != null || request.manualQueue || request.showExistingResult ||
        restoredQueueOrigin(false) != BatchQueueOrigin.PLANNED
    ) return this
    val targets = request.packageNames.toSet()
    return copy(items = items.map { row ->
        if ((row.key == null || row.key == row.packageName) && row.packageName !in targets &&
            row.sourceEntryKey != null && row.sourceEntryKey in targets
        ) {
            row.copy(key = row.sourceEntryKey)
        } else row
    })
}

internal fun matchesBatchResultSession(
    snapshotRequestId: String?,
    requestedRequestId: String?
): Boolean = requestedRequestId == null || snapshotRequestId == requestedRequestId

@Serializable
data class BatchResultItemSnapshot(
    val packageName: String,
    val appName: String,
    val version: String?,
    val versionCode: Long?,
    val selectionPayload: PatchProfilePayload? = null,
    val bundles: List<BatchBundleRef> = emptyList(),
    val state: String,
    val message: String?,
    val patchedFilePath: String?,
    val installOutcome: String?,
    val installMessage: String?,
    val installedPackageName: String?,
    val savedForLater: Boolean = false,
    val repatchSourcePath: String? = null,
    val sourceEntryKey: String? = null,
    val profileInstallerToken: String? = null,
    val useMount: Boolean = false,
    val hadPatchFailures: Boolean = true,
    val patcherEngine: String? = null,
    val patcherSessionInfo: PatcherSessionInfo = PatcherSessionInfo(),
    val logLines: List<String> = emptyList(),
    // Results saved before queue items had their own keys fall back to the package name.
    val key: String? = null,
    val savedOutput: BatchSavedOutput? = null,
    val patchWarnings: PatchRunWarnings = PatchRunWarnings(),
    val preserveOnAttach: Boolean = false,
    val followsPickerDefaults: Boolean = false,
    val downloadScope: DownloadPatchScope? = null,
)

// Include source identities for options-only bundles without selecting any of their patches.
internal val BatchPatchItem.preflightSelection: PatchSelection
    get() = selection + (requestOptions.keys - selection.keys).associateWith { emptySet<String>() }

internal fun PatchProfilePayload.withBatchPreflightOptions(
    item: BatchPatchItem, pending: PatchProfilePayload? = item.pendingMorpheOptions,
): PatchProfilePayload {
    // A held snapshot already has its raw options. Current UIDs may now identify different sources.
    if (item.selectionPayload != null && (item.input == null || item.restoredRequest != null)) return this
    val rows = pending.includingStoredOptionRows(item.requestOptions)?.bundles ?: return this
    return copy(bundles = bundles.map { bundle ->
        bundle.copy(options = buildMap {
            putAll(bundle.options)
            for (row in rows) if (row.bundleUid == bundle.bundleUid) {
                for ((key, values) in row.options) put(key, get(key).orEmpty() + values)
            }
        })
    })
}

/** Store what the picker displayed. Only untouched defaults may be recomputed for another APK. */
internal fun BatchPatchItem.withPickerConfiguration(
    selection: PatchSelection, options: Options, followsDefaults: Boolean = false,
    pendingOptions: PatchProfilePayload? = pendingMorpheOptions,
    reviewed: BatchPatchReview? = null,
    allowUniversal: Boolean = downloadScope?.allowUniversal ?: true,
): BatchPatchItem {
    val needsApk = selection.requiresBatchApk(apkRequiredPatchKeys)
    // A stale picker result must not make a still-incomplete request runnable or editable.
    if ((patchReview != null || needsApk) && selection.any { (uid, keys) ->
            val available = bundles.firstOrNull { it.uid == uid }?.patchNames.orEmpty()
            // A new source can reuse both a UID and a patch name. Only the current review can accept it.
            val replacements = reviewed?.takeIf { it === patchReview }?.missingSources?.get(uid).orEmpty()
            keys.any { it !in available || (it in patchReview?.missing?.get(uid).orEmpty() &&
                it !in patchReview?.selection?.get(uid).orEmpty() && it !in replacements) }
        }) return this
    val selectedOptions = options.forBatchSelection(selection)
    val mismatch = (state == BatchItemState.VERSION_MISMATCH || patchReview?.versionMismatch == true) &&
        !forceVersionMismatch
    val review = if (needsApk) {
        BatchPatchReview(selection, options, emptyMap(), mismatch)
    } else {
        bundles.selectionReview(selection, options, optionBundles)?.copy(versionMismatch = mismatch)
    }
    // Waiting for the manifest does not turn a reset into a request for both builds.
    val useDefaults = followsDefaults && options.values.all { it.isEmpty() }
    return copy(
        selection = selection,
        options = selectedOptions,
        optionDraft = options.takeUnless { it == selectedOptions },
        pendingMorpheOptions = pendingOptions,
        // An edit made here can be undone without attaching an APK. Unresolved attachments have no draft.
        patchReview = review,
        selectionPayload = null,
        restoredRequest = null,
        downloadScope = if (useDefaults || !allowUniversal) {
            DownloadPatchScope(followsDefaults = useDefaults, allowUniversal = allowUniversal)
        } else null,
        patcherEngine = if (needsApk) null else bundles.engineFor(selection),
        patcherSessionInfo = PatcherSessionInfo(),
        message = null,
        hadPatchFailures = false,
        progressEvents = emptyList(),
        patcherProgress = null,
        memoryUsageSamples = emptyList(),
        logLines = emptyList(),
        patchWarnings = PatchRunWarnings(),
        preserveOnAttach = !useDefaults,
        followsPickerDefaults = useDefaults,
        state = when {
            needsApk -> BatchItemState.NEEDS_APK
            review != null -> BatchItemState.MISSING_PATCHES
            mismatch -> BatchItemState.VERSION_MISMATCH
            selection.isEmpty() -> BatchItemState.NO_PATCHES
            else -> BatchItemState.READY
        }
    )
}

internal fun BatchPatchItem.withVersionOverride(): BatchPatchItem {
    if (state != BatchItemState.VERSION_MISMATCH) return this
    val needsBuild = selection.requiresBatchApk(apkRequiredPatchKeys)
    if (input == null || needsBuild) return copy(state = BatchItemState.NEEDS_APK,
        preserveOnAttach = preserveOnAttach || (needsBuild && !followsPickerDefaults), forceVersionMismatch = false)
    val review = patchReview ?: bundles.selectionReview(selection, requestOptions, optionBundles)
    if (review != null) return copy(state = BatchItemState.MISSING_PATCHES,
        patchReview = review.copy(versionMismatch = true), forceVersionMismatch = false)
    return copy(state = if (patchCount == 0) BatchItemState.NO_PATCHES else BatchItemState.READY,
        forceVersionMismatch = true)
}

internal fun ManualBatchPatchEntry.failedPlanItem(message: String) = BatchPatchItem(
    key = key,
    packageName = input.packageName,
    appName = input.packageName,
    version = input.version,
    versionCode = input.versionCode,
    input = input,
    selection = selection,
    options = options,
    useMount = useMount,
    signatureWorkflow = signatureWorkflow ?: PatchProfilePayload.SignatureWorkflow(),
    sourceEntryKey = sourceEntryKey,
    preserveOnAttach = preserveOnAttach,
    followsPickerDefaults = !preserveOnAttach,
    pendingMorpheOptions = pendingMorpheOptions,
    restoredRequest = restoredRequest,
    selectionPayload = restoredRequest,
    downloadScope = downloadScope,
    bundles = emptyList(),
    state = BatchItemState.FAILED,
    message = message
)

internal fun BatchPatchItem.toManualRetryEntry(): ManualBatchPatchEntry? = input?.let { attached ->
    ManualBatchPatchEntry(input = attached, selection = selection, options = requestOptions, useMount = useMount,
        signatureWorkflow = signatureWorkflow, sourceEntryKey = sourceEntryKey, key = key,
        pendingMorpheOptions = pendingMorpheOptions, preserveOnAttach = preserveOnAttach,
        restoredRequest = restoredRequest, downloadScope = downloadScope)
}

/** The result stores the manual request, not the APK. Require an attachment rather than
 * resolving a display/queue key as a package or borrowing a new queue entry's settings. */
internal fun BatchPatchItem.forRestoredManualRetry(): BatchPatchItem? {
    if (selectionPayload == null || selection.isEmpty()) return null
    return BatchPatchItem(
        packageName = packageName, appName = appName, version = version, versionCode = versionCode,
        key = key, input = null, selection = selection, options = emptyMap(), bundles = bundles,
        state = BatchItemState.NEEDS_APK, selectionPayload = selectionPayload,
        pendingMorpheOptions = selectionPayload, preserveOnAttach = !followsPickerDefaults,
        downloadScope = downloadScope,
        followsPickerDefaults = followsPickerDefaults,
        sourceEntryKey = sourceEntryKey, signatureWorkflow = signatureWorkflow,
        profileInstallerToken = profileInstallerToken, useMount = useMount,
    )
}

/** Result snapshots never own an input. Retrying a sibling must not expose Force/Ready on this item. */
internal fun BatchPatchItem.forRetryPreflight(): BatchPatchItem = when {
    input != null || state.isTerminal -> this
    state == BatchItemState.EXCLUDED -> copy(restoreState = BatchItemState.NEEDS_APK)
    else -> copy(state = BatchItemState.NEEDS_APK, forceVersionMismatch = false)
}

internal fun restoreBatchSelection(
    payload: PatchProfilePayload?
): PatchSelection = buildMap {
    // Several recorded rows may now resolve to one source.
    for (row in payload?.bundles.orEmpty()) if (row.patches.isNotEmpty()) {
        put(row.bundleUid, get(row.bundleUid).orEmpty() + row.patches)
    }
}

internal fun restoreBatchBundleRefs(
    payload: PatchProfilePayload?
): List<BatchBundleRef> = payload?.bundles
    ?.map { bundle ->
        BatchBundleRef(
            uid = bundle.bundleUid,
            name = bundle.displayName
                ?.takeIf(String::isNotBlank)
                ?: bundle.sourceName?.takeIf(String::isNotBlank)
                ?: "Bundle ${bundle.bundleUid}",
            version = bundle.version?.takeIf(String::isNotBlank),
            patchNames = bundle.patches.toSet()
        )
    }
    .orEmpty()

internal fun takeLastWithinCharacterBudget(
    lines: List<String>,
    maxCharacters: Int
): List<String> {
    if (lines.isEmpty() || maxCharacters <= 0) return emptyList()
    val retained = ArrayDeque<String>()
    var usedCharacters = 0
    for (line in lines.asReversed()) {
        val separatorCharacters = if (retained.isEmpty()) 0 else 1
        val availableCharacters = maxCharacters - usedCharacters - separatorCharacters
        if (availableCharacters <= 0) break
        val retainedLine = if (line.length <= availableCharacters) {
            line
        } else {
            line.takeLast(availableCharacters)
        }
        retained.addFirst(retainedLine)
        usedCharacters += retainedLine.length + separatorCharacters
        if (retainedLine.length < line.length) break
    }
    return retained.toList()
}

internal fun retainedBatchOutputPaths(
    json: Json,
    serializedSnapshots: Iterable<String>
): Set<String> = decodedBatchResultItems(json, serializedSnapshots)
    .mapNotNull(BatchResultItemSnapshot::patchedFilePath)
    .filter(String::isNotBlank)
    .toSet()

internal fun retainedBatchRepatchSourcePaths(
    json: Json,
    serializedSnapshots: Iterable<String>
): Set<String> = decodedBatchResultItems(json, serializedSnapshots)
    .mapNotNull(BatchResultItemSnapshot::repatchSourcePath)
    .filter(String::isNotBlank)
    .toSet()

internal fun retainedBatchSelectionPayloads(
    json: Json,
    serializedSnapshots: Iterable<String>
): List<PatchProfilePayload> = decodedBatchResultItems(json, serializedSnapshots)
    .mapNotNull(BatchResultItemSnapshot::selectionPayload)
    .toList()

private fun decodedBatchResultItems(
    json: Json,
    serializedSnapshots: Iterable<String>
): Sequence<BatchResultItemSnapshot> = serializedSnapshots
    .asSequence()
    .filter(String::isNotBlank)
    .mapNotNull { serialized ->
        runCatching {
            json.decodeFromString<BatchResultSnapshot>(serialized)
        }.getOrNull()
    }
    .flatMap { snapshot -> snapshot.items.asSequence() }
