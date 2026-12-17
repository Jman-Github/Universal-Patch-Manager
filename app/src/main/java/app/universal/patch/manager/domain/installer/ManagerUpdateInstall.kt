package app.universal.patch.manager.domain.installer

import android.app.Activity
import android.content.pm.PackageInstaller
import androidx.activity.result.ActivityResult
import kotlinx.coroutines.withTimeoutOrNull

/** The session remains the default. Only a dead session stages a new, result-returning intent. */
internal suspend fun <Plan> installManagerUpdate(
    installSession: suspend () -> InstallResult,
    prepareFallback: suspend () -> Plan,
    launchForResult: suspend (Plan) -> ActivityResult,
    cleanFallback: (Plan) -> Unit
): InstallResult {
    try {
        return installSession()
    } catch (_: SessionDeadException) {
        // Reuse the downloaded APK. Only the temporary share copy belongs to the fallback.
    }
    val plan = prepareFallback()
    try {
        val answer = withTimeoutOrNull(INSTALL_STATUS_TIMEOUT_MS) { launchForResult(plan) }
            ?: return InstallResult.Failure(PackageInstaller.STATUS_FAILURE_TIMEOUT, null)
        return managerFallbackResult(
            answer.resultCode,
            answer.data?.getIntExtra("android.intent.extra.INSTALL_RESULT", 0) ?: 0,
            answer.data?.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        )
    } finally {
        cleanFallback(plan)
    }
}

/** ACTION_INSTALL_PACKAGE supplies a legacy PackageManager result; an explicit error is not Back. */
internal fun managerFallbackResult(resultCode: Int, legacyCode: Int, message: String?): InstallResult {
    if (legacyCode == -115 /* INSTALL_FAILED_ABORTED */) throw InstallCancelledException()
    if (legacyCode < 0) return InstallResult.Failure(PackageInstaller.STATUS_FAILURE, message ?: "INSTALL_FAILED ($legacyCode)")
    return when (resultCode) {
        Activity.RESULT_OK -> InstallResult.Success
        Activity.RESULT_CANCELED -> throw InstallCancelledException()
        else -> InstallResult.Failure(PackageInstaller.STATUS_FAILURE, message)
    }
}
