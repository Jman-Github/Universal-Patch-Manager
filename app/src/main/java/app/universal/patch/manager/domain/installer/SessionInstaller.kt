package app.universal.patch.manager.domain.installer

import android.annotation.SuppressLint
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import app.universal.patch.manager.util.InstalledPackageSnapshot
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.util.installedPackageSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import app.universal.patch.manager.patcher.morphe.MorpheRuntimeBridge
import java.util.concurrent.atomic.AtomicBoolean

// Code adapted from Morphe, see third-party/NOTICE for more information
// https://github.com/MorpheApp/morphe-manager/blob/b394eb8c4319ff16198193b49e204dfd352d208f/app/src/main/java/app/morphe/manager/domain/installer/SessionInstaller.kt
class SessionInstaller(
    private val app: Application,
    private val pm: PM
) {
    internal val confirmations = PendingInstallConfirmations()

    internal fun watchConfirmation(sessionId: Int, packageName: String?, onProgress: (Float) -> Unit = {}) =
        watchInstallConfirmation(app, confirmations, sessionId, packageName, onProgress)

    /**
     * Installs [apkFile] directly from app storage using Android's PackageInstaller session API.
     *
     * @throws InstallCancelledException when the user dismisses the system confirmation.
     * @throws SessionDeadException when an OEM kills the session before it can complete.
     */
    suspend fun install(
        apkFile: File,
        expectedPackage: String,
        onUserActionLaunched: () -> Unit = {}
    ): InstallResult = withInstallApkFiles(apkFile, app.cacheDir) { apkFiles ->
        val beforeInstall = withContext(Dispatchers.IO) {
            pm.installedPackageSnapshot(expectedPackage, includeHashes = false)
        }
        try {
            val profile = withContext(Dispatchers.IO) { installProfileOf(apkFiles.first()) }
            val result = installInternal(apkFiles, expectedPackage, profile, onUserActionLaunched)
            val finalResult = if (profile != null && result is InstallResult.Failure && isDexMetadataRejection(result.message)) {
                installInternal(apkFiles, expectedPackage, null, onUserActionLaunched)
            } else result
            // Without a detailed result, accept only a changed install matching these APKs.
            if (finalResult is InstallResult.Failure &&
                (finalResult.status == PackageInstaller.STATUS_FAILURE_TIMEOUT ||
                    (finalResult.status == PackageInstaller.STATUS_FAILURE && finalResult.message == null)) &&
                confirmInstallCompleted(apkFiles, expectedPackage, beforeInstall)
            ) InstallResult.Success else finalResult
        } catch (_: InstallCancelledException) {
            // Code adapted from Morphe, see third-party/NOTICE for more information
            // https://github.com/MorpheApp/morphe-manager/pull/598
            if (confirmInstallCompleted(apkFiles, expectedPackage, beforeInstall)) {
                Log.w(
                    TAG,
                    "Install callback reported cancelled but APK verification succeeded for $expectedPackage"
                )
                InstallResult.Success
            } else {
                throw InstallCancelledException()
            }
        }
    }

    @SuppressLint("RequestInstallPackagesPolicy")
    private suspend fun installInternal(
        apkFiles: List<File>,
        expectedPackage: String,
        profile: ByteArray?,
        onUserActionLaunched: () -> Unit
    ): InstallResult = withContext(Dispatchers.IO) {
        require(apkFiles.isNotEmpty() && apkFiles.all { it.isFile }) { "APK files do not exist." }

        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply {
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            setOriginatingUid(Process.myUid())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setRequestUpdateOwnership(true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setPackageSource(PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }

        val sessionId = installer.createSession(params)
        Log.d(TAG, "Created session $sessionId for ${apkFiles.size} APK(s)")
        val confirmation = watchConfirmation(sessionId, expectedPackage)
        val result = CompletableDeferred<InstallResult>()
        val installerFinished = AtomicBoolean(false)
        var registeredReceiver: BroadcastReceiver? = null
        try {
            installer.openSession(sessionId).use { session ->
                apkFiles.forEachIndexed { index, apkFile ->
                    ensureActive()
                    val name = if (index == 0) "base.apk" else "split-$index.apk"
                    session.openWrite(name, 0, apkFile.length()).use { output ->
                        apkFile.inputStream().use { input -> input.copyInstallPayloadTo(output) }
                        session.fsync(output)
                    }
                }

                profile?.let { session.writeDexMetadata(it) }
                val statusIntent = Intent(ACTION_INSTALL_STATUS).apply {
                    `package` = app.packageName
                    putExtra(EXTRA_SESSION_ID, sessionId)
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    app,
                    sessionId,
                    statusIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )

                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (intent.getIntExtra(EXTRA_SESSION_ID, -1) != sessionId || result.isCompleted) return
                        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        Log.d(TAG, "Session $sessionId status=$status message=$message")
                        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                            val prompt = intent.confirmationIntent()
                            if (prompt == null) {
                                confirmation.close()
                                result.complete(InstallResult.Failure(PackageInstaller.STATUS_FAILURE, "Installer confirmation was unavailable"))
                            } else {
                                confirmation.show(
                                    open = { prompt.launchInstallConfirmation(app) },
                                    onCancel = { result.completeExceptionally(InstallCancelledException()) },
                                    onError = { result.complete(InstallResult.Failure(PackageInstaller.STATUS_FAILURE, it.message)) },
                                    onShown = onUserActionLaunched
                                )
                            }
                            return
                        }
                        installerFinished.set(true)
                        confirmation.close()
                        result.completeFromInstallStatus(status, message)
                    }
                }
                registerReceiver(receiver)
                registeredReceiver = receiver
                confirmation.start { success ->
                    installerFinished.set(true)
                    result.completeFromSessionFinished(success, InstallResult.Success,
                        InstallResult.Failure(PackageInstaller.STATUS_FAILURE, null), this)
                }
                ensureActive()
                commitInstallSession(sessionId) { session.commit(pendingIntent.intentSender) }
            }
            result.awaitInstallStatus()
        } finally {
            result.cancel()
            confirmation.close()
            registeredReceiver?.let(::unregisterReceiver)
            if (!installerFinished.get()) runCatching { installer.abandonSession(sessionId) }
        }
    }

    private suspend fun confirmInstallCompleted(
        apkFiles: List<File>,
        expectedPackage: String,
        beforeInstall: InstalledPackageSnapshot?
    ): Boolean = withContext(Dispatchers.IO) {
        val afterInstall = pm.installedPackageSnapshot(expectedPackage)
            ?: return@withContext false
        afterInstall.changedSince(beforeInstall) && afterInstall.matches(apkFiles)
    }

    private fun registerReceiver(receiver: BroadcastReceiver) {
        val filter = IntentFilter(ACTION_INSTALL_STATUS)
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun unregisterReceiver(receiver: BroadcastReceiver) {
        runCatching { app.unregisterReceiver(receiver) }
    }

    @Suppress("DEPRECATION", "UnsafeIntentLaunch")
    private fun Intent.confirmationIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            getParcelableExtra(Intent.EXTRA_INTENT)
        }

    private companion object {
        const val TAG = "UPM SessionInstaller"
        const val ACTION_INSTALL_STATUS = "app.universal.patch.manager.INSTALL_STATUS"
        const val EXTRA_SESSION_ID = "session_id"
    }
}

internal const val INSTALL_STATUS_TIMEOUT_MS = 10 * 60 * 1000L

// A failed callback has no reason. Allow late cancellation or dead-session details without
// keeping a finished session busy for the full user-confirmation timeout.
internal fun <T> CompletableDeferred<T>.completeFromSessionFinished(
    success: Boolean,
    successValue: T,
    failureValue: T,
    scope: CoroutineScope,
    failureGraceMillis: Long = 8_500L // Ten seconds including the monitor's initial 1.5 seconds.
) {
    if (success) {
        complete(successValue)
        return
    }
    scope.launch {
        if (withTimeoutOrNull(failureGraceMillis) { join() } == null) complete(failureValue)
    }
}

internal fun CompletableDeferred<InstallResult>.completeFromInstallStatus(status: Int, message: String?) {
    when {
        status == PackageInstaller.STATUS_SUCCESS -> complete(InstallResult.Success)
        status == PackageInstaller.STATUS_FAILURE_CONFLICT -> complete(InstallResult.Conflict(message))
        (status == PackageInstaller.STATUS_FAILURE || status == PackageInstaller.STATUS_FAILURE_ABORTED) &&
            message.isDeadSessionMessage() -> completeExceptionally(SessionDeadException(message))
        status == PackageInstaller.STATUS_FAILURE_ABORTED -> completeExceptionally(InstallCancelledException())
        else -> complete(InstallResult.Failure(status, message))
    }
}

internal suspend fun CompletableDeferred<InstallResult>.awaitInstallStatus(timeoutMillis: Long = INSTALL_STATUS_TIMEOUT_MS) =
    withTimeoutOrNull(timeoutMillis) { await() } ?: InstallResult.Failure(PackageInstaller.STATUS_FAILURE_TIMEOUT, null)

// Match the installer reason itself, not words embedded in an APK path or an unrelated diagnostic.
private val deadSessionMessage = Regex(
    """(?:INSTALL_FAILED_(?:INTERNAL_ERROR|ABORTED):\s*)?""" +
        """(?:session(?:\s+#?\d+)?\s+(?:(?:is|was|has|been|already|marked|as)\s+)*(?:dead|abandoned|destroyed)|(?:dead|abandoned)\s+session)\.?""",
    RegexOption.IGNORE_CASE
)
internal fun String?.isDeadSessionMessage() = this != null && deadSessionMessage.matches(trim())

/** AOSP can reject a destroyed session at commit, before it can send a status intent. */
internal inline fun commitInstallSession(sessionId: Int, commit: () -> Unit) {
    try {
        commit()
    } catch (error: SecurityException) {
        if (error.message != "commit of session $sessionId not allowed after destruction") throw error
        throw SessionDeadException(error.message)
    }
}

sealed interface InstallResult {
    data object Success : InstallResult
    data class Conflict(val message: String?) : InstallResult
    data class Failure(val status: Int, val message: String?) : InstallResult
}

class InstallCancelledException : Exception("Installation cancelled")

class SessionDeadException(message: String?) : Exception(message)

// Code adapted from Morphe, see third-party/NOTICE for more information
// https://github.com/MorpheApp/morphe-manager/blob/dev/app/src/main/java/app/morphe/manager/domain/installer/DexMetadataFiles.kt

/** Set once the platform has rejected dex metadata, so later installs leave it out. */
@Volatile
private var dexMetadataRejected = false

/**
 * The install profile of [apk] as dex metadata, or null if it has none or the platform rejected
 * one before. Without it the app still installs, only uncompiled.
 */
internal fun installProfileOf(apk: File): ByteArray? =
    if (dexMetadataRejected) null else MorpheRuntimeBridge.dexMetadata(apk)

/**
 * Whether an install failed with [message] over its dex metadata, which [installProfileOf] then
 * leaves out, so the install can be repeated as it is and later ones need no second attempt.
 */
internal fun isDexMetadataRejection(message: String?): Boolean {
    if (message?.contains("INSTALL_FAILED_BAD_DEX_METADATA") != true) return false
    dexMetadataRejected = true
    Log.w("DexMetadata", "Dex metadata rejected by the platform ($message), installing without it")
    return true
}

internal fun PackageInstaller.Session.writeDexMetadata(profile: ByteArray) {
    openWrite("base.dm", 0, profile.size.toLong()).use { out ->
        out.write(profile)
        fsync(out)
    }
}
