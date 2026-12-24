package app.universal.patch.manager.ui.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.installer.RootInstaller
import app.universal.patch.manager.domain.installer.SessionInstaller
import app.universal.patch.manager.domain.installer.INSTALL_STATUS_TIMEOUT_MS
import app.universal.patch.manager.domain.installer.completeFromSessionFinished
import app.universal.patch.manager.domain.installer.copyInstallPayloadTo
import app.universal.patch.manager.domain.installer.launchInstallConfirmation
import app.universal.patch.manager.domain.installer.ShizukuInstaller
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.util.InstalledPackageSnapshot
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.installedPackageSnapshot
import app.universal.patch.manager.util.toast
import app.universal.patch.manager.R
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class SplitApkInstallerViewModel(
    private val app: Application,
    private val rootInstaller: RootInstaller,
    private val shizukuInstaller: ShizukuInstaller,
    private val sessionInstaller: SessionInstaller,
    private val pm: PM
) : ViewModel() {
    private val stateFlow = MutableStateFlow(SplitApkInstallerState())
    val state = stateFlow.asStateFlow()
    private val cleanupLock = Any()
    private val cancelCleanupActions = mutableListOf<() -> Unit>()
    private var availabilityRefreshJob: Job? = null
    private var installJob: Job? = null
    private var cancelCleanupJob: Job? = null

    init {
        refreshAvailability()
    }

    fun refreshAvailability(userInitiated: Boolean = false) {
        availabilityRefreshJob?.cancel()
        availabilityRefreshJob = viewModelScope.launch {
            val startedAt = if (userInitiated) SystemClock.elapsedRealtime() else 0L
            stateFlow.update { it.copy(checkingAvailability = true) }
            val shizukuAvailable = runCatching {
                withContext(Dispatchers.IO) {
                    shizukuInstaller.availability(InstallerManager.InstallTarget.PATCHER).available
                }
            }.getOrDefault(false)
            val rootAvailable = runCatching {
                withContext(Dispatchers.IO) {
                    rootInstaller.hasRootAccess()
                }
            }.getOrDefault(false)

            if (userInitiated) {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val remaining = MIN_MANUAL_REFRESH_SHIMMER_MS - elapsed
                if (remaining > 0) {
                    delay(remaining)
                }
            }

            stateFlow.update {
                it.copy(
                    checkingAvailability = false,
                    shizukuAvailable = shizukuAvailable,
                    rootAvailable = rootAvailable
                )
            }
        }
    }

    fun installFromPath(path: String, mode: SplitInstallMode) {
        startInstall(mode, inputDisplayName = File(path).name) {
            File(path)
        }
    }

    fun installFromUri(
        uri: Uri,
        inputDisplayName: String?,
        mode: SplitInstallMode
    ) {
        startInstall(mode, inputDisplayName, moveStagedCopy = true) { workspace ->
            withContext(Dispatchers.IO) {
                stageSplitInstallInput(workspace, inputDisplayName, coroutineContext::ensureActive) {
                    app.contentResolver.openInputStream(uri)
                }
            }
        }
    }

    private fun startInstall(
        mode: SplitInstallMode,
        inputDisplayName: String?,
        moveStagedCopy: Boolean = false,
        resolveInput: suspend (File) -> File
    ) {
        if (installJob?.isCompleted == false || stateFlow.value.inProgress) return

        clearCancelCleanupActions()
        val job = viewModelScope.launch {
            val cacheUseToken = CacheCleanupGuard.begin()
            startLogSession()
            appendLog("Started split install (${mode.name.lowercase(Locale.ROOT)})")
            inputDisplayName?.takeIf { it.isNotBlank() }?.let { appendLog("Input: $it") }
            val preparingMessage = app.getString(R.string.split_installer_preparing)
            stateFlow.update {
                it.copy(
                    inProgress = true,
                    activeMode = mode,
                    inputName = inputDisplayName,
                    installedPackageName = null,
                    statusMessage = preparingMessage,
                    errorMessage = null,
                    successMessage = null
                )
            }
            appendLog(preparingMessage)

            val workspace = File(app.cacheDir, "split-installer-${UUID.randomUUID()}")
            appendLog("Workspace: ${workspace.absolutePath}")
            var completedSuccessfully = false

            try {
                if (!workspace.mkdir()) throw IOException("Could not create split install workspace")
                val inputFile = resolveInput(workspace)
                appendLog("Resolved input file: ${inputFile.absolutePath} (${inputFile.length()} bytes)")
                val apkFiles = prepareSplitApkFiles(inputFile, workspace, moveStagedCopy)
                val expectedPackageName = resolveExpectedPackageName(apkFiles)
                appendLog(
                    if (expectedPackageName.isNullOrBlank()) {
                        "Could not resolve package name from split APK entries"
                    } else {
                        "Resolved package name: $expectedPackageName"
                    }
                )

                when (mode) {
                    SplitInstallMode.NORMAL -> {
                        val status = app.getString(R.string.split_installer_installing_normal)
                        stateFlow.update {
                            it.copy(statusMessage = status)
                        }
                        appendLog(status)
                        installWithPackageInstaller(apkFiles, expectedPackageName)
                    }

                    SplitInstallMode.PRIVILEGED -> {
                        installWithPrivilegedBackend(apkFiles, expectedPackageName)
                    }
                }

                // A document name is only a hint. Do not offer to open an unrelated installed app.
                val openablePackageName = expectedPackageName ?: withContext(Dispatchers.IO) {
                    verifiedSplitPackageFromName(inputDisplayName) { candidate ->
                        pm.installedPackageSnapshot(candidate)?.matches(apkFiles) == true
                    }
                }
                stateFlow.update {
                    it.copy(
                        installedPackageName = openablePackageName,
                        statusMessage = null,
                        errorMessage = null,
                        successMessage = app.getString(R.string.split_installer_success)
                    )
                }
                appendLog(app.getString(R.string.split_installer_success))
                app.toast(app.getString(R.string.split_installer_success_toast))
                completedSuccessfully = true
            } catch (_: CancellationException) {
                val cancelledMessage = app.getString(R.string.split_installer_cancelled)
                stateFlow.update {
                    it.copy(
                        installedPackageName = null,
                        statusMessage = null,
                        successMessage = null,
                        errorMessage = cancelledMessage
                    )
                }
                appendLog(cancelledMessage)
            } catch (error: Throwable) {
                val resolvedMessage = error.message?.takeIf { it.isNotBlank() }
                    ?: app.getString(R.string.split_installer_failed)
                stateFlow.update {
                    it.copy(
                        installedPackageName = null,
                        statusMessage = null,
                        successMessage = null,
                        errorMessage = resolvedMessage
                    )
                }
                appendLog("Error: $resolvedMessage")
                appendLog(error.stackTraceToString())
                app.toast(app.getString(R.string.split_installer_error_toast))
            } finally {
                finishSplitInstall(cleanup = {
                    if (!completedSuccessfully) {
                        cancelCleanupJob?.join()
                        runCancelCleanupActions()
                    } else {
                        clearCancelCleanupActions()
                    }
                    runCatching { workspace.deleteRecursively() }
                }, release = {
                    cancelCleanupJob = null
                    runCatching { cacheUseToken.close() }
                    stateFlow.update { it.copy(inProgress = false, activeMode = null, logComplete = true) }
                    refreshAvailability()
                })
            }
        }
        installJob = job
        job.invokeOnCompletion {
            if (installJob === job) {
                installJob = null
            }
        }
    }

    fun cancelInstall() {
        val activeJob = installJob ?: return
        val current = stateFlow.value
        if (!activeJob.isActive || cancelCleanupJob != null || current.errorMessage != null || current.successMessage != null) return
        appendLog("Cancellation requested by user")
        // A retry must not inherit a cleanup task that can abandon its session or delete its input.
        cancelCleanupJob = viewModelScope.launch(Dispatchers.IO) { runCancelCleanupActions() }
        activeJob.cancel(CancellationException("Split install cancelled by user"))
    }

    private suspend fun installWithPrivilegedBackend(
        apkFiles: List<File>,
        expectedPackage: String?
    ) {
        var shizukuFailure: Throwable? = null
        val shizukuAvailable = withContext(Dispatchers.IO) {
            shizukuInstaller.availability(InstallerManager.InstallTarget.PATCHER).available
        }
        if (shizukuAvailable) {
            val status = app.getString(R.string.split_installer_installing_privileged_shizuku)
            stateFlow.update {
                it.copy(statusMessage = status)
            }
            appendLog(status)
            appendLog(
                if (expectedPackage.isNullOrBlank()) {
                    "No expected package resolved from split APKs"
                } else {
                    "Expected package: $expectedPackage"
                }
            )
            runCatching {
                val result = shizukuInstaller.installMultiple(apkFiles, expectedPackage)
                appendLog("Shizuku installer returned status=${result.status}, message=${result.message ?: "n/a"}")
                if (result.status != PackageInstaller.STATUS_SUCCESS) {
                    throw IOException(result.message ?: app.getString(R.string.split_installer_failed))
                }
            }.onSuccess {
                return
            }.onFailure { error ->
                if (error is CancellationException) throw error
                shizukuFailure = error
                appendLog(
                    "Shizuku install failed; attempting root fallback: " +
                        (error.message ?: error::class.java.simpleName)
                )
            }
        }

        val status = app.getString(R.string.split_installer_installing_privileged_root)
        stateFlow.update {
            it.copy(statusMessage = status)
        }
        appendLog(status)
        try {
            installWithRootPackageManager(apkFiles)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            val message = error.message ?: ""
            if (message.contains(app.getString(R.string.split_installer_no_privileged_access))) {
                throw IllegalStateException(
                    buildString {
                        append(app.getString(R.string.split_installer_no_privileged_access))
                        shizukuFailure?.message?.takeIf { it.isNotBlank() }?.let { failureMessage ->
                            append(" (")
                            append(failureMessage)
                            append(")")
                        }
                    }
                )
            }
            throw error
        }
    }

    private suspend fun installWithPackageInstaller(
        apkFiles: List<File>,
        expectedPackage: String?
    ) = withContext(Dispatchers.IO) {
        val beforeInstall = expectedPackage?.let { packageName ->
            pm.installedPackageSnapshot(packageName, includeHashes = false)
        }
        val packageInstaller = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setRequestUpdateOwnership(true)
            }
        }

        val sessionId = packageInstaller.createSession(params)
        registerCancelCleanupAction { runCatching { packageInstaller.abandonSession(sessionId) } }
        val resultDeferred = CompletableDeferred<InstallOutcome>()
        var lastLoggedProgressBucket = -1
        val confirmation = sessionInstaller.watchConfirmation(sessionId, expectedPackage) { progress ->
            val percent = (progress.coerceIn(0f, 1f) * 100).toInt()
            if (!resultDeferred.isCompleted && percent / 10 > lastLoggedProgressBucket) {
                lastLoggedProgressBucket = percent / 10
                appendLog("Package Installer session progress: $percent%")
            }
        }
        appendLog("Created Package Installer session $sessionId")
        var completed = false
        try {
            packageInstaller.openSession(sessionId).use { session ->
                for ((index, file) in apkFiles.withIndex()) {
                    coroutineContext.ensureActive()
                    file.inputStream().use { input ->
                        session.openWrite("$index.apk", 0, file.length()).use { output ->
                            input.copyInstallPayloadTo(output)
                            session.fsync(output)
                        }
                    }
                }

                confirmation.start { success ->
                    appendLog("Package Installer session $sessionId finished without a status broadcast (success=$success)")
                    resultDeferred.completeFromSessionFinished(success, InstallOutcome(PackageInstaller.STATUS_SUCCESS, null),
                        InstallOutcome(PackageInstaller.STATUS_FAILURE, null), this)
                }
                // IntentSenderCompat runs on a Binder thread. Serialize status, prompt clicks and
                // session callbacks on main so a late pending intent cannot revive a finished attempt.
                val main = Handler(Looper.getMainLooper())
                val intentSender = IntentSenderCompat.create { resultIntent ->
                    main.post {
                        if (resultDeferred.isCompleted) return@post
                        val status = resultIntent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                            val prompt = resultIntent.readConfirmationIntent()
                            if (prompt == null) {
                                confirmation.close()
                                resultDeferred.complete(InstallOutcome(PackageInstaller.STATUS_FAILURE,
                                    app.getString(R.string.split_installer_failed)))
                            } else {
                                confirmation.show(
                                    open = { prompt.launchInstallConfirmation(app) },
                                    onCancel = { resultDeferred.cancel(CancellationException("Split install cancelled by user")) },
                                    onError = { error -> resultDeferred.complete(InstallOutcome(PackageInstaller.STATUS_FAILURE,
                                        error.message ?: app.getString(R.string.split_installer_failed))) },
                                    onShown = {
                                        val message = app.getString(R.string.split_installer_pending_user_action)
                                        stateFlow.update { it.copy(statusMessage = message) }
                                        appendLog(message)
                                    }
                                )
                            }
                        } else {
                            confirmation.close()
                            val message = resultIntent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                            appendLog("Package Installer result status=$status" + (message?.let { ", message=$it" } ?: ""))
                            resultDeferred.complete(InstallOutcome(status, message))
                        }
                    }
                }

                appendLog("Committing Package Installer session $sessionId")
                coroutineContext.ensureActive()
                session.commit(intentSender)
            }

            val outcome = withTimeoutOrNull(INSTALL_STATUS_TIMEOUT_MS) { resultDeferred.await() } ?: run {
                resultDeferred.cancel()
                confirmation.close()
                InstallOutcome(PackageInstaller.STATUS_FAILURE_TIMEOUT, app.getString(R.string.installer_hint_timeout))
            }

            val installedDespiteFailure =
                outcome.status != PackageInstaller.STATUS_SUCCESS &&
                    expectedPackage != null &&
                    confirmInstallCompleted(apkFiles, expectedPackage, beforeInstall)
            outcome.requireInstalled(installedDespiteFailure) { app.getString(R.string.split_installer_failed) }
            if (installedDespiteFailure) {
                // Code adapted from Morphe, see third-party/NOTICE for more information
                // https://github.com/MorpheApp/morphe-manager/pull/598
                appendLog(
                    "Package Installer reported failure but APK verification succeeded for " +
                        expectedPackage
                )
            }
            completed = true
        } finally {
            resultDeferred.cancel()
            confirmation.close()
            if (!completed) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
        }
    }

    // Code adapted from Morphe, see third-party/NOTICE for more information
    // https://github.com/MorpheApp/morphe-manager/pull/598
    private fun confirmInstallCompleted(
        apkFiles: List<File>,
        expectedPackage: String,
        beforeInstall: InstalledPackageSnapshot?
    ): Boolean {
        val afterInstall = pm.installedPackageSnapshot(expectedPackage) ?: return false
        return afterInstall.changedSince(beforeInstall) && afterInstall.matches(apkFiles)
    }

    private suspend fun installWithRootPackageManager(apkFiles: List<File>) {
        rootInstaller.installPackageFiles(
            apkFiles = apkFiles,
            onLog = ::appendLog,
            registerCancelCleanup = ::registerCancelCleanupAction
        )
    }

    private suspend fun prepareSplitApkFiles(
        source: File,
        workspace: File,
        moveStagedCopy: Boolean
    ): List<File> = withContext(Dispatchers.IO) {
        if (!source.exists()) {
            throw FileNotFoundException(app.getString(R.string.merge_split_apk_input_missing))
        }
        appendLog("Preparing split archive: ${source.absolutePath}")

        stateFlow.update {
            it.copy(statusMessage = app.getString(R.string.split_installer_extracting))
        }
        appendLog(app.getString(R.string.split_installer_extracting))

        val invalidSource = app.getString(R.string.merge_split_apk_input_invalid)
        val input = SplitApkPreparer.prepareLocalInput(
            source = source,
            workspace = workspace,
            checkCancelled = coroutineContext::ensureActive,
            moveStagedCopy = moveStagedCopy,
            readPackage = pm::getPatchInputInfo
        )
        if (input == null || input.standalonePackage != null) throw IOException(invalidSource)
        val files = SplitApkPreparer.extractForInstall(
            input.file, workspace.resolve("apks"),
            invalidSourceMessage = invalidSource,
        )
        appendLog("Extracted ${files.size} APK entries from archive")
        files.onEach { appendLog("Prepared split entry: ${it.name} (${it.length()} bytes)") }
    }

    @Suppress("DEPRECATION")
    private fun readPackageArchiveInfo(path: String) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.packageManager.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(0L))
        } else {
            app.packageManager.getPackageArchiveInfo(path, 0)
        }

    private fun resolveExpectedPackageName(apkFiles: List<File>): String? =
        apkFiles.asSequence()
            .mapNotNull { file -> readPackageArchiveInfo(file.absolutePath)?.packageName }
            .firstOrNull()

    private fun registerCancelCleanupAction(action: () -> Unit) {
        synchronized(cleanupLock) {
            cancelCleanupActions += action
        }
    }

    private fun runCancelCleanupActions() {
        val actions = synchronized(cleanupLock) {
            val snapshot = cancelCleanupActions.toList()
            cancelCleanupActions.clear()
            snapshot
        }
        if (actions.isNotEmpty()) {
            appendLog("Running ${actions.size} cleanup action(s)")
        }
        actions.forEach { action ->
            runCatching { action() }
        }
    }

    private fun clearCancelCleanupActions() {
        synchronized(cleanupLock) {
            cancelCleanupActions.clear()
        }
    }

    private fun appendLog(message: String) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return
        val timestamp = "%1\$tH:%1\$tM:%1\$tS".format(Date())
        stateFlow.update { current ->
            current.copy(
                logEntries = current.logEntries + "[$timestamp] $trimmed"
            )
        }
    }

    private fun startLogSession() {
        stateFlow.update { current ->
            current.copy(
                inProgress = true,
                installedPackageName = null,
                errorMessage = null,
                successMessage = null,
                logEntries = emptyList(),
                logComplete = false,
                logSessionId = current.logSessionId + 1
            )
        }
    }

    private fun buildLogContent(context: Context): String = buildString {
        appendLine(context.getString(R.string.tools_split_installer_title))
        appendLine("Generated at: ${Date()}")
        appendLine("Input: ${stateFlow.value.inputName ?: "n/a"}")
        appendLine()
        appendLine("------------")
        appendLine("Raw installer log:")
        appendLine("------------")
        if (stateFlow.value.logEntries.isEmpty()) {
            appendLine("No log messages recorded.")
        } else {
            stateFlow.value.logEntries.forEach { appendLine(it) }
        }
    }

    fun getLogContent(context: Context): String = buildLogContent(context)

    fun exportLogsToPath(
        context: Context,
        target: Path,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        val exportSucceeded = runCatching {
            withContext(Dispatchers.IO) {
                target.parent?.let { Files.createDirectories(it) }
                Files.newBufferedWriter(
                    target,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING
                ).use { writer ->
                    writer.write(buildLogContent(context))
                }
            }
        }.isSuccess

        if (!exportSucceeded) {
            app.toast(app.getString(R.string.split_installer_log_export_failed))
            onResult(false)
            return@launch
        }

        app.toast(app.getString(R.string.split_installer_log_export_success))
        onResult(true)
    }

    fun openInstalledApp(): Boolean {
        val packageName = stateFlow.value.installedPackageName ?: return false
        val launchIntent = app.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            app.startActivity(launchIntent)
            appendLog("Opened installed app: $packageName")
            true
        }.getOrDefault(false)
    }

    fun exportLogsToUri(
        context: Context,
        target: Uri?,
        onResult: (Boolean) -> Unit = {}
    ) = viewModelScope.launch {
        if (target == null) {
            onResult(false)
            return@launch
        }

        val exportSucceeded = runCatching {
            withContext(Dispatchers.IO) {
                app.contentResolver.openOutputStream(target, "wt")
                    ?.bufferedWriter(StandardCharsets.UTF_8)
                    ?.use { writer ->
                        writer.write(buildLogContent(context))
                    }
                    ?: throw IOException("Could not open output stream for split installer log export")
            }
        }.isSuccess

        if (!exportSucceeded) {
            app.toast(app.getString(R.string.split_installer_log_export_failed))
            onResult(false)
            return@launch
        }

        app.toast(app.getString(R.string.split_installer_log_export_success))
        onResult(true)
    }

    companion object {
        private const val MIN_MANUAL_REFRESH_SHIMMER_MS = 3_000L
    }
}

/** Only picker inputs are copied. Their bytes belong to this attempt, even if the provider fails mid-read. */
internal fun stageSplitInstallInput(
    workspace: File, displayName: String?, checkCancelled: () -> Unit, open: () -> InputStream?,
): File {
    // The provider label is for display, not a filesystem component. Keep known container
    // formats; for unlabeled input the .apk probe checks the outer manifest before unwrapping.
    val extension = displayName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
    val suffix = when (extension) { "apks", "apkm", "xapk", "zip" -> extension; else -> "apk" }
    val destination = workspace.resolve("input.$suffix")
    val input = open() ?: throw FileNotFoundException("Unable to open selected file")
    input.use {
        destination.outputStream().use { output ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                checkCancelled()
                val count = it.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        }
    }
    return destination
}

private val PACKAGE_NAME_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")

internal fun verifiedSplitPackageFromName(name: String?, matchesInstalled: (String) -> Boolean): String? {
    val leaf = name?.trim()?.substringAfterLast('/')?.substringAfterLast('\\') ?: return null
    val stem = if (leaf.substringAfterLast('.').lowercase(Locale.ROOT) in setOf("apk", "apks", "apkm", "xapk", "zip"))
        leaf.substringBeforeLast('.') else leaf
    return sequenceOf(stem, stem.substringBeforeLast('_'), stem.substringBefore('_')).distinct()
        .filter(PACKAGE_NAME_PATTERN::matches)
        .firstOrNull { candidate ->
            try {
                matchesInstalled(candidate)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false // An optional Open action must not turn a completed install into a failure.
            }
        }
}

// Mask cancellation before switching dispatcher so returning to the UI can release the retry gate.
internal suspend fun finishSplitInstall(cleanup: suspend () -> Unit, release: () -> Unit) = withContext(NonCancellable) {
    try {
        withContext(Dispatchers.IO) { cleanup() }
    } finally {
        release()
    }
}

data class SplitApkInstallerState(
    val checkingAvailability: Boolean = true,
    val shizukuAvailable: Boolean = false,
    val rootAvailable: Boolean = false,
    val inProgress: Boolean = false,
    val activeMode: SplitInstallMode? = null,
    val inputName: String? = null,
    val installedPackageName: String? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val successMessage: String? = null,
    val logEntries: List<String> = emptyList(),
    val logComplete: Boolean = false,
    val logSessionId: Long = 0L
)

enum class SplitInstallMode {
    NORMAL,
    PRIVILEGED
}

internal data class InstallOutcome(
    val status: Int,
    val message: String?
) {
    fun requireInstalled(verified: Boolean, defaultMessage: () -> String) {
        if (status == PackageInstaller.STATUS_SUCCESS || verified) return
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            throw CancellationException("Split install aborted by Package Installer")
        }
        throw IOException(message ?: defaultMessage())
    }
}

internal fun Intent.readConfirmationIntent(): Intent? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(Intent.EXTRA_INTENT)
    }
}

internal object IntentSenderCompat {
    fun create(callback: (Intent) -> Unit): IntentSender {
        val binder = object : android.content.IIntentSender.Stub() {
            override fun send(
                code: Int,
                intent: Intent?,
                resolvedType: String?,
                finishedReceiver: android.content.IIntentReceiver?,
                requiredPermission: String?,
                options: Bundle?
            ): Int {
                intent?.let(callback)
                return 0
            }

            override fun send(
                code: Int,
                intent: Intent?,
                resolvedType: String?,
                whitelistToken: IBinder?,
                finishedReceiver: android.content.IIntentReceiver?,
                requiredPermission: String?,
                options: Bundle?
            ) {
                intent?.let(callback)
            }
        }

        val constructor = IntentSender::class.java.getDeclaredConstructor(android.content.IIntentSender::class.java)
        constructor.isAccessible = true
        return constructor.newInstance(binder)
    }
}
