package app.universal.patch.manager.ui.viewmodel

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.universal.patch.manager.BuildConfig
import app.universal.patch.manager.R
import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.domain.installer.root.SavedDowngradeApproval
import app.universal.patch.manager.service.RootMountTaskService
import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.installer.InstallCancelledException
import app.universal.patch.manager.domain.installer.InstallResult as PackageInstallResult
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.installer.RootInstaller
import app.universal.patch.manager.domain.installer.SessionDeadException
import app.universal.patch.manager.domain.installer.SessionInstaller
import app.universal.patch.manager.domain.installer.ShizukuInstaller
import app.universal.patch.manager.domain.installer.usesPersistedPlayStoreMountMode
import app.universal.patch.manager.domain.installer.root.RootMountOperation
import app.universal.patch.manager.domain.installer.root.RootMountPhase
import app.universal.patch.manager.domain.installer.root.RootMountRequest
import app.universal.patch.manager.domain.installer.root.RootMountResult
import app.universal.patch.manager.domain.installer.root.RootMountSuspension
import app.universal.patch.manager.domain.installer.root.RootMountTransactionCoordinator
import app.universal.patch.manager.domain.installer.root.RootRecoveryState
import app.universal.patch.manager.domain.installer.root.installAsPlayStoreWithMountRollback
import app.universal.patch.manager.domain.installer.root.launchExternalInstallerWithMountFinalization
import app.universal.patch.manager.domain.installer.root.reinstallMountedStockAsPlayStore
import app.universal.patch.manager.domain.installer.root.restore
import app.universal.patch.manager.domain.installer.root.retire
import app.universal.patch.manager.domain.installer.root.requireSuccess
import app.universal.patch.manager.domain.installer.root.suspendRootMountForPackageInstall
import app.universal.patch.manager.domain.repository.InstalledAppRepository
import app.universal.patch.manager.domain.repository.PendingHistoricalSavedEntry
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.domain.repository.resolveSavedSelection
import app.universal.patch.manager.domain.repository.repairDisplacedSource
import app.universal.patch.manager.domain.repository.repairAppliedSource
import app.universal.patch.manager.domain.repository.toPayload
import app.universal.patch.manager.domain.repository.toSignatureMap
import app.universal.patch.manager.domain.repository.withSavedAppMutation
import app.universal.patch.manager.domain.repository.profileSignature
import app.universal.patch.manager.domain.batch.batchOriginalPackageName
import app.universal.patch.manager.domain.batch.hasBatchShortcutTarget
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.PLAY_STORE_INSTALLER_PACKAGE
import app.universal.patch.manager.util.PatchSelection
import app.universal.patch.manager.util.buildSavedAppEntryKey
import app.universal.patch.manager.util.buildSavedAppVariantIdentity
import app.universal.patch.manager.util.isSavedAppEntryForPackage
import app.universal.patch.manager.util.savedAppBasePackage
import app.universal.patch.manager.util.savedApkAbiLabel
import app.universal.patch.manager.util.savedAppLauncherShortcutCapacity
import app.universal.patch.manager.util.sha256OrNull
import app.universal.patch.manager.util.supportsRootMount
import app.universal.patch.manager.util.simpleMessage
import app.universal.patch.manager.util.tag
import app.universal.patch.manager.util.awaitUserConfirmation
import app.universal.patch.manager.domain.installer.root.RootRestoreDowngradeTarget
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.util.toast
import app.universal.patch.manager.util.showInstallProgressToast
import app.universal.patch.manager.util.versionCodeFor
import app.universal.patch.manager.util.withRepeatingInstallToast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.withLock
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import ru.solrudev.ackpine.session.Session
import ru.solrudev.ackpine.session.await
import ru.solrudev.ackpine.session.parameters.Confirmation
import ru.solrudev.ackpine.uninstaller.PackageUninstaller
import ru.solrudev.ackpine.uninstaller.UninstallFailure
import ru.solrudev.ackpine.uninstaller.createSession

internal suspend fun savedMountActivated(
    execute: suspend ((RootMountPhase) -> Unit) -> RootMountResult,
    probe: suspend () -> Boolean,
    onDowngrade: ((SavedDowngradeApproval) -> Unit)? = null,
    onCommittedCancellation: suspend () -> Unit = {}
): Boolean {
    // Corrupt-state cleanup can succeed without mounting. Only a verified mount reaches COMPLETED.
    var completed = false
    try {
        val result = execute { completed = it == RootMountPhase.COMPLETED }
        if (result is RootMountResult.RequiresDowngradeConfirmation && onDowngrade != null) {
            onDowngrade(requireNotNull(result.approval))
            return false
        }
        result.requireSuccess()
        currentCoroutineContext().ensureActive()
    } catch (cancelled: CancellationException) {
        // The IO dispatcher can discard the successful result after the durable commit.
        if (completed) publishSavedMount(cancelled, onCommittedCancellation)
        throw cancelled
    }
    return completed || probe()
}

internal suspend fun publishSavedMount(
    interruptedBy: Exception? = null,
    persist: suspend () -> Unit
) {
    // The selected build is already active. Keep both package locks until its files and rows agree.
    try {
        withContext(NonCancellable) { persist() }
    } catch (error: Exception) {
        if (interruptedBy == null) throw error
        interruptedBy.addSuppressed(error)
    }
    if (interruptedBy == null) currentCoroutineContext().ensureActive()
}

internal fun RootMountResult.reportMountRecovery(update: (Boolean) -> Unit): RootMountResult = apply {
    // A rollback can verify the visible build even though the requested operation failed.
    when (this) {
        is RootMountResult.RecoveredToPreviousMount -> update(true)
        is RootMountResult.RecoveredToStock -> update(false)
        is RootMountResult.Failure -> when (recoveryState) {
            RootRecoveryState.PREVIOUS_MOUNT -> update(true)
            RootRecoveryState.STOCK -> update(false)
            RootRecoveryState.NONE -> Unit
        }
        else -> Unit
    }
}

internal suspend fun withSavedMountRefreshOnFailure(
    probe: suspend () -> Boolean,
    update: (Boolean) -> Unit,
    onRestored: suspend () -> Unit = {},
    reinstall: suspend () -> Exception?
): Exception? = try {
    reinstall()
} catch (failure: Exception) {
    // Attribution can leave stock visible even when cancellation interrupted the reinstall.
    val mounted = try {
        withContext(NonCancellable) { probe() }
    } catch (cancelled: CancellationException) {
        if (failure is CancellationException) throw failure
        cancelled.addSuppressed(failure)
        throw cancelled
    } catch (_: Exception) {
        null
    }
    mounted?.let(update)
    if (mounted == true) publishSavedMount(failure, onRestored)
    throw failure
}

// Sorting and a confirmed version-code backfill do not replace the selected build.
internal fun InstalledApp.matchesActionRow(row: InstalledApp?, resolvedVersionCode: Long?): Boolean {
    if (row == null) return false
    val selected = copy(sortOrder = row.sortOrder)
    return row == selected || (versionCode == null && row == selected.copy(versionCode = resolvedVersionCode))
}

internal fun InstalledApp.remappedActionRow(
    current: InstalledApp?,
    payload: PatchProfilePayload,
    resolvedVersionCode: Long?
): InstalledApp? = current?.takeIf { matchesActionRow(it, resolvedVersionCode) }
    ?.copy(selectionPayload = payload)

internal suspend fun InstalledApp.persistSelectionRemap(
    repository: InstalledAppRepository,
    selection: PatchSelection,
    payload: PatchProfilePayload,
    resolvedVersionCode: Long?
): InstalledApp? = withSavedAppMutation(currentPackageName) {
    val current = repository.get(currentPackageName)
    val updated = remappedActionRow(current, payload, resolvedVersionCode)
        ?: return@withSavedAppMutation null
    repository.addOrUpdate(
        updated.currentPackageName,
        updated.originalPackageName,
        updated.version,
        updated.installType,
        selection,
        payload,
        customInstallerPackageName = updated.customInstallerPackageName
    )
    updated
}

// Room deletes by package key. A replacement can commit before the list or details refresh.
internal suspend fun InstalledApp.isCurrentForDelete(
    lookup: suspend (String) -> InstalledApp?,
    resolvedVersionCode: () -> Long?
): Boolean {
    val current = lookup(currentPackageName)
    return matchesActionRow(current, resolvedVersionCode())
}

class InstalledAppInfoViewModel(request: Request) : ViewModel(), KoinComponent {
    data class Request(
        val packageName: String,
        val quickAction: Boolean = false,
        val dashboardMounts: DashboardMountIndicators? = null
    )

    enum class MountOperation { UNMOUNTING, MOUNTING, REPAIRING }

    private val context: Application by inject()
    private val pm: PM by inject()
    private val installedAppRepository: InstalledAppRepository by inject()
    private val patchBundleRepository: PatchBundleRepository by inject()
    private val prefs: PreferencesManager by inject()
    val rootInstaller: RootInstaller by inject()
    private val rootMountCoordinator: RootMountTransactionCoordinator by inject()
    private val installerManager: InstallerManager by inject()
    private val sessionInstaller: SessionInstaller by inject()
    private val ackpineUninstaller: PackageUninstaller = get()
    private val shizukuInstaller: ShizukuInstaller by inject()
    private val filesystem: Filesystem by inject()
    private var launchedActivity: CompletableDeferred<ActivityResult>? = null
    private val launchActivityChannel = Channel<Intent>()
    val launchActivityFlow = launchActivityChannel.receiveAsFlow()
    private var expectedInstallSignature: ByteArray? = null
    private var baselineInstallSignature: ByteArray? = null
    private var pendingExternalInstall: InstallerManager.InstallPlan.External? = null
    private var pendingExternalMountSuspension: RootMountSuspension? = null
    private var pendingExternalMountFinalizationJob: Job? = null
    private var externalInstallFinalizationJob: Job? = null
    private var externalInstallTimeoutJob: Job? = null
    private var internalInstallTimeoutJob: Job? = null
    private var installPreparationJob: Job? = null
    private var externalInstallBaseline: Pair<Long?, Long?>? = null
    private var externalInstallStartTime: Long? = null
    private var externalPackageWasPresentAtStart: Boolean = false
    private var installProgressToastJob: Job? = null
    private var installProgressToast: Toast? = null
    private var uninstallProgressToastJob: Job? = null
    private var uninstallProgressToast: Toast? = null
    private var deferInstallProgressToasts = false
    private var deferUninstallProgressToasts = false
    private var pendingSignatureMismatch: SignatureMismatchInstall? = null

    internal class SignatureMismatchInstall(
        val app: InstalledApp,
        val packageName: String,
        val token: InstallerManager.Token?,
        private val sha256: String
    ) {
        fun matches(cached: InstalledApp?, stored: InstalledApp?, code: Long?, digest: String?): Boolean =
            digest == sha256 && app.matchesActionRow(cached, code) && app.matchesActionRow(stored, code)
    }

    var isInstalling by mutableStateOf(false)
        private set
    var isDeletingSavedRootApp by mutableStateOf(false)
        private set

    lateinit var onBackClick: () -> Unit

    var installedApp: InstalledApp? by mutableStateOf(null)
        private set
    var appInfo: PackageInfo? by mutableStateOf(null)
        private set
    var hasLoadedAppInfo by mutableStateOf(false)
        private set
    var appLabel: String? by mutableStateOf(null)
        private set
    var customInstallerLabel: String? by mutableStateOf(null)
        private set
    var appliedPatches: PatchSelection? by mutableStateOf(null)
    private var onSavedMountPersisted: ((String) -> Boolean)? = null
    private val dashboardMounts = request.dashboardMounts
    internal var quickMounts: DashboardMountIndicators? = null
    private val mountObservations get() = dashboardMounts ?: quickMounts
    private var confirmedMountPackage: String? = request.packageName
    private var mountIndicator by mutableStateOf(false)
    var isMounted: Boolean
        get() = mountIndicator
        private set(value) = recordMountState(value)

    private fun recordMountState(value: Boolean, verifiedPackage: String? = null) {
        mountIndicator = value
        val app = installedApp ?: return
        if (verifiedPackage == null) {
            quickMounts?.recordQuickState(app, value, confirmedMountPackage)
            return
        }
        val indicators = mountObservations
        val publish = indicators?.detailsResult(app, verifiedPackage, value)
        if (app.installType != InstallType.MOUNT) {
            // A fallback copy after a missing row is not confirmation of a conversion.
            confirmedMountPackage = null
            onSavedMountPersisted = publish?.let { confirm ->
                { target ->
                    if (target == verifiedPackage) confirmedMountPackage = target
                    // A quick action can finish after its dashboard has been disposed.
                    if (mountObservations === indicators) confirm(target) else mountIndicator
                }
            }
        }
    }

    private fun recordMountProbe(pkg: String, mounted: Boolean, order: Long?) {
        val app = installedApp
        val indicators = mountObservations
        mountIndicator = if (indicators != null && order != null && app?.installType == InstallType.MOUNT &&
            app.currentPackageName == pkg && app.supportsRootMount(pkg) &&
            confirmedMountPackage == pkg
        ) {
            indicators.record(pkg, mounted, order)
        } else {
            mounted
        }
    }

    var isPlayStoreInstallerSource by mutableStateOf(false)
        private set
    var isInstalledOnDevice by mutableStateOf(false)
        private set
    var hasSavedCopy by mutableStateOf(false)
        private set
    var savedFileExtension by mutableStateOf("apk")
        private set
    var displayedVersionCode by mutableStateOf<Long?>(null)
        private set
    var savedApkAbiLabel by mutableStateOf<String?>(null)
        private set
    var mountOperation: MountOperation? by mutableStateOf(null)
        private set
    val isRootMountBusy: Boolean
        get() = mountOperation != null || isInstalling || isDeletingSavedRootApp
    var mountWarning: MountWarningState? by mutableStateOf(null)
        private set
    var mountVersionMismatchMessage: String? by mutableStateOf(null)
        private set
    var installResult: InstallResult? by mutableStateOf(null)
        private set
    var signatureMismatchPackage by mutableStateOf<String?>(null)
        private set

    val primaryInstallerIsMount: Boolean
        get() = installerManager.baseInstallerToken(installerManager.getPrimaryToken()) ==
            InstallerManager.Token.AutoSaved
    val supportsRootMount: Boolean
        get() {
            val app = installedApp ?: return false
            return app.supportsRootMount(appInfo?.packageName)
        }
    val primaryInstallerToken: InstallerManager.Token
        get() = installerManager.getPrimaryToken()

    init {
        viewModelScope.launch {
            val app = installedAppRepository.get(request.packageName)
            installedApp = app
            try {
                if (app != null) {
                    // refreshAppState already reads the mount indicator without requiring a working CLI.
                    refreshAppState(app)
                    if (request.quickAction) {
                        // The dashboard keys its open prompt to the selected row. Resolve patches
                        // without changing that row while a quick action is waiting for confirmation.
                        val (_, selection) = resolveAppliedSelection(app)
                        if (installedApp == app) {
                            appliedPatches = selection
                        }
                    } else {
                        currentAppliedSelection(app)
                    }
                }
            } finally {
                hasLoadedAppInfo = true
            }
        }
    }

    fun showMountWarning(action: MountWarningAction, reason: MountWarningReason) {
        mountWarning = MountWarningState(action, reason)
    }

    fun clearMountWarning() {
        mountWarning = null
    }

    fun cancelOngoingInstall() {
        if (externalInstallFinalizationJob != null) return
        if (
            pendingExternalInstall?.token == InstallerManager.Token.PlayStore &&
            pendingExternalMountSuspension != null
        ) {
            return
        }
        installPreparationJob?.cancel()
        finalizePendingExternalMount(installed = false)
        pendingExternalInstall?.let(installerManager::cleanup)
        pendingExternalInstall = null
        dismissSignatureMismatchPrompt()
        externalInstallTimeoutJob?.cancel()
        internalInstallTimeoutJob?.cancel()
        externalInstallBaseline = null
        externalInstallStartTime = null
        stopInstallProgressToasts()
        installResult = null
        isInstalling = false
    }

    fun performMountWarningAction() {
        when (val warning = mountWarning) {
            null -> Unit
            else -> when (warning.reason) {
                MountWarningReason.PRIMARY_IS_MOUNT_FOR_NON_MOUNT_APP -> when (warning.action) {
                    MountWarningAction.INSTALL,
                    MountWarningAction.UPDATE -> installSavedApp()
                    MountWarningAction.UNINSTALL -> {
                        val app = installedApp
                        if (app?.installType == InstallType.MOUNT || isMounted) {
                            mountOrUnmount()
                        } else {
                            uninstallSavedInstallation()
                        }
                    }
                }

                MountWarningReason.PRIMARY_NOT_MOUNT_FOR_MOUNT_APP -> when (warning.action) {
                    MountWarningAction.INSTALL,
                    MountWarningAction.UPDATE -> installSavedApp()
                    MountWarningAction.UNINSTALL -> uninstallSavedInstallation()
                }
            }
        }
        mountWarning = null
    }

    private suspend fun resolveAppliedSelection(app: InstalledApp) = withContext(Dispatchers.IO) {
        val storedSelection = installedAppRepository.getAppliedPatches(app.currentPackageName)
        val payload = app.selectionPayload ?: return@withContext app to storedSelection
        val sources = patchBundleRepository.sources.first()
        val signatures = patchBundleRepository.allBundlesInfoFlow.first().toSignatureMap()
        // A read must not replace the saved app or require a retained Repatch input.
        val (recordedPayload, mergedSelection) = payload.resolveSavedSelection(storedSelection, sources, signatures)
        app.copy(selectionPayload = recordedPayload) to mergedSelection
    }

    private suspend fun currentAppliedSelection(app: InstalledApp) = withContext(Dispatchers.Main) {
        val current = installedApp?.takeIf { it.currentPackageName == app.currentPackageName }
        if (current != null) appliedPatches?.let { return@withContext current to it }
        val resolved = resolveAppliedSelection(current ?: app)
        if (current != null && installedApp === current) {
            installedApp = resolved.first
            appliedPatches = resolved.second
        }
        resolved
    }

    suspend fun getRepatchSelection(): PatchSelection? {
        val app = installedApp ?: return null
        return currentAppliedSelection(app).second
    }

    fun setAutoPatchEnabledForApp(enabled: Boolean) =
        viewModelScope.launch(Dispatchers.Default) {
            val app = installedApp ?: return@launch
            installedAppRepository.setAutoPatchTarget(app, enabled)
        }

    fun setLauncherShortcutEnabledForApp(enabled: Boolean) =
        viewModelScope.launch(Dispatchers.Default) {
            val app = installedApp ?: return@launch
            prefs.setSavedAppLauncherShortcutEnabled(
                packageName = batchOriginalPackageName(app),
                enabled = enabled,
                capacity = savedAppLauncherShortcutCapacity(context)
            )
        }

    private suspend fun resolveDevicePackageName(
        app: InstalledApp,
        savedApk: File? = null
    ): String {
        if (app.installType != InstallType.SAVED) return app.currentPackageName
        val resolvedFromApk = (savedApk ?: savedApkFile(app))
            ?.let(pm::getPackageInfo)
            ?.packageName
            ?.takeIf { it.isNotBlank() }
        return resolvedFromApk
            ?: app.originalPackageName.takeIf { it.isNotBlank() }
            ?: savedAppBasePackage(app.currentPackageName)
    }

    private fun resolveDevicePackageNameFromState(app: InstalledApp): String {
        if (app.installType != InstallType.SAVED) return app.currentPackageName
        return appInfo?.packageName
            ?.takeIf { it.isNotBlank() }
            ?: app.originalPackageName.takeIf { it.isNotBlank() }
            ?: savedAppBasePackage(app.currentPackageName)
    }

    fun launch() {
        val app = installedApp ?: return
        if (!isInstalledOnDevice) {
            context.toast(context.getString(R.string.saved_app_launch_unavailable))
        } else {
            pm.launch(resolveDevicePackageNameFromState(app))
        }
    }

    fun dismissMountVersionMismatch() {
        mountVersionMismatchMessage = null
    }

    private fun markInstallSuccess(message: String) {
        stopInstallProgressToasts()
        internalInstallTimeoutJob?.cancel()
        installResult = InstallResult.Success(message)
        isInstalling = false
    }

    private suspend fun persistInstallMetadata(
        installType: InstallType,
        versionName: String? = null,
        packageNameOverride: String? = null,
        customInstallerPackageName: String? = null
    ) {
        val (app, selection) = currentAppliedSelection(installedApp ?: return)
        val sourceEntryKey = app.currentPackageName
        val sourceInstallType = app.installType
        val selectionPayload = app.selectionPayload?.withPatchTimeIfMissing(app.createdAt)
        val targetPackage = packageNameOverride ?: resolveDevicePackageName(app)
        val installedInfo = pm.getPackageInfo(targetPackage)
        val resolvedVersion = versionName ?: installedInfo?.versionName ?: app.version
        val resolvedVersionCode = app.versionCode?.takeIf { resolvedVersion == app.version }
            ?: savedApkFile(app)?.let(pm::getPackageInfo)?.versionCodeFor(resolvedVersion)
            ?: installedInfo?.versionCodeFor(resolvedVersion)
        val newVariantIdentity = buildSavedAppVariantIdentity(
            appVersion = resolvedVersion,
            selectionPayload = selectionPayload,
            patchSelection = selection,
            useMount = app.useMount
        )
        val keepSavedHistory = prefs.enableSavedApps.get() && prefs.disableSavedAppOverwrite.get()
        val matchingSavedEntries = if (keepSavedHistory) {
            emptyList()
        } else {
            installedAppRepository.getByInstallType(InstallType.SAVED).filter { savedEntry ->
                savedEntry.currentPackageName != targetPackage &&
                    isSavedAppEntryForPackage(savedEntry.currentPackageName, targetPackage) &&
                    savedVariantIdentity(savedEntry) == newVariantIdentity &&
                    installedAppRepository.savedApkMatchesPackage(savedEntry, targetPackage)
            }
        }

        // Archived payloads can refer to unavailable bundles. Keep them in the profile
        // and variant identity, but only persist AppliedPatch rows for local bundle IDs.
        val availableIds = patchBundleRepository.sources.first().map { it.uid }.toSet()
        val persistableSelection = selection.filterKeys { it in availableIds }
        val persistReplacement: suspend () -> Unit = {
            installedAppRepository.addOrUpdate(
                currentPackageName = targetPackage,
                originalPackageName = app.originalPackageName,
                version = resolvedVersion,
                installType = installType,
                patchSelection = persistableSelection,
                selectionPayload = selectionPayload,
                useMount = app.useMount,
                updateUseMount = true,
                customInstallerPackageName = customInstallerPackageName,
                repatchSourcePath = app.repatchSourcePath,
                updateRepatchSource = true,
                versionCode = resolvedVersionCode,
                updateVersionCode = true
            )
        }
        if (sourceInstallType == InstallType.SAVED) {
            withContext(Dispatchers.IO) {
                val source = filesystem.getPatchedAppFile(sourceEntryKey, app.version)
                val target = filesystem.getPatchedAppFile(targetPackage, resolvedVersion)
                // Matching patch settings do not imply identical APKs or Repatch inputs.
                val history = if (keepSavedHistory && sourceEntryKey == targetPackage) {
                    null
                } else {
                    prepareReplacedInstalledVariant(targetPackage, newVariantIdentity, keepSavedHistory)
                }
                try {
                    installedAppRepository.patchedAppFilesMutex.withLock {
                        PendingPatchedAppReplacement.persistSavedInstall(source, target) {
                            if (history != null) history.commitWith(targetPackage, persistReplacement)
                            else persistReplacement()
                        }
                    }
                } finally {
                    history?.discard()
                }
                if (history == null) installedAppRepository.pruneRepatchInputs()
            }
        } else {
            persistReplacement()
            installedAppRepository.pruneRepatchInputs()
        }

        val targetHasRetainedRepatchInput = installedAppRepository.get(targetPackage)
            ?.repatchSourcePath
            ?.takeIf(String::isNotBlank)
            ?.let(::File)
            ?.isFile == true
        val preservedSavedEntry = if (!targetHasRetainedRepatchInput) {
            sequenceOf(app.takeIf { sourceInstallType == InstallType.SAVED })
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
                tag,
                "Keeping saved entry $preservedSavedEntryKey because its Repatch input was not retained for $targetPackage"
            )
        }
        val savedEntryCleanupTarget = preservedSavedEntryKey ?: targetPackage

        // Installing from a saved entry can migrate from a synthetic key
        // (for example, package__saved_<bundle-hash>) to the real package name.
        // Remove the old saved row only after its Repatch source is safely transferred.
        if (
            sourceInstallType == InstallType.SAVED &&
            sourceEntryKey != targetPackage &&
            sourceEntryKey != preservedSavedEntryKey
        ) {
            installedAppRepository.migrateAutoPatchTarget(
                sourceEntryKey,
                savedEntryCleanupTarget
            )
            installedAppRepository.deleteMigratedSavedEntry(app)
        }
        if (installType != InstallType.SAVED && !keepSavedHistory) {
            collapseMatchingSavedEntriesForInstalledVariant(
                packageName = targetPackage,
                installedPackageName = targetPackage,
                variantIdentity = newVariantIdentity,
                preservedEntryKey = preservedSavedEntryKey
            )
        }
        try {
            installedAppRepository.pruneRetainedOriginals()
        } catch (error: Exception) {
            Log.w(tag, "Failed to prune retained original APKs", error)
        }

        val persistedApp = installedAppRepository.get(targetPackage)
        val updatedApp = persistedApp ?: app.copy(
            currentPackageName = targetPackage,
            version = resolvedVersion,
            installType = installType
        )
        installedApp = updatedApp
        if (sourceInstallType != InstallType.MOUNT && installType == InstallType.MOUNT &&
            persistedApp?.installType == InstallType.MOUNT && persistedApp.currentPackageName == targetPackage &&
            persistedApp.supportsRootMount(targetPackage) && isMounted
        ) {
            // The picker can also convert a regular install. Publish once the mount row exists.
            onSavedMountPersisted?.invoke(targetPackage)?.let { mountIndicator = it }
        }
        onSavedMountPersisted = null
        refreshAppState(updatedApp)
    }

    private suspend fun prepareReplacedInstalledVariant(
        targetPackage: String,
        newVariantIdentity: String,
        keepSavedHistory: Boolean
    ): PendingHistoricalSavedEntry? {
        val existingTargetEntry = installedAppRepository.get(targetPackage) ?: return null
        val existingIdentity = savedVariantIdentity(existingTargetEntry)
        if (!keepSavedHistory) {
            if (existingIdentity == newVariantIdentity) return null
            val alreadySaved = installedAppRepository.getByInstallType(InstallType.SAVED).any { saved ->
                saved.currentPackageName != targetPackage &&
                    isSavedAppEntryForPackage(saved.currentPackageName, targetPackage) &&
                    savedVariantIdentity(saved) == existingIdentity
            }
            if (alreadySaved) return null
        }
        return installedAppRepository.prepareHistoricalSavedEntry(
            sourceApp = existingTargetEntry,
            targetPackageName = buildSavedAppEntryKey(targetPackage, existingIdentity)
        )
    }

    private suspend fun savedVariantIdentity(app: InstalledApp): String {
        val (resolved, selection) = resolveAppliedSelection(app)
        return buildSavedAppVariantIdentity(
            appVersion = resolved.version,
            selectionPayload = resolved.selectionPayload,
            patchSelection = selection,
            useMount = resolved.useMount
        )
    }

    private suspend fun collapseMatchingSavedEntriesForInstalledVariant(
        packageName: String,
        installedPackageName: String,
        variantIdentity: String,
        preservedEntryKey: String? = null
    ) {
        val cleanupTargetPackageName = preservedEntryKey ?: installedPackageName
        installedAppRepository.getByInstallType(InstallType.SAVED)
            .filter { savedEntry ->
                savedEntry.currentPackageName != installedPackageName &&
                    savedEntry.currentPackageName != preservedEntryKey &&
                    isSavedAppEntryForPackage(savedEntry.currentPackageName, packageName)
            }
            .forEach { savedEntry ->
                if (savedVariantIdentity(savedEntry) != variantIdentity ||
                    !installedAppRepository.savedApkMatchesPackage(savedEntry, packageName)
                ) return@forEach
                installedAppRepository.migrateAutoPatchTarget(
                    savedEntry.currentPackageName,
                    cleanupTargetPackageName
                )
                installedAppRepository.deleteMigratedSavedEntry(savedEntry)
            }
    }

    private suspend fun tryPersistInstallMetadata(
        installType: InstallType,
        versionName: String? = null,
        packageNameOverride: String? = null,
        customInstallerPackageName: String? = null
    ): Boolean = try {
        val app = checkNotNull(installedApp)
        if (installType == InstallType.MOUNT) {
            publishSavedMount {
                persistInstallMetadata(installType, versionName, packageNameOverride, customInstallerPackageName)
            }
        } else {
            val target = packageNameOverride ?: resolveDevicePackageName(app)
            withSavedAppMutation(app.currentPackageName, target) {
                check(isCurrentSavedEntry(app)) { context.getString(R.string.saved_app_install_missing) }
                persistInstallMetadata(installType, versionName, target, customInstallerPackageName)
            }
        }
        true
    } catch (cancelled: CancellationException) {
        stopInstallProgressToasts()
        throw cancelled
    } catch (error: Exception) {
        Log.e(tag, "Failed to save metadata after installing the saved app", error)
        val detail = error.simpleMessage()?.takeIf(String::isNotBlank)
            ?: context.getString(R.string.patched_app_save_failed_toast)
        markInstallFailure(context.getString(R.string.batch_patch_metadata_save_failed, detail))
        false
    }

    private fun markInstallFailure(message: String) {
        stopInstallProgressToasts()
        stopUninstallProgressToasts()
        internalInstallTimeoutJob?.cancel()
        installResult = InstallResult.Failure(message)
        isInstalling = false
    }

    private fun markUninstallFailure(message: String) {
        stopInstallProgressToasts()
        stopUninstallProgressToasts()
        internalInstallTimeoutJob?.cancel()
        installResult = InstallResult.UninstallError(message)
        isInstalling = false
    }

    private fun showSignatureMismatchPrompt(selection: SignatureMismatchInstall?) {
        stopInstallProgressToasts()
        installResult = null
        isInstalling = false
        if (selection == null) {
            markInstallFailure(context.getString(R.string.saved_app_install_missing))
            return
        }
        installerManager.retainedPackageHint(selection.packageName)?.let { hint ->
            markInstallFailure(hint)
            return
        }
        pendingSignatureMismatch = selection
        signatureMismatchPackage = selection.packageName
    }

    private suspend fun SignatureMismatchInstall.isCurrentLocked(): Boolean {
        val digest = withContext(Dispatchers.IO) { savedApkFile(app)?.sha256OrNull() }
        val current = installedAppRepository.get(app.currentPackageName)
        return matches(installedApp, current, displayedVersionCode, digest)
    }

    private suspend fun SignatureMismatchInstall.requireCurrent(plan: InstallerManager.InstallPlan? = null) {
        try {
            check(withSavedAppMutation(app.currentPackageName, packageName) { isCurrentLocked() }) {
                context.getString(R.string.saved_app_install_missing)
            }
        } catch (error: Exception) {
            if (plan is InstallerManager.InstallPlan.External) installerManager.cleanup(plan)
            throw error
        }
    }

    private fun startInstallProgressToasts(mounting: Boolean = false) {
        if (deferInstallProgressToasts) return
        if (installProgressToastJob?.isActive == true) return
        isInstalling = true
        val messageRes = if (mounting) R.string.mounting_ellipsis else R.string.installing_ellipsis
        installProgressToastJob = viewModelScope.launch {
            while (isActive) {
                installProgressToast?.cancel()
                installProgressToast = context.showInstallProgressToast(context.getString(messageRes))
                delay(INSTALL_PROGRESS_TOAST_INTERVAL_MS)
            }
        }
    }

    private fun stopInstallProgressToasts() {
        installProgressToastJob?.cancel()
        installProgressToastJob = null
        installProgressToast?.cancel()
        installProgressToast = null
        internalInstallTimeoutJob?.cancel()
        deferInstallProgressToasts = false
        if (pendingExternalInstall == null) {
            isInstalling = false
        }
    }

    private fun enableInstallProgressToasts() {
        if (!deferInstallProgressToasts) return
        deferInstallProgressToasts = false
        startInstallProgressToasts()
    }

    private fun startUninstallProgressToasts() {
        if (deferUninstallProgressToasts) return
        if (uninstallProgressToastJob?.isActive == true) return
        uninstallProgressToastJob = viewModelScope.launch {
            while (isActive) {
                uninstallProgressToast?.cancel()
                uninstallProgressToast = context.showInstallProgressToast(context.getString(R.string.uninstalling_ellipsis))
                delay(INSTALL_PROGRESS_TOAST_INTERVAL_MS)
            }
        }
    }

    private fun stopUninstallProgressToasts() {
        uninstallProgressToastJob?.cancel()
        uninstallProgressToastJob = null
        uninstallProgressToast?.cancel()
        uninstallProgressToast = null
        deferUninstallProgressToasts = false
    }

    private fun enableUninstallProgressToasts() {
        if (!deferUninstallProgressToasts) return
        deferUninstallProgressToasts = false
        startUninstallProgressToasts()
    }

    private fun launchUninstallConfirmationToast(session: Session<*>): Job =
        viewModelScope.launch {
            if (session.awaitUserConfirmation()) {
                enableUninstallProgressToasts()
            }
        }

    private suspend fun runAckpineUninstall(
        packageName: String
    ): Session.State.Completed<UninstallFailure> {
        val session = ackpineUninstaller.createSession(packageName) {
            confirmation = Confirmation.IMMEDIATE
        }
        val toastJob = launchUninstallConfirmationToast(session)
        return try {
            withContext(Dispatchers.IO) {
                session.await()
            }
        } finally {
            toastJob.cancel()
        }
    }

    fun handleActivityResult(result: ActivityResult) {
        launchedActivity?.complete(result)
    }

    fun installSavedApp(token: InstallerManager.Token? = null) = startSavedInstall(token, null)

    private fun startSavedInstall(
        token: InstallerManager.Token?,
        retry: SignatureMismatchInstall?,
        downgrade: SavedMountRetry? = null
    ) = viewModelScope.launch {
        if (isRootMountBusy || rootRestoreNeedsDowngradeConfirmation ||
            installPreparationJob != null || pendingSignatureMismatch != null
        ) return@launch
        val app = downgrade?.app ?: retry?.app ?: installedApp ?: return@launch
        val selectedToken = token ?: installerManager.getPrimaryToken()
        if (installerManager.baseInstallerToken(selectedToken) == InstallerManager.Token.AutoSaved) {
            RootMountTaskService.protect(context, coroutineContext)
        }

        val apk = savedApkFile(app)
        if (apk == null) {
            markInstallFailure(context.getString(R.string.saved_app_install_missing))
            return@launch
        }
        isInstalling = true
        val targetPackage: String
        val sourceLabel: String?
        installPreparationJob = currentCoroutineContext()[Job]
        val selection: SignatureMismatchInstall?
        val (plan, signatureMismatch) = try {
            finalizePendingExternalMount(installed = false)
            awaitPendingExternalMountFinalization()
            pendingExternalInstall?.let(installerManager::cleanup)
            pendingExternalInstall = null
            externalInstallTimeoutJob?.cancel()
            externalInstallBaseline = null
            externalInstallStartTime = null
            val label = appLabel
            val (resolvedPackage, resolvedLabel) = withContext(Dispatchers.IO) {
                resolveDevicePackageName(app, apk) to (label ?: pm.getArchiveLabel(apk))
            }
            targetPackage = resolvedPackage
            sourceLabel = resolvedLabel
            if (retry != null) {
                check(targetPackage == retry.packageName) { context.getString(R.string.saved_app_install_missing) }
                retry.requireCurrent()
            }
            val allowMount = app.supportsRootMount(targetPackage)
            if (token != null && installerManager.baseInstallerToken(token) == InstallerManager.Token.AutoSaved) {
                check(allowMount) { context.getString(R.string.root_mount_renamed_package_not_supported) }
            }
            val resolvedPlan = if (token != null) {
                installerManager.resolvePlanForToken(
                    token = token,
                    target = InstallerManager.InstallTarget.SAVED_APP,
                    sourceFile = apk,
                    expectedPackage = targetPackage,
                    sourceLabel = sourceLabel,
                    allowMount = allowMount
                ) ?: run {
                    markInstallFailure(context.getString(R.string.install_app_fail, context.getString(R.string.installer_status_not_supported)))
                    return@launch
                }
            } else {
                installerManager.resolvePlan(
                    InstallerManager.InstallTarget.SAVED_APP,
                    apk,
                    targetPackage,
                    sourceLabel,
                    allowMount = allowMount
                )
            }
            // A session conflict can arrive after AutoPatch has replaced the same file.
            selection = retry ?: if (resolvedPlan is InstallerManager.InstallPlan.Internal ||
                (resolvedPlan !is InstallerManager.InstallPlan.Mount && isInstalledOnDevice)
            ) {
                installerManager.inspectPreparedPlan(resolvedPlan) {
                    if (installerManager.apkSignatureChecksEnabled) apk.sha256OrNull() else null
                }?.let { SignatureMismatchInstall(app, targetPackage, token, it) }
            } else null
            val signatureMismatch = resolvedPlan !is InstallerManager.InstallPlan.Mount &&
                isInstalledOnDevice &&
                installerManager.inspectPreparedPlan(resolvedPlan) { hasSignatureMismatch(targetPackage, apk) }
            // Plan preparation can suspend or stage a copy. Discard a stale retry before dispatch.
            retry?.requireCurrent(resolvedPlan)
            resolvedPlan to signatureMismatch
        } catch (cancelled: CancellationException) {
            isInstalling = false
            throw cancelled
        } catch (error: Exception) {
            markInstallFailure(context.getString(R.string.install_app_fail, error.simpleMessage()))
            return@launch
        } finally {
            installPreparationJob = null
        }
        if (signatureMismatch) {
            if (plan is InstallerManager.InstallPlan.External) installerManager.cleanup(plan)
            showSignatureMismatchPrompt(selection)
            return@launch
        }
        deferInstallProgressToasts = plan is InstallerManager.InstallPlan.Internal
        startInstallProgressToasts(mounting = plan is InstallerManager.InstallPlan.Mount)
        when (plan) {
            is InstallerManager.InstallPlan.Internal -> {
                if (!pm.requestInstallPackagesPermission()) {
                    val hint = installerManager.formatFailureHint(PackageInstaller.STATUS_FAILURE_BLOCKED, null)
                        ?: context.getString(R.string.installer_hint_blocked)
                    markInstallFailure(context.getString(R.string.install_app_fail, hint))
                    return@launch
                }
                val result = try {
                    sessionInstaller.install(apk, targetPackage, ::enableInstallProgressToasts)
                } catch (_: InstallCancelledException) {
                    stopInstallProgressToasts()
                    isInstalling = false
                    return@launch
                } catch (_: SessionDeadException) {
                    launchExternalInstaller {
                        installerManager.createSystemFallbackPlan(
                            target = InstallerManager.InstallTarget.SAVED_APP,
                            sourceFile = apk,
                            expectedPackage = targetPackage,
                            sourceLabel = sourceLabel
                        )
                    }
                    return@launch
                }
                when (result) {
                    PackageInstallResult.Success -> {
                        if (!tryPersistInstallMetadata(InstallType.DEFAULT, app.version)) return@launch
                        isMounted = false
                        markInstallSuccess(context.getString(R.string.saved_app_install_success))
                    }

                    is PackageInstallResult.Conflict -> {
                        if (installerManager.apkSignatureChecksEnabled &&
                            installerManager.isSignatureMismatch(result.message)
                        ) {
                            showSignatureMismatchPrompt(selection)
                        } else {
                            val hint = installerManager.formatFailureHint(
                                PackageInstaller.STATUS_FAILURE_CONFLICT,
                                result.message
                            )
                            val message = hint
                                ?: result.message
                                ?: context.getString(R.string.installer_hint_conflict_generic)
                            markInstallFailure(context.getString(R.string.install_app_fail, message))
                        }
                    }

                    is PackageInstallResult.Failure -> {
                        val hint = installerManager.formatFailureHint(
                            result.status,
                            result.message
                        )
                        val message = hint
                            ?: result.message
                            ?: context.getString(R.string.installer_hint_generic)
                        markInstallFailure(context.getString(R.string.install_app_fail, message))
                    }
                }
            }

            is InstallerManager.InstallPlan.Mount -> {
                try {
                    withSavedAppMutation(app.currentPackageName, targetPackage) {
                        check(isCurrentSavedEntry(app)) { context.getString(R.string.saved_app_install_missing) }
                        RootMountTaskService.protect(context, currentCoroutineContext())
                        check(app.supportsRootMount(targetPackage)) {
                            context.getString(R.string.root_mount_renamed_package_not_supported)
                        }
                        val packageInfo = pm.getPackageInfo(apk)
                            ?: throw Exception("Failed to load application info")
                        if (SplitApkPreparer.isSplitArchive(apk) || packageInfo.splitNames?.isNotEmpty() == true) {
                            mountVersionMismatchMessage = context.getString(R.string.mount_split_not_supported)
                            return@withSavedAppMutation
                        }
                        val versionName = packageInfo.versionName ?: ""
                        val label = pm.getArchiveLabel(apk, packageInfo)
                            ?: appLabel
                            ?: packageInfo.packageName

                        check(packageInfo.packageName == targetPackage)
                        val request = RootMountRequest(
                            packageName = targetPackage,
                            userId = android.os.Process.myUid() / 100_000,
                            operation = RootMountOperation.SWITCH_PATCHED_BUILD,
                            patchedApk = apk,
                            expectedVersionName = versionName,
                            expectedVersionCode = pm.getVersionCode(packageInfo),
                            label = label
                        )
                        var confirmation: SavedMountRetry? = null
                        val mounted = withSavedInstallStock(app, request, downgrade?.approval) { prepared ->
                            executeSavedMount(prepared) { approval ->
                                confirmation = SavedMountRetry(app, plan.installAsPlayStore, approval)
                            }
                        }
                        if (confirmation != null) {
                            pendingSavedDowngrade = confirmation
                            return@withSavedAppMutation
                        }
                        recordMountState(mounted, packageInfo.packageName)
                        check(mounted) { context.getString(R.string.install_app_fail_missing_stock) }
                        val refreshedVersion = packageInfo.versionName ?: app.version
                        val sourceAttributionError = if (plan.installAsPlayStore) {
                            withSavedMountRefreshOnFailure(
                                probe = { rootInstaller.isAppMounted(packageInfo.packageName) },
                                update = { recordMountState(it, packageInfo.packageName) },
                                onRestored = {
                                    persistInstallMetadata(InstallType.MOUNT, refreshedVersion, packageInfo.packageName)
                                }
                            ) {
                                reinstallMountedStockAsPlayStore(
                                    context = context,
                                    rootInstaller = rootInstaller,
                                    rootMountCoordinator = rootMountCoordinator,
                                    packageName = packageInfo.packageName,
                                    userId = android.os.Process.myUid() / 100_000
                                )
                            }
                        } else null
                        val persistedInstallerPackageName =
                            PLAY_STORE_INSTALLER_PACKAGE.takeIf {
                                plan.installAsPlayStore && sourceAttributionError == null
                            }
                        val persisted = tryPersistInstallMetadata(
                            InstallType.MOUNT,
                            refreshedVersion,
                            packageInfo.packageName,
                            customInstallerPackageName = persistedInstallerPackageName
                        )
                        if (!persisted) return@withSavedAppMutation
                        isPlayStoreInstallerSource = usesPersistedPlayStoreMountMode(
                            InstallType.MOUNT,
                            persistedInstallerPackageName
                        )
                        markInstallSuccess(context.getString(R.string.saved_app_install_success))
                        sourceAttributionError?.let { error ->
                            Log.w(tag, "Failed to record Play Store as the installation source", error)
                            context.toast(
                                context.getString(
                                    R.string.installer_play_store_attribution_failed,
                                    error.simpleMessage() ?: error.javaClass.simpleName.orEmpty()
                                )
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Log.e(tag, "Failed to install saved app with root", e)
                    markInstallFailure(context.getString(R.string.install_app_fail, e.simpleMessage()))
                } finally {
                    stopInstallProgressToasts()
                }
            }

            // Code adapted from Morphe, see third-party/NOTICE for more information
            // https://github.com/MorpheApp/morphe-manager/commit/7e24461c1454b712da4df21440db6f417c94ce58
            is InstallerManager.InstallPlan.RootPlayStore -> {
                try {
                    installAsPlayStoreWithMountRollback(
                        rootInstaller = rootInstaller,
                        rootMountCoordinator = rootMountCoordinator,
                        apkFile = apk,
                        packageName = targetPackage,
                        userId = android.os.Process.myUid() / 100_000
                    )
                    if (!tryPersistInstallMetadata(InstallType.ROOT_PLAY_STORE, app.version)) return@launch
                    isMounted = false
                    markInstallSuccess(context.getString(R.string.saved_app_install_success))
                } catch (cancelled: CancellationException) {
                    stopInstallProgressToasts()
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(tag, "Failed to install saved app as Play Store with root", error)
                    markInstallFailure(
                        context.getString(R.string.install_app_fail, error.simpleMessage().orEmpty())
                    )
                }
            }

            is InstallerManager.InstallPlan.Shizuku -> {
                try {
                    shizukuInstaller.install(apk, targetPackage, plan.installerPackageNameOverride)
                    val installType = if (
                        plan.installerPackageNameOverride == ShizukuInstaller.GOOGLE_PLAY_PACKAGE
                    ) InstallType.SHIZUKU_PLAY_STORE else InstallType.SHIZUKU
                    if (!tryPersistInstallMetadata(installType, app.version)) return@launch
                    isMounted = false
                    markInstallSuccess(context.getString(R.string.saved_app_install_success))
                } catch (cancelled: CancellationException) {
                    stopInstallProgressToasts()
                    throw cancelled
                } catch (error: ShizukuInstaller.InstallerOperationException) {
                    val message = error.message ?: context.getString(R.string.installer_hint_generic)
                    Log.e(tag, "Failed to install saved app with Shizuku", error)
                    markInstallFailure(context.getString(R.string.install_app_fail, message))
                } catch (error: Exception) {
                    Log.e(tag, "Failed to install saved app with Shizuku", error)
                    markInstallFailure(context.getString(R.string.install_app_fail, error.simpleMessage().orEmpty()))
                }
            }

            is InstallerManager.InstallPlan.External -> launchExternalInstaller { plan }
        }
    }

    private suspend fun launchExternalInstaller(preparePlan: suspend () -> InstallerManager.InstallPlan.External) {
        val plan: InstallerManager.InstallPlan.External
        installPreparationJob = currentCoroutineContext()[Job]
        val (baselineInfo, installedSignature, archiveSignature) = try {
            plan = preparePlan()
            try {
                finalizePendingExternalMount(installed = false)
                awaitPendingExternalMountFinalization()
            } catch (error: Exception) {
                installerManager.cleanup(plan)
                throw error
            }
            pendingExternalInstall?.let(installerManager::cleanup)
            pendingExternalInstall = null
            externalInstallTimeoutJob?.cancel()
            internalInstallTimeoutJob?.cancel()

            installerManager.inspectPreparedPlan(plan) {
                Triple(
                    pm.getPackageInfo(plan.expectedPackage),
                    readInstalledSignatureBytes(plan.expectedPackage),
                    readArchiveSignatureBytes(plan.sharedFile)
                )
            }
        } catch (cancelled: CancellationException) {
            isInstalling = false
            throw cancelled
        } catch (error: Exception) {
            markInstallFailure(context.getString(R.string.install_app_fail, error.simpleMessage()))
            return
        } finally {
            installPreparationJob = null
        }
        pendingExternalInstall = plan
        externalInstallStartTime = System.currentTimeMillis()
        externalPackageWasPresentAtStart = baselineInfo != null
        externalInstallBaseline = baselineInfo?.let { info ->
            pm.getVersionCode(info) to info.lastUpdateTime
        }
        baselineInstallSignature = installedSignature
        expectedInstallSignature = archiveSignature
        // Ensure the staged APK still exists; if not, fail fast.
        if (!plan.sharedFile.exists()) {
            installerManager.cleanup(plan)
            pendingExternalInstall = null
            externalPackageWasPresentAtStart = false
            markInstallFailure(context.getString(R.string.install_app_fail, context.getString(R.string.saved_app_install_missing)))
            return
        }
        pendingExternalMountSuspension =
            if (plan.token == InstallerManager.Token.PlayStore) {
                suspendRootMountForPackageInstall(
                    rootInstaller = rootInstaller,
                    rootMountCoordinator = rootMountCoordinator,
                    packageName = plan.expectedPackage,
                    userId = android.os.Process.myUid() / 100_000,
                    recoveryContext = context
                )
            } else {
                null
            }
        startInstallProgressToasts()
        pendingExternalMountSuspension?.let { suspension ->
            var recoveryOwnsCleanup = false
            val installed = try {
                launchExternalInstallerWithMountFinalization(
                    context = context,
                    targetIntent = plan.intent,
                    suspendedMount = suspension,
                    installChanged = {
                        val info = pm.getPackageInfo(plan.expectedPackage)
                        val updated = info?.let {
                            isUpdatedSinceBaseline(
                                it,
                                externalInstallBaseline,
                                externalInstallStartTime
                            )
                        } ?: false
                        val signatureChanged = shouldTreatAsInstalledBySignature(
                            plan.expectedPackage,
                            externalPackageWasPresentAtStart
                        )
                        info != null && (updated || signatureChanged)
                    },
                    activityTimeoutMs = EXTERNAL_INSTALL_TIMEOUT_MS,
                    onRecoveryOwnershipTransferred = { recoveryOwnsCleanup = true },
                    cleanupFile = plan.sharedFile,
                    cleanup = {}
                )
            } catch (error: Throwable) {
                pendingExternalMountSuspension = null
                finishExternalInstallFailure(
                    plan,
                    context.getString(
                        R.string.install_app_fail,
                        error.simpleMessage().orEmpty()
                    ),
                    cleanupPlan = !recoveryOwnsCleanup
                )
                return
            }
            if (pendingExternalInstall != plan) return
            pendingExternalMountSuspension = null
            if (installed) {
                handleExternalInstallSuccess(plan.expectedPackage)
            } else {
                finishExternalInstallFailure(
                    plan,
                    context.getString(
                        R.string.installer_external_finished_no_change,
                        plan.installerLabel
                    )
                )
            }
            return
        }
        if (isInstallerX(plan) && launchedActivity == null) {
            val activityDeferred = CompletableDeferred<ActivityResult>()
            launchedActivity = activityDeferred
            val launchIntent = Intent(plan.intent).apply { removeFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            launchActivityChannel.send(launchIntent)
            monitorExternalInstall(plan)
            viewModelScope.launch {
                try {
                    activityDeferred.await()
                    delay(EXTERNAL_INSTALLER_RESULT_GRACE_MS)
                    if (pendingExternalInstall != plan) return@launch
                    val deadline = System.currentTimeMillis() + EXTERNAL_INSTALLER_POST_CLOSE_TIMEOUT_MS
                    while (pendingExternalInstall == plan && System.currentTimeMillis() < deadline) {
                        if (tryHandleExternalInstallSuccess(plan)) return@launch
                        delay(INSTALL_MONITOR_POLL_MS)
                    }
                    if (pendingExternalInstall != plan) return@launch
                    finishExternalInstallFailure(
                        plan,
                        context.getString(R.string.installer_external_finished_no_change, plan.installerLabel)
                    )
                } finally {
                    if (launchedActivity === activityDeferred) launchedActivity = null
                }
            }
            return
        }

        try {
            ContextCompat.startActivity(context, plan.intent, null)
        } catch (error: ActivityNotFoundException) {
            finalizePendingExternalMount(installed = false)
            installerManager.cleanup(plan)
            pendingExternalInstall = null
            externalInstallTimeoutJob = null
            externalInstallBaseline = null
            internalInstallTimeoutJob = null
            externalInstallStartTime = null
            externalPackageWasPresentAtStart = false
            expectedInstallSignature = null
            baselineInstallSignature = null
            markInstallFailure(context.getString(R.string.install_app_fail, error.simpleMessage()))
            return
        }

        monitorExternalInstall(plan)
    }

    private fun finishExternalInstallFailure(
        plan: InstallerManager.InstallPlan.External,
        message: String,
        cleanupPlan: Boolean = true
    ) {
        if (pendingExternalInstall != plan) return
        finalizePendingExternalMount(installed = false)
        if (cleanupPlan) installerManager.cleanup(plan)
        pendingExternalInstall = null
        externalInstallTimeoutJob?.cancel()
        externalInstallTimeoutJob = null
        externalInstallBaseline = null
        externalInstallStartTime = null
        externalPackageWasPresentAtStart = false
        expectedInstallSignature = null
        baselineInstallSignature = null
        markInstallFailure(message)
    }

    private fun tryHandleExternalInstallSuccess(plan: InstallerManager.InstallPlan.External): Boolean {
        val info = pm.getPackageInfo(plan.expectedPackage)
        val baseline = externalInstallBaseline
        val updatedSinceStart = info?.let { isUpdatedSinceBaseline(it, baseline, externalInstallStartTime) } ?: false
        val signatureChangedToExpected =
            shouldTreatAsInstalledBySignature(plan.expectedPackage, externalPackageWasPresentAtStart)
        if (info != null && (updatedSinceStart || signatureChangedToExpected)) {
            handleExternalInstallSuccess(plan.expectedPackage)
            return true
        }
        return false
    }

    private fun shouldTreatAsInstalledBySignature(packageName: String, packageWasPresentAtStart: Boolean): Boolean {
        val expected = expectedInstallSignature ?: return false
        val current = readInstalledSignatureBytes(packageName) ?: return false
        if (!current.contentEquals(expected)) return false
        val baseline = baselineInstallSignature
        if (packageWasPresentAtStart && baseline == null) return false
        return baseline == null || !baseline.contentEquals(current)
    }

    private fun readInstalledSignatureBytes(packageName: String): ByteArray? = runCatching {
        pm.getSignature(packageName).toByteArray()
    }.getOrNull()

    private fun readArchiveSignatureBytes(file: File): ByteArray? = runCatching {
        val pkgInfo = pm.getPackageInfo(file, includeSigning = true) ?: return null

        val signature: Signature? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.signingInfo?.apkContentsSigners?.firstOrNull()
                    ?: pkgInfo.signatures?.firstOrNull()
            } else {
                pkgInfo.signatures?.firstOrNull()
            }

        signature?.toByteArray()
    }.getOrNull()

    private fun hasSignatureMismatch(packageName: String, file: File): Boolean {
        if (!installerManager.apkSignatureChecksEnabled) return false
        val installed = readInstalledSignatureBytes(packageName) ?: return false
        val expected = readArchiveSignatureBytes(file) ?: return false
        return !installed.contentEquals(expected)
    }

    private fun isInstallerX(plan: InstallerManager.InstallPlan.External): Boolean {
        fun normalize(value: String): String = value.lowercase().filter { it.isLetterOrDigit() }
        val label = normalize(plan.installerLabel)
        val tokenPkg = (plan.token as? InstallerManager.Token.Component)?.componentName?.packageName.orEmpty()
        val componentPkg = plan.intent.component?.packageName.orEmpty()
        val pkg = normalize(if (tokenPkg.isNotBlank()) tokenPkg else componentPkg)
        return "installerx" in label || "installerx" in pkg || pkg.startsWith("comrosaninstaller")
    }

    private fun monitorExternalInstall(plan: InstallerManager.InstallPlan.External) {
        externalInstallTimeoutJob?.cancel()
        externalInstallTimeoutJob = viewModelScope.launch {
            val timeoutAt = System.currentTimeMillis() + EXTERNAL_INSTALL_TIMEOUT_MS
            while (isActive) {
                if (pendingExternalInstall != plan) return@launch

                val info = pm.getPackageInfo(plan.expectedPackage)
                if (info != null) {
                    val baseline = externalInstallBaseline
                    val updatedSinceStart = isUpdatedSinceBaseline(
                        info,
                        baseline,
                        externalInstallStartTime
                    )
                    val signatureChangedToExpected =
                        shouldTreatAsInstalledBySignature(plan.expectedPackage, externalPackageWasPresentAtStart)
                    if (updatedSinceStart || signatureChangedToExpected) {
                        handleExternalInstallSuccess(plan.expectedPackage)
                        return@launch
                    }
                }

                val remaining = timeoutAt - System.currentTimeMillis()
                if (remaining <= 0L) break
                delay(INSTALL_MONITOR_POLL_MS)
            }

            if (pendingExternalInstall == plan) {
                val baseline = externalInstallBaseline
                val startTime = externalInstallStartTime
                val info = pm.getPackageInfo(plan.expectedPackage)
                val updatedSinceStart = info?.let {
                    isUpdatedSinceBaseline(it, baseline, startTime)
                } ?: false
                val signatureChangedToExpected =
                    shouldTreatAsInstalledBySignature(plan.expectedPackage, externalPackageWasPresentAtStart)

                if (info != null && (updatedSinceStart || signatureChangedToExpected)) {
                    handleExternalInstallSuccess(plan.expectedPackage)
                } else {
                    finalizePendingExternalMount(installed = false)
                    installerManager.cleanup(plan)
                    pendingExternalInstall = null
                    externalInstallBaseline = null
                    externalInstallStartTime = null
                    internalInstallTimeoutJob = null
                    externalPackageWasPresentAtStart = false
                    expectedInstallSignature = null
                    baselineInstallSignature = null
                    markInstallFailure(context.getString(R.string.installer_external_timeout, plan.installerLabel))
                }
                externalInstallTimeoutJob = null
            }
        }
    }

    private fun handleExternalInstallSuccess(packageName: String) {
        val plan = pendingExternalInstall ?: return
        if (plan.expectedPackage != packageName) return

        val mountRetirement = retirePendingExternalMount()
        pendingExternalInstall = null
        externalInstallTimeoutJob?.cancel()
        internalInstallTimeoutJob?.cancel()
        externalInstallTimeoutJob = null
        externalInstallBaseline = null
        externalInstallStartTime = null
        externalPackageWasPresentAtStart = false
        expectedInstallSignature = null
        baselineInstallSignature = null

        when (plan.target) {
            InstallerManager.InstallTarget.SAVED_APP -> {
                if (installedApp == null) {
                    installerManager.cleanup(plan)
                    isInstalling = false
                    return
                }
                val customInstallerPackageName =
                    (plan.token as? InstallerManager.Token.Component)
                        ?.componentName
                        ?.packageName
                val finalizationJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        withContext(NonCancellable) {
                            if (!awaitExternalMountRetirement(mountRetirement)) {
                                return@withContext
                            }
                            val attributionError =
                                installerManager.tryFinalizePlayStoreAttribution(plan)
                            val installType = when (plan.token) {
                                InstallerManager.Token.PlayStore -> if (
                                    attributionError == null
                                ) {
                                    InstallType.PLAY_STORE
                                } else {
                                    InstallType.DEFAULT
                                }
                                is InstallerManager.Token.Component -> InstallType.CUSTOM
                                else -> InstallType.DEFAULT
                            }
                            val persisted = tryPersistInstallMetadata(
                                installType,
                                customInstallerPackageName = customInstallerPackageName
                            )
                            if (!persisted) return@withContext
                            isPlayStoreInstallerSource = withContext(Dispatchers.IO) {
                                installType == InstallType.PLAY_STORE &&
                                    pm.isPlayStoreInstallerSource(packageName)
                            }
                            markInstallSuccess(
                                context.getString(
                                    R.string.installer_external_success,
                                    plan.installerLabel
                                )
                            )
                            attributionError?.let { error ->
                                Log.w(
                                    tag,
                                    "Failed to record Play Store as the installation source",
                                    error
                                )
                                context.toast(
                                    context.getString(
                                        R.string.installer_play_store_attribution_failed,
                                        error.simpleMessage()
                                            ?: error.javaClass.simpleName.orEmpty()
                                    )
                                )
                            }
                        }
                    } finally {
                        installerManager.cleanup(plan)
                        if (externalInstallFinalizationJob === this.coroutineContext[Job]) {
                            externalInstallFinalizationJob = null
                        }
                        isInstalling = false
                    }
                }
                externalInstallFinalizationJob = finalizationJob
                finalizationJob.start()
            }

            else -> {
                installerManager.cleanup(plan)
                isInstalling = false
            }
        }
    }

    private fun retirePendingExternalMount(): Deferred<Throwable?>? {
        val suspension = pendingExternalMountSuspension ?: return null
        val previousFinalization = pendingExternalMountFinalizationJob
        pendingExternalMountSuspension = null

        val retirement = CoroutineScope(Dispatchers.Main).async {
            previousFinalization?.join()
            try {
                suspension.retire()
                null
            } catch (error: Throwable) {
                val restoreError = withContext(NonCancellable) {
                    runCatching { suspension.restore() }.exceptionOrNull()
                }
                restoreError?.let(error::addSuppressed)
                if (restoreError != null && pendingExternalMountSuspension == null) {
                    pendingExternalMountSuspension = suspension
                }
                Log.e(tag, "Failed to retire root mount after external install", error)
                error
            }
        }
        pendingExternalMountFinalizationJob = retirement
        return retirement
    }

    private suspend fun awaitExternalMountRetirement(
        retirement: Deferred<Throwable?>?
    ): Boolean {
        val error = retirement?.await()
        if (pendingExternalMountFinalizationJob === retirement) {
            pendingExternalMountFinalizationJob = null
        }
        if (error == null) return true
        markInstallFailure(
            context.getString(
                R.string.failed_to_unmount,
                error.simpleMessage() ?: error.javaClass.simpleName.orEmpty()
            )
        )
        return false
    }

    private suspend fun awaitPendingExternalMountFinalization() {
        val job = pendingExternalMountFinalizationJob ?: return
        job.join()
        if (pendingExternalMountFinalizationJob === job) {
            pendingExternalMountFinalizationJob = null
        }
    }

    private fun finalizePendingExternalMount(installed: Boolean) {
        val suspension = pendingExternalMountSuspension ?: return
        pendingExternalMountSuspension = null
        pendingExternalMountFinalizationJob = CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                withContext(NonCancellable) {
                    if (installed) suspension.retire() else suspension.restore()
                }
            }.onFailure { error ->
                Log.e(tag, "Failed to finalize suspended root mount", error)
            }
        }
    }

    private fun isUpdatedSinceBaseline(
        info: PackageInfo,
        baseline: Pair<Long?, Long?>?,
        startTime: Long?
    ): Boolean {
        val vc = pm.getVersionCode(info)
        val updated = info.lastUpdateTime
        val baseVc = baseline?.first
        val baseUpdated = baseline?.second
        val versionChanged = baseVc != null && vc != baseVc
        val timestampChanged = baseUpdated != null && updated > baseUpdated
        val started = startTime ?: 0L
        val updatedSinceStart = updated >= started && started > 0L
        return versionChanged || timestampChanged || updatedSinceStart
    }

    fun uninstallSavedInstallation(expectedApp: InstalledApp? = null) = viewModelScope.launch {
        val app = installedApp ?: return@launch
        if (!isInstalledOnDevice) return@launch
        val targetPackage = resolveDevicePackageName(app)
        if (expectedApp != null) {
            // Room can commit a mount while the confirmation is open, before the next list emission.
            val current = try {
                installedAppRepository.get(app.currentPackageName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(tag, "Could not verify the saved app before uninstall", error)
                return@launch
            }
            if (installedApp != app || isRootMountBusy) return@launch
            val code = app.versionCode ?: displayedVersionCode
            if (!expectedApp.matchesActionRow(app, code) || !expectedApp.matchesActionRow(current, code)) return@launch
        }
        deferUninstallProgressToasts = true
        startUninstallProgressToasts()
        when (val result = runAckpineUninstall(targetPackage)) {
            is Session.State.Failed<UninstallFailure> -> {
                stopUninstallProgressToasts()
                if (result.failure is UninstallFailure.Aborted) return@launch
                val message = result.failure.message.orEmpty()
                context.toast(context.getString(R.string.uninstall_app_fail, message))
            }

            Session.State.Succeeded -> {
                stopUninstallProgressToasts()
                handleUninstallSuccess(app)
            }
        }
    }

    private suspend fun handleUninstallSuccess(currentApp: InstalledApp) {
        if (currentApp.installType == InstallType.SAVED) {
            refreshAppState(currentApp)
            return
        }

        val hasLocalCopy = withContext(Dispatchers.IO) {
            savedApkFile(currentApp) != null
        }

        if (!hasLocalCopy) {
            installedAppRepository.delete(currentApp)
            onBackClick()
            return
        }

        val (resolved, selection) = currentAppliedSelection(currentApp)

        val updatedApp = withContext(Dispatchers.IO) {
            val sourcesSnapshot = patchBundleRepository.sources.first()
            val availableIds = sourcesSnapshot.map { it.uid }.toSet()
            val persistableSelection = selection.filterKeys { it in availableIds }
            val payload = resolved.selectionPayload
                ?: patchBundleRepository.snapshotSelection(selection)
            installedAppRepository.addOrUpdate(
                currentApp.currentPackageName,
                currentApp.originalPackageName,
                currentApp.version,
                InstallType.SAVED,
                persistableSelection,
                payload,
                useMount = currentApp.useMount,
                updateUseMount = true
            )
            currentApp.copy(
                installType = InstallType.SAVED,
                selectionPayload = payload,
                customInstallerPackageName = null
            )
        }

        installedApp = updatedApp
        appliedPatches = selection
        isMounted = false
        hasSavedCopy = true
        refreshAppState(updatedApp)
    }

    private data class SavedMountRetry(
        val app: InstalledApp,
        val asPlayStore: Boolean,
        val approval: SavedDowngradeApproval
    )

    private var pendingSavedDowngrade by mutableStateOf<SavedMountRetry?>(null)

    // Only an explicit install may replace stock. Repair and automatic remount
    // must never select another build from the retained originals directory.
    private suspend fun withSavedInstallStock(
        app: InstalledApp,
        request: RootMountRequest,
        approval: SavedDowngradeApproval?,
        install: suspend (RootMountRequest) -> Boolean
    ): Boolean = CacheCleanupGuard.withCacheInUse {
        var workspace: File? = null
        try {
            val prepared = withContext(Dispatchers.IO) {
                val pkg = request.packageName
                val version = requireNotNull(request.expectedVersionName).also { require(it.isNotBlank()) }
                val code = requireNotNull(request.expectedVersionCode)
                val installed = pm.getPackageInfo(pkg)
                if (installed != null && installed.versionName == version && pm.getVersionCode(installed) == code) {
                    check(approval == null) { context.getString(R.string.saved_app_install_failed) }
                    return@withContext request.copy(stockApks = stockApksForRootSwitch(pkg))
                }
                val replacement = request.copy(
                    operation = RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                    expectedStockVersionCode = code,
                    downgradeFallbackConfirmed = approval != null,
                    downgradeFallbackStock = approval?.installed,
                    savedDowngrade = approval
                )
                val signer = if (installed == null) null else rootMountCoordinator.stockSignerForInstall(pkg, request.userId)
                val originals = filesystem.findOriginalAppFiles(pkg, version, code)
                // Without an installed signer to compare, do not trust an arbitrary
                // source path from a restored row as a new stock installation.
                val source = app.repatchSourcePath?.takeIf { signer != null }
                    ?.let { SharedApkFiles.resolve(File(it)) }
                for (file in (originals + listOfNotNull(source)).distinct()) {
                    if (!file.isFile || filesystem.isManagedPatchedAppFile(file)) continue
                    val files = try {
                        if (SplitApkPreparer.isSplitArchive(file)) {
                            val dir = Files.createTempDirectory(context.cacheDir.toPath(), "root-stock-").toFile()
                            workspace = dir
                            SplitApkPreparer.extractEntriesForProcessing(file, dir).map { it.file }
                        } else listOf(file)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        emptyList()
                    }
                    if (files.isNotEmpty() && rootMountCoordinator.matchesSavedStock(replacement, files, signer)) {
                        return@withContext replacement.copy(stockApks = files)
                    }
                    workspace?.deleteRecursively()
                    workspace = null
                }
                error(context.getString(R.string.install_app_fail_missing_stock))
            }
            check(isCurrentSavedEntry(app)) { context.getString(R.string.saved_app_install_missing) }
            install(prepared)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { workspace?.deleteRecursively() }
        }
    }

    private suspend fun executeSavedMount(
        request: RootMountRequest,
        onDowngrade: ((SavedDowngradeApproval) -> Unit)? = null
    ): Boolean = savedMountActivated(
        execute = { onPhase ->
            rootMountCoordinator.execute(request, onPhase).reportMountRecovery {
                recordMountState(it, request.packageName)
            }
        },
        onDowngrade = onDowngrade,
        probe = { rootInstaller.isAppMounted(request.packageName) },
        onCommittedCancellation = {
            recordMountState(true, request.packageName)
            if (installedApp?.installType != InstallType.MOUNT) {
                persistInstallMetadata(InstallType.MOUNT, request.expectedVersionName, request.packageName)
            }
        }
    )

    fun remountSavedInstallation() = viewModelScope.launch {
        if (isRootMountBusy) return@launch
        val app = installedApp ?: return@launch
        RootMountTaskService.protect(context, coroutineContext)
        if (app.installType == InstallType.SAVED) {
            installSavedApp(InstallerManager.Token.AutoSaved).join()
            return@launch
        }
        val pkgName = resolveDevicePackageName(app)
        // The coordinator removes any old mount and activates the saved payload as one transaction.
        mountOperation = MountOperation.MOUNTING
        try {
            val mounted = context.withRepeatingInstallToast(R.string.mounting_ellipsis) {
                mountSavedPayload(pkgName, app)
            }
            if (!mounted) {
                context.toast(context.getString(R.string.saved_app_install_failed))
                return@launch
            }
            context.toast(context.getString(R.string.mounted))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            context.toast(context.getString(R.string.failed_to_mount, e.simpleMessage()))
            Log.e(tag, "Failed to remount", e)
        } finally {
            try {
                if (mountOperation == MountOperation.MOUNTING) {
                    val order = mountObservations?.beginObservation()
                    recordMountProbe(pkgName, rootInstaller.isAppMounted(pkgName), order)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the last known indicator if the post-operation probe is unavailable.
            } finally {
                mountOperation = null
            }
        }
    }

    private suspend fun mountSavedPayload(packageName: String, app: InstalledApp): Boolean =
        withSavedAppMutation(app.currentPackageName, packageName) {
            if (!isCurrentSavedEntry(app)) return@withSavedAppMutation false
            mountSavedPayloadLocked(packageName, app)
        }

    private suspend fun isCurrentSavedEntry(app: InstalledApp): Boolean {
        val current = installedAppRepository.get(app.currentPackageName)
        return installedApp == app && app.matchesActionRow(current, displayedVersionCode)
    }

    private suspend fun mountSavedPayloadLocked(packageName: String, app: InstalledApp): Boolean {
        val request = prepareSavedMountRequest(packageName, app)
        val mounted = executeSavedMount(request)
        recordMountState(mounted, request.packageName)
        if (mounted && app.installType == InstallType.SAVED) {
            // The details screen also offers Mount and Repair without going through the installer picker.
            publishSavedMount {
                persistInstallMetadata(InstallType.MOUNT, request.expectedVersionName, request.packageName)
            }
        }
        return mounted
    }

    private suspend fun prepareSavedMountRequest(
        packageName: String,
        app: InstalledApp?,
        repairStockVersionCode: Long? = null
    ): RootMountRequest = withContext(Dispatchers.IO) {
        if (app?.installType == InstallType.MOUNT && !rootInstaller.isAppMounted(packageName)) {
            check(app.supportsRootMount(packageName)) {
                context.getString(R.string.root_mount_renamed_package_not_supported)
            }
            val installedPackage = pm.getPackageInfo(packageName)
            val installedVersionName = installedPackage?.versionName?.takeIf(String::isNotBlank)
            val installedVersionCode = installedPackage?.let(pm::getVersionCode)
            val fallbackPayload = savedApkFile(app)?.let { apk ->
                pm.getPackageInfo(apk)
                    ?.takeIf { savedPackage ->
                        installedPackage != null &&
                            installedVersionName != null &&
                            savedPackage.packageName == packageName &&
                            savedPackage.versionName == installedVersionName &&
                            (repairStockVersionCode ?: pm.getVersionCode(savedPackage)) == installedVersionCode
                    }
                    ?.let { apk to it }
            }
            return@withContext RootMountRequest(
                packageName,
                userId = android.os.Process.myUid() / 100_000,
                operation = RootMountOperation.MOUNT_ONLY,
                patchedApk = fallbackPayload?.first,
                stockApks = fallbackPayload?.let {
                    stockApksForRootSwitch(packageName)
                }.orEmpty(),
                expectedVersionName = fallbackPayload?.second?.versionName,
                expectedVersionCode = fallbackPayload?.second?.let(pm::getVersionCode),
                label = fallbackPayload?.let { (apk, packageInfo) ->
                    pm.getArchiveLabel(apk, packageInfo)
                } ?: appLabel.orEmpty()
            )
        }

        val saved = app?.let(::savedApkFile)
        // A different variant at the real package key must not inherit this saved row's patches.
        check(app?.installType != InstallType.SAVED || saved != null) {
            context.getString(R.string.saved_app_install_missing)
        }
        val apk = saved ?: filesystem.findPatchedAppFile(packageName)
        if (apk == null) {
            check(app?.supportsRootMount(packageName) != false) {
                context.getString(R.string.root_mount_renamed_package_not_supported)
            }
            return@withContext RootMountRequest(
                packageName,
                userId = android.os.Process.myUid() / 100_000,
                operation = RootMountOperation.MOUNT_ONLY
            )
        }

        val packageInfo = checkNotNull(pm.getPackageInfo(apk)) {
            context.getString(R.string.saved_app_install_failed)
        }
        check(packageInfo.packageName == packageName && app?.supportsRootMount(packageName) != false) {
            context.getString(R.string.root_mount_renamed_package_not_supported)
        }

        val versionName = packageInfo.versionName ?: installedApp?.version.orEmpty()
        val label = pm.getArchiveLabel(apk, packageInfo)
            ?: appLabel
            ?: packageInfo.packageName
        RootMountRequest(
            packageName = packageInfo.packageName,
            userId = android.os.Process.myUid() / 100_000,
            operation = RootMountOperation.SWITCH_PATCHED_BUILD,
            patchedApk = apk,
            stockApks = stockApksForRootSwitch(packageInfo.packageName),
            expectedVersionName = versionName,
            expectedVersionCode = pm.getVersionCode(packageInfo),
            label = label
        )
    }

    private suspend fun stockApksForRootSwitch(packageName: String): List<File> {
        if (rootInstaller.isAppMounted(packageName)) return emptyList()
        val installed = pm.getPackageInfo(packageName)
            ?: error(context.getString(R.string.root_mount_requires_installed_stock))
        // The app namespace may not expose the base after a userspace restart.
        // An empty list requires the coordinator to establish stock identity itself.
        return listOfNotNull(installed.applicationInfo?.sourceDir?.let(::File)?.takeIf(File::isFile))
    }

    fun unmountSavedInstallation(mountApp: InstalledApp? = null) = viewModelScope.launch {
        if (isRootMountBusy) return@launch
        val app = installedApp ?: return@launch
        val pkgName = if (mountApp != null) {
            if (mountApp.installType != InstallType.MOUNT || mountApp.currentPackageName != app.currentPackageName ||
                !mountApp.supportsRootMount(mountApp.currentPackageName)
            ) return@launch
            mountApp.currentPackageName
        } else {
            resolveDevicePackageName(app)
        }
        mountOperation = MountOperation.UNMOUNTING
        try {
            context.toast(context.getString(R.string.unmounting))
            rootMountCoordinator.execute(
                RootMountRequest(
                    pkgName,
                    userId = android.os.Process.myUid() / 100_000,
                    operation = RootMountOperation.UNMOUNT
                )
            ).reportMountRecovery { recordMountState(it, pkgName) }.requireSuccess()
            recordMountState(false, pkgName)
            context.toast(context.getString(R.string.unmounted))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            context.toast(context.getString(R.string.failed_to_unmount, e.simpleMessage()))
            Log.e(tag, "Failed to unmount", e)
        } finally {
            mountOperation = null
        }
    }

    private var rootRestoreDowngradeTarget by mutableStateOf<RootRestoreDowngradeTarget?>(null)
    val rootRestoreNeedsDowngradeConfirmation: Boolean
        get() = rootRestoreDowngradeTarget != null || pendingSavedDowngrade != null

    fun dismissRootRestoreDowngrade() {
        rootRestoreDowngradeTarget = null
        pendingSavedDowngrade = null
    }

    fun confirmRootRestoreDowngrade() {
        pendingSavedDowngrade?.let { retry ->
            dismissRootRestoreDowngrade()
            val token = if (retry.asPlayStore) InstallerManager.Token.RootPlayStore else InstallerManager.Token.AutoSaved
            startSavedInstall(token, null, retry)
            return
        }
        val target = rootRestoreDowngradeTarget ?: return
        dismissRootRestoreDowngrade()
        repairRootMount(confirmation = target)
    }

    fun repairRootMount() = repairRootMount(confirmation = null)

    private fun repairRootMount(confirmation: RootRestoreDowngradeTarget?) = viewModelScope.launch {
        if (isRootMountBusy) return@launch
        val app = installedApp ?: return@launch
        mountOperation = MountOperation.REPAIRING
        try {
            val progressMessage = context.getString(R.string.root_mount_repair_progress)
            var progressToast = context.showInstallProgressToast(progressMessage)
            val progressToastJob = launch {
                while (isActive) {
                    delay(INSTALL_PROGRESS_TOAST_INTERVAL_MS)
                    progressToast?.cancel()
                    progressToast = context.showInstallProgressToast(progressMessage)
                }
            }
            try {
                val packageName = resolveDevicePackageName(app)
                val repaired = withSavedAppMutation(app.currentPackageName, packageName) {
                    check(isCurrentSavedEntry(app)) { context.getString(R.string.saved_app_install_missing) }
                    val userId = android.os.Process.myUid() / 100_000
                    val recovery = rootMountCoordinator.execute(
                        RootMountRequest(packageName, userId, RootMountOperation.RECOVER)
                    ).reportMountRecovery { recordMountState(it, packageName) }
                    when (recovery) {
                        is RootMountResult.RecoveredToPreviousMount -> {
                            return@withSavedAppMutation true
                        }
                        is RootMountResult.Success, is RootMountResult.RecoveredToStock -> Unit
                        else -> recovery.requireSuccess()
                    }
                    val restored = CacheCleanupGuard.withCacheInUse {
                        rootMountCoordinator.restoreCommittedPayload(
                            packageName,
                            userId,
                            context.cacheDir,
                            confirmation
                        ) { stockVersionCode -> prepareSavedMountRequest(packageName, app, stockVersionCode) }
                    }
                    when (val result = restored?.result?.reportMountRecovery { recordMountState(it, packageName) }) {
                        is RootMountResult.RequiresDowngradeConfirmation -> {
                            rootRestoreDowngradeTarget = requireNotNull(restored.downgradeTarget)
                            return@withSavedAppMutation false
                        }
                        null -> {
                            check(mountSavedPayloadLocked(packageName, app)) { "No compatible saved payload is available" }
                        }
                        else -> {
                            result.requireSuccess()
                            recordMountState(true, packageName)
                        }
                    }
                    true
                }
                if (!repaired) return@launch
            } finally {
                progressToastJob.cancel()
                progressToast?.cancel()
            }
            context.toast(context.getString(R.string.root_mount_repair_success))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            context.toast(context.getString(R.string.root_mount_repair_failed, error.simpleMessage()))
            Log.e(tag, "Failed to repair root mount", error)
        } finally {
            mountOperation = null
        }
    }

    suspend fun readRootMountDiagnostics(): String? {
        val app = installedApp ?: return null
        return runCatching {
            val packageName = resolveDevicePackageName(app)
            val report = rootMountCoordinator.exportDiagnostics(packageName).trim()
            buildString {
                appendLine("============================================================")
                appendLine("Universal Patch Manager - Root Mount Diagnostics")
                appendLine("============================================================")
                appendLine("UPM version: ${BuildConfig.VERSION_NAME}")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("Android: ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT})")
                appendLine("Architecture: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
                appendLine()
                appendLine(report)
            }
        }.onFailure { error ->
            Log.e(tag, "Failed to read root mount diagnostics", error)
            context.toast(context.getString(R.string.root_mount_diagnostics_read_failed))
        }.getOrNull()
    }

    fun exportRootMountDiagnosticsToPath(
        target: Path,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        val content = readRootMountDiagnostics() ?: run {
            onResult(false)
            return@launch
        }
        val succeeded = runCatching {
            withContext(Dispatchers.IO) {
                target.parent?.let { parent -> Files.createDirectories(parent) }
                Files.newBufferedWriter(
                    target,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING
                ).use { writer -> writer.write(content) }
            }
        }.onFailure { error ->
            Log.e(tag, "Failed to export root mount diagnostics to $target", error)
        }.isSuccess

        context.toast(
            context.getString(
                if (succeeded) {
                    R.string.root_mount_diagnostics_export_success
                } else {
                    R.string.root_mount_diagnostics_export_failed
                }
            )
        )
        onResult(succeeded)
    }

    fun exportRootMountDiagnosticsToUri(
        target: Uri?,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        if (target == null) {
            onResult(false)
            return@launch
        }
        val content = readRootMountDiagnostics() ?: run {
            onResult(false)
            return@launch
        }
        val succeeded = runCatching {
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(target, "wt")
                    ?.bufferedWriter(StandardCharsets.UTF_8)
                    ?.use { writer -> writer.write(content) }
                    ?: throw IOException("Could not open output stream for root mount diagnostics")
            }
        }.onFailure { error ->
            Log.e(tag, "Failed to export root mount diagnostics to $target", error)
        }.isSuccess

        context.toast(
            context.getString(
                if (succeeded) {
                    R.string.root_mount_diagnostics_export_success
                } else {
                    R.string.root_mount_diagnostics_export_failed
                }
            )
        )
        onResult(succeeded)
    }

    fun mountOrUnmount() = viewModelScope.launch {
        if (isRootMountBusy) return@launch
        val app = installedApp ?: return@launch
        if (!isMounted && app.installType == InstallType.SAVED) {
            installSavedApp(InstallerManager.Token.AutoSaved).join()
            return@launch
        }
        if (!isMounted) RootMountTaskService.protect(context, coroutineContext)
        val pkgName = resolveDevicePackageName(app)
        try {
            if (isMounted) {
                mountOperation = MountOperation.UNMOUNTING
                context.toast(context.getString(R.string.unmounting))
                rootMountCoordinator.execute(
                    RootMountRequest(
                        pkgName,
                        userId = android.os.Process.myUid() / 100_000,
                        operation = RootMountOperation.UNMOUNT
                    )
                ).reportMountRecovery { recordMountState(it, pkgName) }.requireSuccess()
                recordMountState(false, pkgName)
                context.toast(context.getString(R.string.unmounted))
            } else {
                mountOperation = MountOperation.MOUNTING
                val mounted = context.withRepeatingInstallToast(R.string.mounting_ellipsis) {
                    mountSavedPayload(pkgName, app)
                }
                if (!mounted) {
                    context.toast(context.getString(R.string.saved_app_install_failed))
                    return@launch
                }
                context.toast(context.getString(R.string.mounted))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (mountOperation == MountOperation.UNMOUNTING) {
                context.toast(context.getString(R.string.failed_to_unmount, e.simpleMessage()))
                Log.e(tag, "Failed to unmount", e)
            } else {
                context.toast(context.getString(R.string.failed_to_mount, e.simpleMessage()))
                Log.e(tag, "Failed to mount", e)
            }
        } finally {
            mountOperation = null
        }
    }

    fun uninstall() {
        val app = installedApp ?: return
        when (app.installType) {
            InstallType.DEFAULT,
            InstallType.PLAY_STORE,
            InstallType.ROOT_PLAY_STORE,
            InstallType.CUSTOM,
            InstallType.SHIZUKU,
            InstallType.SHIZUKU_PLAY_STORE -> viewModelScope.launch {
                deferUninstallProgressToasts = true
                startUninstallProgressToasts()
                when (val result = runAckpineUninstall(app.currentPackageName)) {
                    is Session.State.Failed<UninstallFailure> -> {
                        stopUninstallProgressToasts()
                        if (result.failure is UninstallFailure.Aborted) return@launch
                        val message = result.failure.message.orEmpty()
                        context.toast(context.getString(R.string.uninstall_app_fail, message))
                    }

                    Session.State.Succeeded -> {
                        stopUninstallProgressToasts()
                        handleUninstallSuccess(app)
                    }
                }
            }

            InstallType.MOUNT -> viewModelScope.launch {
                try {
                    withSavedAppMutation(app.currentPackageName) {
                        if (!isCurrentSavedEntry(app)) return@withSavedAppMutation
                        rootMountCoordinator.execute(
                            RootMountRequest(
                                app.currentPackageName,
                                userId = android.os.Process.myUid() / 100_000,
                                operation = RootMountOperation.UNMOUNT,
                                removeModuleAfterUnmount = true
                            )
                        ).reportMountRecovery { isMounted = it }.requireSuccess()
                        installedAppRepository.delete(app)
                        onBackClick()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(tag, "Failed to remove mounted app", error)
                    context.toast(
                        context.getString(
                            R.string.uninstall_app_fail,
                            error.simpleMessage()
                        )
                    )
                }
            }

            InstallType.SAVED -> uninstallSavedInstallation()
        }
    }

    fun exportSavedApp(uri: Uri?) = viewModelScope.launch {
        if (uri == null) return@launch
        val file = savedApkFile()
        if (file == null) {
            context.toast(context.getString(R.string.saved_app_export_failed))
            return@launch
        }

        val success = runCatching {
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)
                    ?.use { output ->
                        file.inputStream().use { input -> input.copyTo(output) }
                    } ?: throw IOException("Could not open output stream for saved app export")
            }
        }.isSuccess

        context.toast(
            context.getString(
                if (success) R.string.saved_app_export_success else R.string.saved_app_export_failed
            )
        )
    }

    fun exportSavedAppToPath(
        target: Path,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        val file = savedApkFile()
        if (file == null) {
            context.toast(context.getString(R.string.saved_app_export_failed))
            onResult(false)
            return@launch
        }

        val success = runCatching {
            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.copy(file.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
            }
        }.isSuccess

        context.toast(
            context.getString(
                if (success) R.string.saved_app_export_success else R.string.saved_app_export_failed
            )
        )
        onResult(success)
    }

    fun removeSavedApp() = viewModelScope.launch {
        val app = installedApp ?: return@launch
        if (app.installType != InstallType.SAVED) return@launch
        if (!clearSavedData(app, deleteRecord = true)) return@launch
        installedApp = null
        appInfo = null
        appliedPatches = null
        isInstalledOnDevice = false
        context.toast(context.getString(R.string.saved_app_removed_toast))
        onBackClick()
    }

    fun deleteSavedEntry() = viewModelScope.launch {
        if (isRootMountBusy) return@launch
        val app = installedApp ?: return@launch
        val deletingSavedRootApp = app.installType == InstallType.MOUNT
        if (deletingSavedRootApp) isDeletingSavedRootApp = true
        try {
            if (!clearSavedData(app, deleteRecord = true)) return@launch
        } finally {
            isDeletingSavedRootApp = false
        }
        installedApp = null
        appInfo = null
        appliedPatches = null
        isInstalledOnDevice = false
        context.toast(context.getString(R.string.saved_app_removed_toast))
        onBackClick()
    }

    fun deleteSavedCopy() = viewModelScope.launch {
        if (isRootMountBusy) return@launch
        val app = installedApp ?: return@launch
        if (!clearSavedData(app, deleteRecord = false)) return@launch
        context.toast(context.getString(R.string.saved_app_copy_removed_toast))
    }

    private suspend fun clearSavedData(app: InstalledApp, deleteRecord: Boolean): Boolean =
        withSavedAppMutation(app.currentPackageName) { clearSavedDataLocked(app, deleteRecord) }

    private suspend fun clearSavedDataLocked(app: InstalledApp, deleteRecord: Boolean): Boolean {
        return try {
            val current = app.isCurrentForDelete(installedAppRepository::get) { displayedVersionCode }
            if (!current || installedApp != app) return false
            if (deleteRecord && app.installType == InstallType.MOUNT) {
                removeRootMountModule(app)
            }
            if (deleteRecord) {
                installedAppRepository.delete(app)
            }
            withContext(Dispatchers.IO) {
                savedApkFile(app)?.delete()
            }
            val shortcutPackageName = batchOriginalPackageName(app)
            val shortcutPackages = prefs.savedAppLauncherShortcutPackages.get()
            val hasRemainingShortcutTarget = withContext(Dispatchers.IO) {
                hasBatchShortcutTarget(
                    records = installedAppRepository.getAll().first(),
                    originalPackageName = shortcutPackageName,
                    hasSavedCopy = { record ->
                        filesystem.getPatchedAppFile(
                            record.currentPackageName,
                            record.version
                        ).isFile
                    }
                )
            }
            if (
                shortcutPackageName in shortcutPackages &&
                !hasRemainingShortcutTarget
            ) {
                prefs.savedAppLauncherShortcutPackages.update(
                    shortcutPackages - shortcutPackageName
                )
            }
            hasSavedCopy = false
            savedApkAbiLabel = null
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(tag, "Failed to delete saved app", error)
            context.toast(
                context.getString(R.string.saved_app_delete_failed, error.simpleMessage())
            )
            false
        }
    }

    private suspend fun removeRootMountModule(app: InstalledApp) {
        rootMountCoordinator.execute(
            RootMountRequest(
                packageName = resolveDevicePackageName(app),
                userId = android.os.Process.myUid() / 100_000,
                operation = RootMountOperation.UNMOUNT,
                removeModuleAfterUnmount = true
            )
        ).reportMountRecovery { isMounted = it }.requireSuccess()
    }

    private fun savedApkFile(app: InstalledApp? = this.installedApp): File? {
        val target = app ?: return null
        return filesystem.getPatchedAppFile(
            target.currentPackageName,
            target.version
        ).takeIf(File::isFile)
    }

    private suspend fun refreshAppState(app: InstalledApp) {
        val devicePackageName = resolveDevicePackageName(app)
        val savedFile = withContext(Dispatchers.IO) {
            savedApkFile(app)
        }
        val savedInfo = withContext(Dispatchers.IO) {
            savedFile?.let(pm::getPackageInfo)
        }
        savedFileExtension = withContext(Dispatchers.IO) {
            if (SplitApkPreparer.isSplitArchive(savedFile)) "apks" else "apk"
        }
        val archiveLabel = withContext(Dispatchers.IO) {
            savedFile?.let { pm.getArchiveLabel(it, savedInfo) }
        }
        val displayInfo = if (app.installType == InstallType.SAVED) {
            savedInfo
        } else {
            null
        }
        val installedInfo = withContext(Dispatchers.IO) {
            pm.getPackageInfo(devicePackageName)
        }
        displayedVersionCode = withContext(Dispatchers.IO) {
            app.versionCode
                ?: installedAppRepository.get(app.currentPackageName)
                    ?.takeIf { it.version == app.version }?.versionCode
                ?: savedInfo?.versionCodeFor(app.version)
                ?: installedInfo?.versionCodeFor(app.version)
                ?: app.repatchSourcePath?.let(::File)?.takeIf(File::isFile)
                    ?.let(pm::getPackageInfo)
                    ?.takeIf { info ->
                        info.packageName == app.originalPackageName ||
                            info.packageName == devicePackageName
                    }?.versionCodeFor(app.version)
        }
        displayedVersionCode?.let { code ->
            installedAppRepository.rememberVersionCode(app, code)
        }
        customInstallerLabel = if (
            app.installType == InstallType.CUSTOM && installedInfo != null
        ) {
            withContext(Dispatchers.IO) {
                pm.getInstallerLabel(
                    devicePackageName,
                    app.customInstallerPackageName
                )
            }
        } else {
            null
        }
        isPlayStoreInstallerSource = usesPersistedPlayStoreMountMode(
            app.installType,
            app.customInstallerPackageName
        )
        val order = mountObservations?.beginObservation()
        val mountedNow = if (app.installType == InstallType.MOUNT) {
            try {
                rootInstaller.isAppMounted(devicePackageName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        } else if (isRootMountBusy) {
            // A refresh of the source row is not a probe of the newly mounted package.
            null
        } else {
            false
        }
        if (installedApp?.currentPackageName == app.currentPackageName &&
            installedApp?.installType == app.installType
        ) {
            if (app.installType == InstallType.MOUNT && mountedNow != null) {
                recordMountProbe(devicePackageName, mountedNow, order)
            } else if (mountedNow == null && confirmedMountPackage == devicePackageName) {
                dashboardMounts?.lastKnownMount(app)?.let { mountIndicator = it }
            } else {
                mountedNow?.let { isMounted = it }
            }
        }
        hasSavedCopy = savedFile != null
        savedApkAbiLabel = withContext(Dispatchers.IO) {
            savedFile?.savedApkAbiLabel(context)
        }

        val installedLabel = if (!isMounted) {
            installedInfo?.let { info ->
                runCatching { with(pm) { info.label() } }.getOrNull()
            }
        } else {
            null
        }
        val fallbackPackageName = if (app.installType == InstallType.SAVED) {
            app.originalPackageName.takeIf { it.isNotBlank() }
                ?: savedAppBasePackage(app.currentPackageName)
        } else {
            app.currentPackageName
        }
        appLabel = archiveLabel
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: installedLabel
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: fallbackPackageName

        if (installedInfo != null) {
            isInstalledOnDevice = true
            appInfo = displayInfo ?: installedInfo
        } else {
            isInstalledOnDevice = false
            appInfo = savedInfo
        }
    }

    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_PACKAGE_ADDED,
                Intent.ACTION_PACKAGE_REPLACED -> {
                    val pkg = intent.data?.schemeSpecificPart ?: return
                    val currentApp = installedApp ?: return
                    if (pkg != resolveDevicePackageNameFromState(currentApp)) return

                    if (pendingExternalInstall != null) {
                        handleExternalInstallSuccess(pkg)
                    } else {
                        viewModelScope.launch { refreshAppState(currentApp) }
                    }
                }

                Intent.ACTION_PACKAGE_REMOVED -> {
                    if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
                    val pkg = intent.data?.schemeSpecificPart ?: return
                    val currentApp = installedApp ?: return
                    if (pkg != resolveDevicePackageNameFromState(currentApp)) return
                    viewModelScope.launch {
                        refreshAppState(currentApp)
                        isMounted = false
                    }
                }
            }
        }
    }.also {
        ContextCompat.registerReceiver(
            context,
            it,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onCleared() {
        super.onCleared()
        context.unregisterReceiver(packageChangeReceiver)
        val rootInstallerStillOpen =
            pendingExternalInstall?.token == InstallerManager.Token.PlayStore &&
                pendingExternalMountSuspension != null
        if (!rootInstallerStillOpen) {
            pendingExternalInstall?.let(installerManager::cleanup)
            pendingExternalInstall = null
            finalizePendingExternalMount(installed = false)
        }
        launchedActivity = null
        internalInstallTimeoutJob?.cancel()
        externalInstallTimeoutJob?.cancel()
        externalInstallTimeoutJob = null
        internalInstallTimeoutJob = null
        externalInstallBaseline = null
        externalInstallStartTime = null
        expectedInstallSignature = null
        baselineInstallSignature = null
        stopInstallProgressToasts()
    }

    fun clearInstallResult() {
        installResult = null
    }

    enum class ReplaceSavedBundleResult {
        SUCCESS,
        APP_NOT_FOUND,
        TARGET_NOT_FOUND,
        INCOMPATIBLE,
        FAILED
    }

    suspend fun replaceSavedBundle(
        currentUid: Int,
        targetUid: Int,
        requiredPatchesLowercase: Set<String>,
        allowIncompatible: Boolean = false,
        displaced: PatchProfilePayload.Bundle? = null,
    ): ReplaceSavedBundleResult = withContext(Dispatchers.Default) {
        val entryKey = installedApp?.takeIf { it.installType == InstallType.SAVED }?.currentPackageName
            ?: return@withContext ReplaceSavedBundleResult.APP_NOT_FOUND
        if (requiredPatchesLowercase.isEmpty() && !allowIncompatible) {
            return@withContext ReplaceSavedBundleResult.INCOMPATIBLE
        }

        if (!allowIncompatible) {
            val bundleInfoSnapshot = patchBundleRepository.bundleInfoFlow.first()
            val targetInfo = bundleInfoSnapshot[targetUid]
                ?: return@withContext ReplaceSavedBundleResult.INCOMPATIBLE
            val availablePatches = targetInfo.patches.profileSignature().acceptedKeys
            if (!requiredPatchesLowercase.all { it in availablePatches }) {
                return@withContext ReplaceSavedBundleResult.INCOMPATIBLE
            }
        }

        val sourcesList = patchBundleRepository.sources.first()
        val targetSource = sourcesList.firstOrNull { it.uid == targetUid }
            ?: return@withContext ReplaceSavedBundleResult.TARGET_NOT_FOUND

        // Resolve the stored pair again. The screen holds remapped IDs, not database IDs.
        val bundleInfoSnapshot = patchBundleRepository.allBundlesInfoFlow.first()
        val app = installedAppRepository.get(entryKey)?.takeIf { it.installType == InstallType.SAVED }
            ?: return@withContext ReplaceSavedBundleResult.APP_NOT_FOUND
        val stored = installedAppRepository.getAppliedPatches(entryKey)
        val (payload, selection) = app.selectionPayload?.resolveSavedSelection(
            stored, sourcesList, bundleInfoSnapshot.toSignatureMap()
        ) ?: (null to stored)
        val updatedSelection = selection.toMutableMap()
        // A displaced record does not own its old UID. Another live bundle may now own that row.
        val repairedPayload = if (displaced == null) null else {
            payload?.repairDisplacedSource(displaced, targetSource, sourcesList)
                ?: return@withContext ReplaceSavedBundleResult.APP_NOT_FOUND
        }
        val removedPatches = displaced?.patches?.toSet() ?: updatedSelection.remove(currentUid).orEmpty()
        if (removedPatches.isEmpty()) {
            return@withContext ReplaceSavedBundleResult.APP_NOT_FOUND
        }
        val merged = updatedSelection[targetUid]?.toMutableSet() ?: mutableSetOf()
        merged.addAll(removedPatches)
        if (merged.isNotEmpty()) {
            updatedSelection[targetUid] = merged
        } else {
            updatedSelection.remove(targetUid)
        }

        val updatedPayload = repairedPayload ?: payload?.repairAppliedSource(currentUid, targetSource, sourcesList)
            ?: updatedSelection.toPayload(sourcesList, bundleInfoSnapshot)
            ?: return@withContext ReplaceSavedBundleResult.APP_NOT_FOUND
        val sourceIds = sourcesList.mapTo(mutableSetOf()) { it.uid }
        val saved = installedAppRepository.repairSavedSelection(
            app, stored, updatedPayload, updatedSelection.filterKeys { it in sourceIds }
        )
        if (!saved) return@withContext ReplaceSavedBundleResult.APP_NOT_FOUND

        withContext(Dispatchers.Main) {
            if (installedApp?.currentPackageName == entryKey) {
                installedApp = app.copy(selectionPayload = updatedPayload)
                appliedPatches = updatedSelection
            }
        }

        ReplaceSavedBundleResult.SUCCESS
    }

    fun setSignatureInjectionEnabled(enabled: Boolean) {
        val entryKey = installedApp?.currentPackageName ?: return
        viewModelScope.launch {
            val updated = installedAppRepository.updateSignatureWorkflow(entryKey, enabled)
            if (updated != null && installedApp?.currentPackageName == entryKey) {
                // The repository returned the original IDs. Do not pair them with a cached UID swap.
                appliedPatches = null
                installedApp = updated
                currentAppliedSelection(updated)
            }
        }
    }

    fun dismissSignatureMismatchPrompt() {
        signatureMismatchPackage = null
        pendingSignatureMismatch = null
    }

    fun confirmSignatureMismatchInstall() {
        val pending = pendingSignatureMismatch ?: return
        dismissSignatureMismatchPrompt()
        if (isRootMountBusy || installPreparationJob != null) return
        stopInstallProgressToasts()
        viewModelScope.launch {
            isInstalling = true
            installPreparationJob = currentCoroutineContext()[Job]
            val result = try {
                supervisorScope {
                    val uninstall = withSavedAppMutation(pending.app.currentPackageName, pending.packageName) {
                        if (!pending.isCurrentLocked()) return@withSavedAppMutation null
                        currentCoroutineContext().ensureActive()
                        deferUninstallProgressToasts = true
                        startUninstallProgressToasts()
                        // Start the session under the lock, but never hold it while awaiting the user.
                        async(start = CoroutineStart.UNDISPATCHED) { runAckpineUninstall(pending.packageName) }
                    }
                    uninstall?.await()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                markUninstallFailure(context.getString(R.string.uninstall_app_fail, error.simpleMessage()))
                return@launch
            } finally {
                installPreparationJob = null
                isInstalling = false
                stopUninstallProgressToasts()
            }
            when (result) {
                null -> markInstallFailure(context.getString(R.string.saved_app_install_missing))
                is Session.State.Failed<UninstallFailure> -> {
                    if (result.failure is UninstallFailure.Aborted) return@launch
                    val failureMessage = context.getString(
                        R.string.uninstall_app_fail,
                        result.failure.message.orEmpty()
                    )
                    context.toast(failureMessage)
                    markUninstallFailure(failureMessage)
                }

                Session.State.Succeeded -> startSavedInstall(pending.token, pending)
            }
        }
    }

    companion object {
        private const val EXTERNAL_INSTALL_TIMEOUT_MS = 60_000L
        private const val EXTERNAL_INSTALLER_RESULT_GRACE_MS = 1500L
        private const val EXTERNAL_INSTALLER_POST_CLOSE_TIMEOUT_MS = 30_000L
        private const val INSTALL_MONITOR_POLL_MS = 1000L
        private const val INSTALL_PROGRESS_TOAST_INTERVAL_MS = 2500L
    }
}

enum class MountWarningAction {
    INSTALL,
    UPDATE,
    UNINSTALL
}

enum class MountWarningReason {
    PRIMARY_IS_MOUNT_FOR_NON_MOUNT_APP,
    PRIMARY_NOT_MOUNT_FOR_MOUNT_APP
}

data class MountWarningState(
    val action: MountWarningAction,
    val reason: MountWarningReason
)

sealed class InstallResult {
    data class Success(val message: String) : InstallResult()
    data class Failure(val message: String) : InstallResult()
    data class UninstallError(val message: String) : InstallResult()
}
