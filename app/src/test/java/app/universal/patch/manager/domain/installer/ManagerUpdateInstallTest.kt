package app.universal.patch.manager.domain.installer

import android.app.Activity
import android.content.pm.PackageInstaller
import androidx.activity.result.ActivityResult
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ManagerUpdateInstallTest {
    private fun CoroutineScope.afterNegativeCallbackGrace(failureGraceMillis: Long = 8_500L): CompletableDeferred<InstallResult> {
        lateinit var finish: (Boolean) -> Unit
        lateinit var graceExpired: () -> Unit
        val monitor = InstallConfirmationMonitor(PendingInstallConfirmations(), 42, "manager", watch = {
            finish = it
            AutoCloseable { }
        }, afterStatusGrace = { graceExpired = it })
        val result = CompletableDeferred<InstallResult>()
        monitor.start { success ->
            result.completeFromSessionFinished(success, InstallResult.Success,
                InstallResult.Failure(PackageInstaller.STATUS_FAILURE, null), this, failureGraceMillis)
        }
        finish(false)
        graceExpired()
        return result
    }

    @Test
    fun `delayed destroyed session status still launches update fallback`() = runBlocking {
        val result = afterNegativeCallbackGrace()
        result.completeFromInstallStatus(PackageInstaller.STATUS_FAILURE, "Session destroyed")
        var launched = 0
        val installed = installManagerUpdate(
            installSession = { result.awaitInstallStatus() }, prepareFallback = { Unit },
            launchForResult = { launched++; ActivityResult(Activity.RESULT_OK, null) }, cleanFallback = {}
        )
        assertEquals(InstallResult.Success, installed)
        assertEquals(1, launched)
    }

    @Test
    fun `delayed user cancellation is not an update error and does not launch fallback`() = runBlocking {
        val result = afterNegativeCallbackGrace()
        result.completeFromInstallStatus(PackageInstaller.STATUS_FAILURE_ABORTED, "User cancelled")
        assertFailsWith<InstallCancelledException> {
            installManagerUpdate<Unit>(
                { result.awaitInstallStatus() }, { error("unexpected staging") },
                { error("unexpected fallback") }, { error("unexpected cleanup") }
            )
        }
        Unit
    }

    @Test
    fun `negative callback without status reports failure before the user action timeout`() = runBlocking {
        assertEquals(InstallResult.Failure(PackageInstaller.STATUS_FAILURE, null),
            afterNegativeCallbackGrace(failureGraceMillis = 1).awaitInstallStatus(timeoutMillis = 2_000))
    }

    @Test
    fun `absence of both terminal signals still times out`() = runBlocking {
        assertEquals(InstallResult.Failure(PackageInstaller.STATUS_FAILURE_TIMEOUT, null),
            CompletableDeferred<InstallResult>().awaitInstallStatus(timeoutMillis = 1))
    }

    @Test
    fun `dead session fallback is not triggered by an APK path or package name`() {
        assertTrue("INSTALL_FAILED_ABORTED: Session 42 was abandoned".isDeadSessionMessage())
        assertTrue("Session is already dead".isDeadSessionMessage())
        assertTrue("INSTALL_FAILED_INTERNAL_ERROR: Session destroyed".isDeadSessionMessage())
        kotlin.test.assertFalse("Invalid APK /data/Session destroyed.apk".isDeadSessionMessage())
        kotlin.test.assertFalse("INSTALL_FAILED_ABORTED: User rejected permissions".isDeadSessionMessage())
        kotlin.test.assertFalse("Invalid APK /data/app/deadbeef/base.apk".isDeadSessionMessage())
        kotlin.test.assertFalse("Failed to install app.abandoned.game".isDeadSessionMessage())
    }

    @Test
    fun ordinaryErrorsAndDismissalsDoNotStartASecondInstaller() = runBlocking {
        suspend fun attempt(status: Int, message: String) = installManagerUpdate<Unit>(
            installSession = {
                CompletableDeferred<InstallResult>().also { it.completeFromInstallStatus(status, message) }.await()
            },
            prepareFallback = { error("Unexpected second installer: $message") },
            launchForResult = { error("Unexpected launch") }, cleanFallback = {}
        )
        val invalid = "INSTALL_FAILED_INVALID_APK: Failed to parse /data/Dead Session.apk"
        assertEquals(InstallResult.Failure(PackageInstaller.STATUS_FAILURE_INVALID, invalid),
            attempt(PackageInstaller.STATUS_FAILURE_INVALID, invalid))
        // Even an exact-looking reason cannot override a specific invalid-APK status.
        assertEquals(InstallResult.Failure(PackageInstaller.STATUS_FAILURE_INVALID, "Dead session"),
            attempt(PackageInstaller.STATUS_FAILURE_INVALID, "Dead session"))
        val path = "Failed reading /data/Session was abandoned.apk"
        assertEquals(InstallResult.Failure(PackageInstaller.STATUS_FAILURE, path),
            attempt(PackageInstaller.STATUS_FAILURE, path))
        assertFailsWith<InstallCancelledException> {
            attempt(PackageInstaller.STATUS_FAILURE_ABORTED, "User rejected /data/Dead Session.apk")
        }
        Unit
    }

    @Test
    fun `only the commit rejection for this destroyed session enables fallback`() {
        assertFailsWith<SessionDeadException> {
            commitInstallSession(42) { throw SecurityException("commit of session 42 not allowed after destruction") }
        }
        for (message in listOf("commit of session 43 not allowed after destruction", "Caller has no access")) {
            assertFailsWith<SecurityException> { commitInstallSession(42) { throw SecurityException(message) } }
        }
    }

    @Test
    fun `explicit installer error is not mistaken for cancellation or success`() {
        for (code in listOf(Activity.RESULT_CANCELED, Activity.RESULT_OK, Activity.RESULT_FIRST_USER)) {
            assertEquals(InstallResult.Failure(android.content.pm.PackageInstaller.STATUS_FAILURE, "signature"),
                managerFallbackResult(code, -7, "signature"))
        }
        assertFailsWith<InstallCancelledException> { managerFallbackResult(Activity.RESULT_FIRST_USER, -115, null) }
    }

    @Test
    fun `cancellation while awaiting the fallback removes only its staging file`() = runBlocking {
        var cleaned = 0
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            installManagerUpdate(
                installSession = { throw SessionDeadException(null) }, prepareFallback = { "stage" },
                launchForResult = { throw kotlinx.coroutines.CancellationException("screen closed") },
                cleanFallback = { assertEquals("stage", it); cleaned++ }
            )
        }
        assertEquals(1, cleaned)
    }

    @Test
    fun `back leaves the downloaded APK ready and retry can complete`() = runBlocking {
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val download = File(cache, "updater.apk").apply { writeText("one download") }
            var attempts = 0
            val answers = ArrayDeque(listOf(Activity.RESULT_CANCELED, Activity.RESULT_OK))
            suspend fun attempt() = installManagerUpdate(
                installSession = { throw SessionDeadException("dead") },
                prepareFallback = { download.copyTo(File(cache, "stage-${++attempts}.apk")) },
                launchForResult = { staged ->
                    assertEquals(download.readText(), staged.readText())
                    ActivityResult(answers.removeFirst(), null)
                },
                cleanFallback = { staged -> assertTrue(staged.delete()) }
            )
            assertFailsWith<InstallCancelledException> { attempt() }
            assertEquals(listOf(download), cache.listFiles()!!.toList())
            assertEquals(InstallResult.Success, attempt())
            assertEquals(2, attempts)
            assertEquals(listOf(download), cache.listFiles()!!.toList())
        } finally {
            cache.deleteRecursively()
        }
        Unit
    }

    @Test
    fun `session success conflict and ordinary cancellation never launch the fallback`() = runBlocking {
        suspend fun attempt(session: suspend () -> InstallResult) = installManagerUpdate<Unit>(
            session, { error("unexpected staging") }, { error("unexpected Android installer") }, { error("unexpected cleanup") }
        )
        assertEquals(InstallResult.Success, attempt { InstallResult.Success })
        val conflict = InstallResult.Conflict("signature")
        assertEquals(conflict, attempt { conflict })
        assertFailsWith<InstallCancelledException> { attempt { throw InstallCancelledException() } }
        Unit
    }

    @Test
    fun `non-cancel installer failure is not reported as success or dismissal`() = runBlocking {
        var cleaned = false
        val result = installManagerUpdate(
            installSession = { throw SessionDeadException(null) }, prepareFallback = { Unit },
            launchForResult = { ActivityResult(Activity.RESULT_FIRST_USER, null) }, cleanFallback = { cleaned = true }
        )
        assertIs<InstallResult.Failure>(result)
        assertTrue(cleaned)
    }
}
