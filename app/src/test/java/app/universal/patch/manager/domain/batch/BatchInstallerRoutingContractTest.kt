package app.universal.patch.manager.domain.batch

import app.universal.patch.manager.domain.installer.InstallCancelledException
import app.universal.patch.manager.domain.installer.InstallerManager
import app.universal.patch.manager.domain.installer.SessionDeadException
import app.universal.patch.manager.domain.installer.root.RootMountPhase
import app.universal.patch.manager.domain.installer.root.RootMountResult
import app.universal.patch.manager.domain.installer.root.RootRecoveryState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BatchInstallerRoutingContractTest {
    @Test
    fun `scheduled Shizuku patching resolves Standard availability`() {
        assertEquals(false, batchForcedUseMount(scheduled = true, autoInstallWithShizuku = true))
        assertEquals(null, batchForcedUseMount(scheduled = true, autoInstallWithShizuku = false))
        assertEquals(null, batchForcedUseMount(scheduled = false, autoInstallWithShizuku = true))
    }

    @Test
    fun `unsafe root mount outcomes stop installer fallback`() {
        assertFalse(rootMountAllowsBatchFallback(RootMountResult.Busy(null)))
        assertFalse(
            rootMountAllowsBatchFallback(
                RootMountResult.Failure(
                    phase = RootMountPhase.ROLLING_BACK,
                    recoveryState = RootRecoveryState.NONE,
                    diagnosticId = "diagnostic",
                    message = "failed"
                )
            )
        )
        assertFalse(
            rootMountAllowsBatchFallback(
                RootMountResult.RecoveredToPreviousMount("tx", "diagnostic")
            )
        )
    }

    @Test
    fun `cancelling an install confirmation suppresses fallback but a dead session does not`() {
        val cancellation = InstallCancelledException()
        val cancelled = BatchInstallAttempt(cancellation)
        assertFalse(cancelled.succeeded)
        assertEquals(cancellation.message, cancelled.failure)
        assertFalse(cancelled.allowFallback)

        val failed = BatchInstallAttempt(SessionDeadException(cancellation.message))
        assertFalse(failed.succeeded)
        assertTrue(failed.allowFallback)
        assertFalse(BatchInstallAttempt(SessionDeadException(null)).succeeded)
    }

    @Test
    fun `interactive default install can offer the configured fallback`() {
        assertTrue(
            shouldOfferBatchFallback(
                scheduled = false,
                chooseInstallerPerInstall = false,
                explicitInstaller = false,
                attemptedToken = InstallerManager.Token.Shizuku,
                primaryToken = InstallerManager.Token.Shizuku,
                fallbackToken = InstallerManager.Token.Internal
            )
        )
    }

    @Test
    fun `automatic and explicit installs never offer the global fallback`() {
        assertFalse(
            shouldOfferBatchFallback(
                scheduled = true,
                chooseInstallerPerInstall = false,
                explicitInstaller = false,
                attemptedToken = InstallerManager.Token.Shizuku,
                primaryToken = InstallerManager.Token.Shizuku,
                fallbackToken = InstallerManager.Token.Internal
            )
        )
        assertFalse(
            shouldOfferBatchFallback(
                scheduled = false,
                chooseInstallerPerInstall = false,
                explicitInstaller = true,
                attemptedToken = InstallerManager.Token.Shizuku,
                primaryToken = InstallerManager.Token.Shizuku,
                fallbackToken = InstallerManager.Token.Internal
            )
        )
        assertFalse(
            shouldOfferBatchFallback(
                scheduled = false,
                chooseInstallerPerInstall = true,
                explicitInstaller = false,
                attemptedToken = InstallerManager.Token.Shizuku,
                primaryToken = InstallerManager.Token.Shizuku,
                fallbackToken = InstallerManager.Token.Internal
            )
        )
    }

    @Test
    fun `verified stock recovery permits installer fallback`() {
        assertTrue(
            rootMountAllowsBatchFallback(
                RootMountResult.RecoveredToStock("tx", "diagnostic")
            )
        )
        assertTrue(
            rootMountAllowsBatchFallback(
                RootMountResult.Failure(
                    phase = RootMountPhase.ROLLING_BACK,
                    recoveryState = RootRecoveryState.STOCK,
                    diagnosticId = "diagnostic",
                    message = "failed"
                )
            )
        )
        assertTrue(
            rootMountAllowsBatchFallback(
                RootMountResult.RequiresRepatch("Repatch required")
            )
        )
    }
}
