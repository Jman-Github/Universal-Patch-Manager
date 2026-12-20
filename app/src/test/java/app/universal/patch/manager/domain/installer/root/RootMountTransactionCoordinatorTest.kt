package app.universal.patch.manager.domain.installer.root

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RootMountTransactionCoordinatorTest {
    @Test
    fun `mount only ignores a stale fallback for the exact module disabled at boot`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        fixture.module.committedState = active.copy(active = false, status = "STOCK")
        fixture.module.snapshotHash = active.patchedSha256
        val stale = fixture.artifact("saved.apk", 2, "another-variant")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY, stale.first, File(active.stockPath))
        )

        assertIs<RootMountResult.Success>(result, "Disabled module blocked by stale APK: $result")
        assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256)
        assertEquals(true, fixture.store.committed?.active)
        assertEquals(1, fixture.module.snapshotCalls)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(1, fixture.verifier.mountCalls)
        assertTrue(fixture.verifier.verifyCalls > 0)
        assertTrue(fixture.installer.replaceCalls.isEmpty())
    }

    @Test
    fun `a failed disabled snapshot cannot turn mount only into a build switch`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        fixture.module.committedState = active.copy(active = false, status = "STOCK")
        val stale = fixture.artifact("saved.apk", 2, "another-variant")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY, stale.first, File(active.stockPath))
        )

        assertEquals(0, fixture.module.stageCalls, "Staged stale APK after failed snapshot")
        assertFalse(result is RootMountResult.Success)
        assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256)
        assertTrue(fixture.installer.replaceCalls.isEmpty())
    }

    @Test
    fun `mount only restages the exact saved APK after use stock loses module metadata`() = runBlocking {
        val fixture = Fixture()
        val inactive = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = inactive
        fixture.module.snapshotHash = inactive.patchedSha256
        fixture.module.enableFailure = IllegalStateException("Missing state.env")
        val saved = fixture.artifact("saved.apk", 2, "previous-patched")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY, saved.first, File(inactive.stockPath))
        )

        assertEquals(1, fixture.module.stageCalls, "Inactive APK reused without metadata")
        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.module.enableCalls)
        assertEquals(1, fixture.verifier.mountCalls)
        assertTrue(fixture.verifier.verifyCalls > 0)
        val mounted = requireNotNull(fixture.store.committed)
        assertTrue(mounted.active)
        assertTrue(mounted.transactionId != inactive.transactionId)
        assertEquals(inactive.patchedSha256, mounted.patchedSha256)
        assertEquals(inactive.stockSha256, mounted.stockSha256)
        assertTrue(fixture.installer.replaceCalls.isEmpty())
    }

    @Test
    fun `mount only still reuses an intact disabled module with a matching saved APK`() = runBlocking {
        val fixture = Fixture()
        val inactive = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = inactive
        fixture.module.committedState = inactive
        val saved = fixture.artifact("saved.apk", 2, "previous-patched")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY, saved.first, File(inactive.stockPath))
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.module.snapshotCalls)
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(inactive.transactionId, fixture.store.committed?.transactionId)
    }

    @Test
    fun `mount only checks exposed stock before reactivating or rebuilding a disabled module`() = runBlocking {
        for (active in listOf(false, true)) {
            val fixture = Fixture()
            val disabled = committed(fixture.initial).copy(active = false, status = "STOCK")
            fixture.store.committed = if (active) committed(fixture.initial) else disabled
            fixture.module.committedState = disabled.takeIf { active }
            fixture.module.snapshotHash = disabled.patchedSha256
            fixture.verifier.clearFailure = java.util.concurrent.TimeoutException()
            val saved = fixture.artifact("saved.apk", 2, if (active) "stale" else "previous-patched")

            val result = fixture.coordinator.execute(
                fixture.request(RootMountOperation.MOUNT_ONLY, saved.first, File(disabled.stockPath))
            )

            assertTrue(fixture.store.activeWrites.isEmpty(), "Journaled before proving stock clear: active=$active")
            assertFalse(result is RootMountResult.Success)
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertEquals(0, fixture.module.enableCalls)
            assertEquals(0, fixture.module.stageCalls)
        }
    }

    @Test
    fun `mount only cannot replace changed stock while restoring missing inactive metadata`() = runBlocking {
        for (installed in listOf(true, false)) {
            val fixture = Fixture()
            val inactive = committed(fixture.initial).copy(active = false, status = "STOCK")
            fixture.store.committed = inactive
            fixture.module.snapshotHash = inactive.patchedSha256
            val saved = fixture.artifact("saved.apk", 2, "previous-patched")
            val changed = fixture.rawState(3, "stock-3").copy(installed = installed)
            fixture.verifier.onRemove = { fixture.reader.state = changed }

            val result = fixture.coordinator.execute(
                fixture.request(RootMountOperation.MOUNT_ONLY, saved.first, File(inactive.stockPath))
            )

            assertTrue(fixture.verifier.removeCalls > 0)
            assertTrue(fixture.installer.replaceCalls.isEmpty(), "Unexpected stock replacement: installed=$installed")
            assertEquals(0, fixture.module.stageCalls)
            assertEquals(0, fixture.module.enableCalls)
            assertFalse(result is RootMountResult.Success)
        }
    }

    @Test
    fun `mount only reuses the active module on exposed stock despite a stale saved fallback`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial).copy(patchedSha256 = testSha256("variant B"))
        fixture.store.committed = active
        fixture.module.committedState = active
        fixture.module.snapshotHash = active.patchedSha256
        val stale = fixture.artifact("saved.apk", 2, "variant A")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY, stale.first, File(active.stockPath))
        )

        assertIs<RootMountResult.Success>(result, "stale fallback blocked a verified module: $result")
        assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(0, fixture.module.stageCalls)
        assertTrue(fixture.installer.replaceCalls.isEmpty())
    }

    @Test
    fun `mount only never stages the stale fallback if the active module cannot be verified`() = runBlocking {
        for (problem in listOf("read", "target", "transaction", "snapshot")) {
            val fixture = Fixture()
            val active = committed(fixture.initial)
            fixture.store.committed = active
            fixture.module.committedState = when (problem) {
                "read" -> null
                "target" -> active.copy(stockPath = "/data/app/other/base.apk")
                "transaction" -> active.copy(transactionId = "other")
                else -> active
            }
            if (problem != "snapshot") fixture.module.snapshotHash = active.patchedSha256
            val stale = fixture.artifact("stale.apk", 2, "variant A")

            val result = fixture.coordinator.execute(
                fixture.request(RootMountOperation.MOUNT_ONLY, stale.first, File(active.stockPath))
            )

            assertFalse(result is RootMountResult.Success, problem)
            assertEquals(0, fixture.module.stageCalls, problem)
            assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256, problem)
            assertTrue(fixture.installer.replaceCalls.isEmpty(), problem)
            if (problem != "snapshot") {
                assertTrue(fixture.store.activeWrites.isEmpty(), problem)
                assertTrue(fixture.shell.commands.none { "force-stop" in it }, problem)
            }
        }
    }

    @Test
    fun `repair uses the active module instead of switching to a stale same version saved APK`() = runBlocking {
        val stock = defaultState()
        val active = committed(stock).copy(patchedSha256 = testSha256("variant B"))
        val fixture = Fixture(stock.copy(baseSha256 = active.patchedSha256))
        fixture.store.committed = active
        fixture.module.committedState = active
        fixture.module.snapshotHash = active.patchedSha256
        fixture.verifier.onRemove = { fixture.reader.state = stock }
        val stale = fixture.artifact("older-saved.apk", 2, "variant A")
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val restored = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)
            val result = restored?.result ?: fixture.coordinator.execute(
                fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, stale.first)
            )
            assertIs<RootMountResult.Success>(result)
            assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256, "repair changed the payload")
            assertEquals(0, fixture.module.stageCalls)
            assertEquals(1, fixture.verifier.mountCalls)
            assertTrue(fixture.reader.inspectedPaths.isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `repair defers a stale saved build when the active module read fails`() = runBlocking {
        checkUnverifiedActiveRepair { _, _ -> null }
    }

    @Test
    fun `repair cannot switch bundles when the active module identity disagrees`() = runBlocking {
        checkUnverifiedActiveRepair { active, stale -> active.copy(patchedSha256 = stale.sha256) }
    }

    @Test
    fun `repair cannot reuse an active module from another transaction`() = runBlocking {
        checkUnverifiedActiveRepair { active, _ -> active.copy(transactionId = "other") }
    }

    @Test
    fun `repair rechecks the approved module after taking the package lock`() = runBlocking {
        for (unreadable in listOf(false, true)) {
            val fixture = Fixture()
            val active = committed(fixture.initial)
            fixture.store.committed = active
            fixture.module.committedState = active
            fixture.module.snapshotHash = active.patchedSha256
            fixture.lock.onAcquire = {
                fixture.module.committedState = if (unreadable) null else active.copy(transactionId = "other")
            }
            val cache = kotlin.io.path.createTempDirectory().toFile()
            try {
                val attempt = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)
                assertIs<RootMountResult.Busy>(attempt?.result)
                assertEquals(active, fixture.store.committed)
                assertTrue(fixture.store.activeWrites.isEmpty())
                assertTrue(fixture.shell.commands.none { "force-stop" in it })
                assertEquals(0, fixture.module.snapshotCalls)
                assertEquals(0, fixture.module.enableCalls)
                assertTrue(fixture.module.updatedStates.isEmpty())
            } finally {
                cache.deleteRecursively()
            }
        }
    }

    private suspend fun checkUnverifiedActiveRepair(
        moduleState: (RootCommittedState, RootArtifactState) -> RootCommittedState?
    ) {
        val stock = defaultState()
        val active = committed(stock).copy(patchedSha256 = testSha256("variant B"))
        val fixture = Fixture(stock.copy(baseSha256 = active.patchedSha256))
        val stale = fixture.artifact("older-saved.apk", 2, "variant A")
        fixture.store.committed = active
        fixture.module.committedState = moduleState(active, stale.second)
        // The next snapshot would succeed even though the module metadata could not be verified.
        fixture.module.snapshotHash = active.patchedSha256
        fixture.verifier.onRemove = { fixture.reader.state = stock }
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val restored = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)
            val result = restored?.result ?: fixture.coordinator.execute(
                fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, stale.first)
            )
            assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256, "unverified repair switched builds")
            assertIs<RootMountResult.Busy>(result)
            assertEquals(active, fixture.store.committed)
            assertEquals(0, fixture.module.stageCalls)
            assertEquals(0, fixture.module.snapshotCalls)
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertTrue(fixture.reader.inspectedPaths.isEmpty())

            fixture.module.committedState = active
            val retry = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)
            assertIs<RootMountResult.Success>(retry?.result)
            assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256)
            assertEquals(0, fixture.module.stageCalls)
            assertEquals(1, fixture.verifier.mountCalls)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `repair can rebuild a missing active module from the exact saved APK on stock`() = runBlocking {
        checkMissingActiveRepair(savedBuild = "variant B")
    }

    @Test
    fun `repair cannot rebuild a missing active module from a stale same version APK`() = runBlocking {
        checkMissingActiveRepair(savedBuild = "variant A")
    }

    @Test
    fun `an inconclusive target check cannot authorize a saved repair on stock`() = runBlocking {
        checkMissingActiveRepair(savedBuild = "variant B", targetUnknown = true)
    }

    @Test
    fun `repair from a saved row cannot switch builds after a transient module read failure`() = runBlocking {
        checkMissingActiveRepair("variant A", savedRow = true, snapshotIntact = true)
    }

    @Test
    fun `repair from a saved row can rebuild the exact active build on stock`() = runBlocking {
        checkMissingActiveRepair("variant B", savedRow = true)
    }

    @Test
    fun `repair stages the exact saved APK when only the module metadata is missing`() = runBlocking {
        checkMissingModuleMetadata(repair = true)
    }

    @Test
    fun `mount only stages the exact fallback when only the module metadata is missing`() = runBlocking {
        checkMissingModuleMetadata(repair = false)
    }

    @Test
    fun `failed staging cannot remount a snapshot without module metadata`() = runBlocking {
        checkMissingModuleMetadata(repair = true, failStage = true)
    }

    private suspend fun checkMissingModuleMetadata(repair: Boolean, failStage: Boolean = false) {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        fixture.module.snapshotHash = active.patchedSha256
        fixture.module.enableFailure = IllegalStateException("Missing state.env")
        val saved = fixture.artifact("saved.apk", 2, "previous-patched")
        val request = fixture.request(RootMountOperation.MOUNT_ONLY, saved.first, File(active.stockPath))
        var stagedId: String? = null
        fixture.module.onStage = { id, apk, hash ->
            stagedId = id
            assertEquals(saved.first, apk)
            assertEquals(active.patchedSha256, hash)
            if (failStage) error("Staging failed")
        }
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val result = if (repair) {
                fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache) {
                    request.copy(operation = RootMountOperation.SWITCH_PATCHED_BUILD)
                }?.result
            } else fixture.coordinator.execute(request)

            assertEquals(1, fixture.module.stageCalls, "Matching APK without state.env was not restaged")
            assertTrue(stagedId != null && stagedId != active.transactionId)
            assertEquals(1, fixture.module.snapshotCalls)
            assertEquals(0, fixture.module.enableCalls)
            assertTrue(fixture.installer.replaceCalls.isEmpty())
            assertFalse(fixture.store.activeExists(PACKAGE))
            if (failStage) {
                val failure = assertIs<RootMountResult.Failure>(result)
                assertEquals(RootMountPhase.STAGING_PATCHED_PAYLOAD, failure.phase)
                assertEquals("Staging failed", failure.message)
                assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
                assertEquals(0, fixture.verifier.mountCalls)
                assertTrue(fixture.module.disabled)
                assertEquals(null, fixture.store.committed)
                assertEquals(fixture.initial, fixture.reader.state)
            } else {
                assertIs<RootMountResult.Success>(result)
                val mounted = requireNotNull(fixture.store.committed)
                assertEquals(stagedId, mounted.transactionId)
                assertEquals(active.patchedSha256, mounted.patchedSha256)
                assertEquals(active.stockSha256, mounted.stockSha256)
                assertTrue(mounted.active)
                assertEquals(1, fixture.verifier.mountCalls)
                assertTrue(fixture.verifier.verifyCalls > 0)
            }
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `repair cannot roll back to missing metadata if snapshot preparation fails`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        fixture.module.snapshotHash = active.patchedSha256
        fixture.store.writeActiveFailureOnceWhen = { it.phase == RootMountPhase.SNAPSHOTTING }
        val saved = fixture.artifact("saved.apk", 2, "previous-patched")
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val attempt = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache) {
                fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, saved.first, File(active.stockPath))
            }
            val failure = assertIs<RootMountResult.Failure>(attempt?.result)
            assertEquals(0, fixture.module.enableCalls, "Rollback enabled an incomplete module")
            assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
            assertEquals(0, fixture.verifier.mountCalls)
            assertEquals(0, fixture.module.stageCalls)
            assertTrue(fixture.module.disabled)
            assertEquals(null, fixture.store.committed)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `a transiently unreadable module cannot be overwritten by saved repair`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        fixture.module.snapshotHash = active.patchedSha256
        fixture.lock.onAcquire = { fixture.module.committedState = active }
        val saved = fixture.artifact("saved.apk", 2, "previous-patched")
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val attempt = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache) {
                fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, saved.first, File(active.stockPath))
            }
            assertIs<RootMountResult.Busy>(attempt?.result)
            assertEquals(active, fixture.store.committed)
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertEquals(0, fixture.module.enableCalls)
            assertEquals(0, fixture.module.stageCalls)
            assertIs<RootMountResult.Success>(fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)?.result)
            assertEquals(1, fixture.module.enableCalls)
            assertEquals(0, fixture.module.stageCalls)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `mount only cannot enable an active snapshot without metadata or fallback`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        fixture.module.snapshotHash = active.patchedSha256

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertEquals(0, fixture.module.enableCalls, "Enabled an APK without metadata or a fallback")
        assertFalse(result is RootMountResult.Success)
        assertEquals(active, fixture.store.committed)
        assertTrue(fixture.store.activeWrites.isEmpty())
        assertTrue(fixture.shell.commands.none { "force-stop" in it })
    }

    @Test
    fun `mount only refuses conflicting active metadata despite an exact saved fallback`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        fixture.module.committedState = active.copy(stockPath = "/data/app/other/base.apk")
        fixture.module.snapshotHash = active.patchedSha256
        val saved = fixture.artifact("saved.apk", 2, "previous-patched")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY, saved.first, File(active.stockPath))
        )

        assertEquals(0, fixture.module.enableCalls, "Enabled conflicting module metadata")
        assertFalse(result is RootMountResult.Success)
        assertEquals(active, fixture.store.committed)
        assertEquals(0, fixture.module.stageCalls)
        assertTrue(fixture.store.activeWrites.isEmpty())
        assertTrue(fixture.shell.commands.none { "force-stop" in it })
    }

    @Test
    fun `repair rebuilds an exact saved patched version code override against committed stock`() = runBlocking {
        checkMissingActiveRepair("variant B", patchedCode = Int.MAX_VALUE.toLong())
    }

    @Test
    fun `repair rejects a stale saved patched version code override`() = runBlocking {
        checkMissingActiveRepair("variant A", patchedCode = Int.MAX_VALUE.toLong())
    }

    private suspend fun checkMissingActiveRepair(
        savedBuild: String,
        targetUnknown: Boolean = false,
        savedRow: Boolean = false,
        snapshotIntact: Boolean = false,
        patchedCode: Long = 2
    ) {
        val fixture = Fixture()
        val saved = fixture.artifact("saved.apk", 2, savedBuild)
        fixture.reader.artifacts[saved.first.path] = saved.second.copy(versionCode = patchedCode)
        val stock = fixture.artifact("installed-stock.apk", 2, "stock-2")
        val active = committed(fixture.initial).copy(patchedSha256 = testSha256("variant B"))
        fixture.store.committed = active
        if (snapshotIntact) fixture.module.snapshotHash = active.patchedSha256
        val operation = if (savedRow) RootMountOperation.SWITCH_PATCHED_BUILD else RootMountOperation.MOUNT_ONLY
        if (targetUnknown) fixture.verifier.clearFailure = java.util.concurrent.TimeoutException()
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            var requested = false
            val restored = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache) {
                requested = true
                fixture.request(operation, saved.first, stock.first)
                    .copy(expectedVersionName = "2", expectedVersionCode = patchedCode)
            }
            val result = requireNotNull(restored).result
            assertEquals(!targetUnknown, requested, "unexpected saved repair lookup")
            assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256, "missing module switched builds")
            if (saved.second.sha256 == active.patchedSha256 && !targetUnknown) {
                assertIs<RootMountResult.Success>(result, "exact saved repair failed: $result")
                assertEquals(active.versionCode, fixture.store.committed?.versionCode)
                assertEquals(1, fixture.module.stageCalls)
                assertEquals(1, fixture.verifier.mountCalls)
            } else {
                assertFalse(result is RootMountResult.Success)
                assertEquals(active, fixture.store.committed)
                assertEquals(0, fixture.module.stageCalls)
                assertEquals(0, fixture.module.snapshotCalls)
                assertTrue(fixture.store.activeWrites.isEmpty())
                assertTrue(fixture.shell.commands.none { "force-stop" in it })
            }
            assertTrue(fixture.installer.replaceCalls.isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `repair cannot switch builds if a bind reappears during the saved lookup`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        val stale = fixture.artifact("stale.apk", 2, "variant A")
        val stock = File(active.stockPath)
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val restored = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache) {
                // The boot service can change the exposed APK before Manager takes the root lock.
                fixture.reader.state = fixture.initial.copy(baseSha256 = active.patchedSha256)
                fixture.verifier.onRemove = { fixture.reader.state = fixture.initial }
                fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, stale.first, stock)
            }
            assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256, "late bind switched builds")
            assertTrue(restored != null && restored.result !is RootMountResult.Success)
            assertEquals(active, fixture.store.committed)
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertEquals(0, fixture.module.stageCalls)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `manual repair reactivates the matching disabled module on verified stock`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        fixture.module.committedState = active.copy(active = false, status = "STOCK")
        fixture.module.snapshotHash = active.patchedSha256
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val restored = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)
            assertIs<RootMountResult.Success>(restored?.result, "disabled module was not restored: $restored")
            assertEquals(active.patchedSha256, fixture.store.committed?.patchedSha256)
            assertEquals(true, fixture.store.committed?.active)
            assertEquals(1, fixture.module.snapshotCalls)
            assertEquals(1, fixture.module.enableCalls)
            assertEquals(1, fixture.verifier.mountCalls)
            assertTrue(fixture.verifier.verifyCalls > 0)
            assertEquals(0, fixture.module.stageCalls)
            assertTrue(fixture.reader.inspectedPaths.isEmpty())
            assertTrue(fixture.installer.replaceCalls.isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `disabled module repair still requires exact identity stock and clear targets`() = runBlocking {
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            for (problem in listOf("patch", "transaction", "path", "stock", "target", "read", "foreign")) {
                val fixture = Fixture()
                val active = committed(fixture.initial)
                val disabled = active.copy(active = false, status = "STOCK")
                fixture.store.committed = active
                fixture.module.snapshotHash = active.patchedSha256
                fixture.module.committedState = when (problem) {
                    "patch" -> disabled.copy(patchedSha256 = testSha256("other"))
                    "transaction" -> disabled.copy(transactionId = "other")
                    "path" -> disabled.copy(stockPath = "/data/app/other/base.apk")
                    else -> disabled
                }
                when (problem) {
                    "stock" -> fixture.reader.state = fixture.initial.copy(baseSha256 = testSha256("changed"))
                    "target" -> fixture.verifier.clearFailure = java.util.concurrent.TimeoutException()
                    "read" -> fixture.reader.readFailures = 1
                    "foreign" -> {
                        fixture.reader.state = fixture.initial.copy(baseSha256 = testSha256("foreign"))
                        fixture.verifier.conflictingTarget = active.stockPath
                    }
                }
                val result = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)?.result
                if (problem == "foreign") {
                    assertTrue("conflicting NoMount" in assertIs<RootMountResult.Failure>(result, "$result").message)
                } else {
                    assertIs<RootMountResult.Busy>(result, problem)
                }
                assertEquals(active, fixture.store.committed, problem)
                assertTrue(fixture.store.activeWrites.isEmpty(), problem)
                assertTrue(fixture.shell.commands.none { "force-stop" in it }, problem)
                assertEquals(0, fixture.module.enableCalls, problem)
                assertEquals(0, fixture.module.stageCalls, problem)
                assertEquals(0, fixture.verifier.mountCalls, problem)
            }
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `disabled module repair reports a foreign redirect before comparing stock hashes`() = runBlocking {
        checkStockRepairConflict(disabled = true)
    }

    @Test
    fun `missing module repair reports a foreign redirect before requesting a saved APK`() = runBlocking {
        checkStockRepairConflict(disabled = false)
    }

    private suspend fun checkStockRepairConflict(disabled: Boolean) {
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            for (moved in listOf(false, true)) {
                val fixture = Fixture()
                val active = committed(fixture.initial)
                fixture.store.committed = active
                if (disabled) fixture.module.committedState = active.copy(active = false, status = "STOCK")
                val target = if (moved) "/data/app/moved/base.apk" else active.stockPath
                fixture.reader.state = fixture.initial.copy(
                    basePath = target,
                    baseSha256 = if (moved) active.stockSha256 else testSha256("foreign")
                )
                val rule = active.copy(stockPath = target)
                val coordinator = fixture.withRedirect(rule, "/other.apk", failedListings = 1)
                suspend fun repair() = coordinator.restoreCommittedPayload(PACKAGE, 0, cache) {
                    error("A blocked repair must not request a saved APK")
                }?.result

                assertIs<RootMountResult.Busy>(repair())
                val retry = repair()
                val failure = assertIs<RootMountResult.Failure>(retry, "$retry")
                assertEquals(RootMountPhase.PREPARING, failure.phase)
                assertEquals(RootRecoveryState.NONE, failure.recoveryState)
                assertTrue("conflicting NoMount" in failure.message)
                assertTrue("Unmount it in the manager" in failure.message)
                assertTrue(target in failure.message)
                assertEquals(active, fixture.store.committed)
                assertEquals(0, fixture.lock.releaseCalls)
                assertTrue(fixture.store.activeWrites.isEmpty())
                assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it || "rule add" in it })
                assertEquals(0, fixture.module.snapshotCalls)
                assertEquals(0, fixture.module.enableCalls)
                assertEquals(0, fixture.module.stageCalls)
                assertTrue(fixture.installer.replaceCalls.isEmpty())
            }
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `an owned redirect is not exposed stock or a foreign conflict during repair`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val result = fixture.withRedirect(active).restoreCommittedPayload(PACKAGE, 0, cache) {
                error("A live redirect must block a saved rebuild")
            }
            assertIs<RootMountResult.Busy>(result?.result)
            assertEquals(active, fixture.store.committed)
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it || "rule add" in it })
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `stock repair preserves cancellation during redirect ownership checks`() = runBlocking {
        val fixture = Fixture()
        val active = committed(fixture.initial)
        fixture.store.committed = active
        fixture.module.committedState = active.copy(active = false, status = "STOCK")
        fixture.verifier.ownershipFailure = CancellationException("cancelled ownership check")
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            assertFailsWith<CancellationException> {
                fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)
            }
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertEquals(active, fixture.store.committed)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `archive repair can reuse installed splits only when the full stock set matches`() = runBlocking {
        val stock = splitState()
        val fixture = Fixture(initial = stock)
        fixture.store.committed = committed(stock).copy(active = false, status = "REPAIR_REQUIRED")
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)
            assertEquals(
                listOf(requireNotNull(stock.basePath)) + stock.splitPaths.sorted(),
                fixture.module.installedStockPathsForRestore
            )

            fixture.reader.state = stock.copy(splitSha256 = stock.splitSha256.mapValues { testSha256("changed") })
            fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)
            assertEquals(emptyList<String>(), fixture.module.installedStockPathsForRestore)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `same version split replacement cannot reuse the previous mount`() = runBlocking {
        val split = splitState()
        val fixture = Fixture(initial = split)
        val previous = committed(split).copy(active = false, status = "STOCK")
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.reader.state = split.copy(splitSha256 = split.splitSha256.mapValues { testSha256("changed") })
        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))
        assertFalse(result is RootMountResult.Success)
        assertEquals(0, fixture.verifier.mountCalls)
        assertTrue(fixture.installer.replaceCalls.isEmpty())
    }

    @Test
    fun `complete split input installs and records every installed split`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        val base = fixture.artifact("base-v3.apk", 3, "stock-3")
        val split = fixture.artifact("split-v3.apk", 3, "en-3")
        fixture.reader.artifacts[split.first.path] = split.second.copy(splitName = "config.en", topology = "SPLIT")
        val splitPath = "/data/app/$PACKAGE/split_config.en.apk"
        fixture.installer.onReplace = { _, _ ->
            fixture.reader.state = fixture.rawState(3, "stock-3").copy(
                splitPaths = listOf(splitPath), splitSha256 = mapOf(splitPath to split.second.sha256)
            )
        }
        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.REPLACE_STOCK_AND_MOUNT, patched.first)
                .copy(stockApks = listOf(split.first, base.first))
        )
        assertIs<RootMountResult.Success>(result)
        assertEquals(listOf(split.first, base.first), fixture.installer.lastInstalledFiles)
        assertEquals(mapOf("split_config.en.apk" to split.second.sha256), fixture.store.committed?.stockSplits)
    }

    @Test
    fun `split package mounts and remounts with its complete identity`() = runBlocking {
        val split = splitState()
        val fixture = Fixture(initial = split)
        val patched = fixture.artifact("patched.apk", 2, "patched")
        val stock = fixture.artifact("stock.apk", 2, "stock-2")
        assertIs<RootMountResult.Success>(fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched.first, stock.first)
        ))
        val mounted = requireNotNull(fixture.store.committed)
        assertEquals(split.verifiedSplits(), mounted.stockSplits)
        assertEquals("SPLIT", mounted.topology)
        fixture.module.committedState = mounted
        fixture.module.snapshotHash = mounted.patchedSha256
        assertIs<RootMountResult.Success>(fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY)))
        assertEquals(0, fixture.installer.replaceCalls.size)
    }

    @Test
    fun `split stock replacement failure restores every original APK`() = runBlocking {
        val split = splitState()
        val fixture = Fixture(initial = split)
        val stock = fixture.artifact("stock-v3.apk", 3, "stock-3")
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        fixture.installer.onReplace = { _, _ ->
            fixture.reader.state = fixture.rawState(3, "stock-3").copy(splitPaths = emptyList(), splitSha256 = emptyMap())
        }
        fixture.installer.onBackupRestore = { fixture.reader.state = split }
        fixture.verifier.verifyFailure = IllegalStateException("mount failed")
        val failure = assertIs<RootMountResult.Failure>(fixture.coordinator.execute(
            fixture.request(RootMountOperation.REPLACE_STOCK_AND_MOUNT, patched.first, stock.first)
        ))
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(listOf(split.baseSha256) + split.verifiedSplits().toSortedMap().values,
            fixture.installer.restoredBackups.map { it.sha256 })
        assertEquals(split, fixture.reader.state)
    }

    @Test
    fun `mounting is refused when the package is installed for another Android user`() = runBlocking {
        val fixture = Fixture()
        fixture.reader.installedUsers = setOf(0, 10)

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertTrue(failure.message.contains("also installed for 10"))
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(0, fixture.verifier.removeCalls)
        assertTrue(fixture.scheduler.scheduledUsers.isEmpty())
    }

    @Test
    fun `mount only retargets an unchanged stock APK after Android moves its path`() = runBlocking {
        val movedPath = "/data/app/new/$PACKAGE/base.apk"
        val fixture = Fixture(initial = defaultState().copy(basePath = movedPath))
        val previous = committed(defaultState()).copy(
            active = false,
            status = "STOCK"
        )
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(movedPath, fixture.module.updatedStates.single().stockPath)
        assertEquals(movedPath, fixture.store.committed?.stockPath)
        assertEquals(true, fixture.store.committed?.active)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(2, fixture.verifier.verifyCalls)
    }

    @Test
    fun `mount only retarget failure does not restore an older module snapshot`() = runBlocking {
        val movedPath = "/data/app/new/$PACKAGE/base.apk"
        val fixture = Fixture(initial = defaultState().copy(basePath = movedPath))
        val previous = committed(defaultState()).copy(
            active = false,
            status = "STOCK"
        )
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.verifyFailure = IllegalStateException("retargeted mount verification failed")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(0, fixture.module.restoreCalls)
        assertEquals(movedPath, fixture.module.updatedStates.last().stockPath)
        assertEquals(false, fixture.store.committed?.active)
    }

    @Test
    fun `mount only applies a changed NoMount preference without restaging the APK`() = runBlocking {
        val fixture = Fixture(preferNoMountSetting = { false })
        val previous = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = previous
        fixture.module.committedState = previous

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertIs<RootMountResult.Success>(result)
        val updated = fixture.module.updatedStates.single()
        assertEquals(false, updated.preferNoMount)
        assertEquals(updated.transactionId, fixture.store.committed?.transactionId)
        assertEquals(false, fixture.store.committed?.preferNoMount)
        assertEquals(0, fixture.module.stageCalls)
    }

    @Test
    fun `failed remount restores the previous NoMount preference in module state`() = runBlocking {
        val fixture = Fixture(preferNoMountSetting = { false })
        val previous = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = previous
        fixture.module.committedState = previous
        fixture.verifier.verifyFailure = IllegalStateException("mount verification failed")

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertEquals(RootRecoveryState.STOCK, assertIs<RootMountResult.Failure>(result).recoveryState)
        assertEquals(listOf(false, true), fixture.module.updatedStates.map { it.preferNoMount })
        assertEquals(previous.transactionId, fixture.module.updatedStates.last().transactionId)
        assertEquals(previous.preferNoMount, fixture.store.committed?.preferNoMount)
        assertEquals(0, fixture.module.restoreCalls)
    }

    @Test
    fun `stock fallback retries restoring the previous NoMount preference`() = runBlocking {
        val fixture = Fixture(preferNoMountSetting = { false })
        val previous = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = previous
        fixture.module.committedState = previous
        fixture.verifier.verifyFailure = IllegalStateException("mount verification failed")
        fixture.module.updateStateFailureOnceWhen = { it.preferNoMount }

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertTrue(fixture.store.diagnostics.any { it.contains("module state write failed") })
        assertEquals(listOf(false, true), fixture.module.updatedStates.map { it.preferNoMount })
        assertEquals(previous.preferNoMount, fixture.store.committed?.preferNoMount)
        assertEquals(0, fixture.module.restoreCalls)
    }

    @Test
    fun `repair retry restores the previous NoMount preference after stock verification failed`() = runBlocking {
        val fixture = Fixture(preferNoMountSetting = { false })
        val previous = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = previous
        fixture.module.committedState = previous
        fixture.verifier.verifyFailure = IllegalStateException("mount verification failed")
        fixture.verifier.onRemove = {
            if (fixture.verifier.removeCalls == 2) {
                fixture.reader.state = fixture.initial.copy(baseSha256 = testSha256("unexpected-stock"))
            }
        }

        val failed = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertEquals(RootRecoveryState.NONE, assertIs<RootMountResult.Failure>(failed).recoveryState)
        assertEquals("REPAIR_REQUIRED", fixture.store.active?.status)
        assertEquals(listOf(false), fixture.module.updatedStates.map { it.preferNoMount })

        fixture.reader.state = fixture.initial
        val recovered = fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertIs<RootMountResult.RecoveredToStock>(recovered)
        assertEquals(listOf(false, true), fixture.module.updatedStates.map { it.preferNoMount })
        assertEquals(previous.preferNoMount, fixture.store.committed?.preferNoMount)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `mount only reuses a verified module before inspecting recovery payloads`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        val ambiguousPayload = fixture.artifact("saved-or-stock.apk", 2, "ambiguous")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.MOUNT_ONLY,
                patched = ambiguousPayload.first,
                stock = ambiguousPayload.first
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `mount only avoids full APK snapshots when the saved module is already verified`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        fixture.store.committed = previous
        fixture.module.committedState = previous

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.module.snapshotCalls)
        assertEquals(0, fixture.module.stockSnapshotCalls)
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(0, fixture.module.ensureSpaceCalls)
    }

    @Test
    fun `a matching snapshot cannot authorize a different module transaction`() = runBlocking {
        for (active in listOf(false, true)) {
            val fixture = Fixture()
            val state = committed(fixture.initial).copy(active = active, status = if (active) "MOUNTED" else "STOCK")
            val other = state.copy(transactionId = "other")
            fixture.store.committed = state
            fixture.module.committedState = other
            fixture.module.snapshotHash = state.patchedSha256
            val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

            assertIs<RootMountResult.Busy>(result)
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertEquals(0, fixture.module.enableCalls)
            assertEquals(0, fixture.module.restoreCalls)
            assertEquals(state, fixture.store.committed)
            assertEquals(other, fixture.module.committedState)
            assertTrue(fixture.module.updatedStates.isEmpty())
        }
    }

    @Test
    fun `mount only does not reuse a module with a different stock target`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        fixture.store.committed = previous
        fixture.module.committedState = previous.copy(
            stockPath = "/data/app/other/base.apk"
        )
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.snapshotCalls)
    }

    @Test
    fun `mount only does not reuse an unexpectedly active module`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        fixture.store.committed = previous
        fixture.module.committedState = previous.copy(
            active = true,
            status = "MOUNTED"
        )
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.snapshotCalls)
    }

    @Test
    fun `mount only refuses committed state that still requires repair`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial).copy(
            active = false,
            status = "REPAIR_REQUIRED"
        )
        fixture.store.committed = previous
        fixture.module.committedState = previous.copy(status = "STOCK")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootMountPhase.PREPARING, failure.phase)
        assertEquals(RootRecoveryState.NONE, failure.recoveryState)
        assertTrue(failure.message.contains("repair", ignoreCase = true))
        assertEquals(0, fixture.module.enableCalls)
        assertEquals(0, fixture.verifier.verifyCalls)
        assertTrue(fixture.scheduler.scheduledUsers.isEmpty())
    }

    @Test
    fun `reused inactive module is not restored from a nonexistent snapshot after mount failure`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        fixture.store.committed = previous
        fixture.module.committedState = previous
        fixture.verifier.verifyFailure = IllegalStateException("Mount verification failed")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootMountPhase.VERIFYING, failure.phase)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(0, fixture.module.snapshotCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertTrue(fixture.module.disabled)
        assertEquals(false, fixture.store.committed?.active)
        assertEquals("STOCK", fixture.store.committed?.status)
    }

    @Test
    fun `stock rollback verifies a surviving target process sees the stock apk`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        fixture.store.committed = previous
        fixture.module.committedState = previous
        fixture.reader.stops = false
        fixture.reader.running = listOf(2468)
        fixture.verifier.verifyFailure = IllegalStateException("Mount verification failed")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(2, fixture.verifier.stockProcessVerifyCalls)
        assertEquals(listOf(listOf(2468), listOf(2468)), fixture.verifier.verifiedStockProcessPids)
        assertEquals(false, fixture.store.committed?.active)
        assertEquals("STOCK", fixture.store.committed?.status)
    }

    @Test
    fun `mount only rejects an ambiguous recovery payload when the module is missing`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        fixture.module.snapshotHash = null
        val ambiguousPayload = fixture.artifact("saved-or-stock.apk", 2, "ambiguous")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.MOUNT_ONLY,
                patched = ambiguousPayload.first,
                stock = ambiguousPayload.first
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertTrue(failure.message.contains("separate verified APKs"))
        assertEquals(0, fixture.module.stageCalls)
    }

    @Test
    fun `mount only rebuilds a missing module from the saved payload`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        fixture.module.snapshotHash = null
        val patched = fixture.artifact("saved-patched.apk", 2, "saved-patched")
        val stock = fixture.artifact("installed-stock.apk", 2, "stock-2")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.MOUNT_ONLY,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.stageCalls)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
        assertEquals(true, fixture.store.committed?.active)
        assertEquals("MOUNTED", fixture.store.committed?.status)
    }

    @Test
    fun `fresh root install can replace an inactive module with a missing backup`() = runBlocking {
        for (stockInstalled in listOf(true, false)) {
            val fixture = Fixture()
            fixture.store.committed = committed(fixture.initial).copy(active = false, status = "STOCK")
            fixture.module.snapshotHash = null
            if (!stockInstalled) {
                fixture.reader.state = fixture.initial.copy(
                    installed = false, basePath = null, baseSha256 = null
                )
            }
            val (patched, artifact) = fixture.artifact("fresh-patched.apk", 3, "patched-3")
            val (stock, _) = fixture.artifact("fresh-stock.apk", 3, "stock-3")
            fixture.installer.onReplace = { _, _ -> fixture.reader.state = fixture.rawState(3, "stock-3") }

            val result = fixture.coordinator.execute(
                fixture.request(RootMountOperation.REPLACE_STOCK_AND_MOUNT, patched, stock)
            )

            assertIs<RootMountResult.Success>(result)
            assertEquals(artifact.sha256, fixture.store.committed?.patchedSha256)
            assertEquals("MOUNTED", fixture.store.committed?.status)
        }
    }

    @Test
    fun `mount only recovers verified module state when transaction state is missing`() = runBlocking {
        val fixture = Fixture()
        fixture.module.committedState = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        fixture.module.snapshotHash = fixture.module.committedState?.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(true, fixture.store.committed?.active)
        assertEquals("MOUNTED", fixture.store.committed?.status)
    }

    @Test
    fun `active transaction does not promote unfinished module state to committed`() = runBlocking {
        val fixture = Fixture()
        fixture.module.committedState = committed(fixture.initial).copy(
            transactionId = "unfinished-module-state"
        )
        fixture.store.active = journal(
            RootMountPhase.STAGING_PATCHED_PAYLOAD,
            fixture.initial
        ).copy(
            stockMutationStarted = false,
            registrationGap = false,
            moduleMutationStarted = true,
            moduleRestoreRequired = true,
            mountMutationStarted = false
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(0, fixture.module.readCommittedStateCalls)
        assertEquals(null, fixture.store.committed)
    }

    @Test
    fun `mount only rebuilds when committed state is missing`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("saved-patched.apk", 2, "saved-patched")
        val stock = fixture.artifact("installed-stock.apk", 2, "stock-2")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.MOUNT_ONLY,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.stageCalls)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `mount only rebuilds after corrupt committed state recovers to stock`() = runBlocking {
        val fixture = Fixture()
        fixture.store.corruptCommitted = true
        val patched = fixture.artifact("saved-patched.apk", 2, "saved-patched")
        val stock = fixture.artifact("installed-stock.apk", 2, "stock-2")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.MOUNT_ONLY,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.stageCalls)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
        assertTrue(fixture.module.disabled)
    }

    @Test
    fun `stock replacement after corrupt cleanup installs and verifies before reporting success`() = runBlocking {
        val fixture = Fixture(RootPackageState(packageName = PACKAGE, userId = 0, installed = false))
        fixture.store.corruptCommitted = true
        val stock = fixture.artifact("stock.apk", 2, "stock-2")
        val patched = fixture.artifact("patched.apk", 2, "patched-2")
        fixture.installer.onReplace = { _, _ -> fixture.reader.state = defaultState() }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.REPLACE_STOCK_AND_MOUNT, patched.first, stock.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(listOf(stock.first), fixture.installer.lastInstalledFiles)
        assertEquals(1, fixture.installer.replaceCalls.size)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(2, fixture.verifier.verifyCalls)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
        assertEquals(true, fixture.store.committed?.active)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `cleanup alone cannot satisfy a mount request with missing inputs`() = runBlocking {
        for (operation in listOf(
            RootMountOperation.MOUNT_ONLY,
            RootMountOperation.SWITCH_PATCHED_BUILD,
            RootMountOperation.REPLACE_STOCK_AND_MOUNT
        )) {
            val fixture = Fixture(RootPackageState(packageName = PACKAGE, userId = 0, installed = false))
            fixture.store.corruptCommitted = true

            val result = fixture.coordinator.execute(fixture.request(operation))

            val failure = assertIs<RootMountResult.Failure>(result, operation.name)
            assertEquals(RootMountPhase.PREPARING, failure.phase)
            assertTrue(failure.describeOutcome().contains("left the app uninstalled"))
            assertFalse(fixture.store.committedExists(PACKAGE))
            assertTrue(fixture.installer.replaceCalls.isEmpty())
            assertEquals(0, fixture.verifier.mountCalls)
        }
    }

    @Test
    fun `recovery alone still succeeds after cleaning an uninstalled package`() = runBlocking {
        val fixture = Fixture(RootPackageState(packageName = PACKAGE, userId = 0, installed = false))
        fixture.store.corruptCommitted = true

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertIs<RootMountResult.Success>(result)
        assertFalse(fixture.store.committedExists(PACKAGE))
        assertEquals(0, fixture.verifier.mountCalls)
    }

    @Test
    fun `corrupt committed recovery verifies stock in a restarted target process`() = runBlocking {
        val fixture = Fixture()
        fixture.store.corruptCommitted = true
        fixture.reader.stopResults.addAll(listOf(true, false))
        fixture.reader.runningResults.addAll(
            listOf(listOf(9753), listOf(9753), listOf(9753))
        )

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(2, fixture.verifier.stockProcessVerifyCalls)
        assertEquals(
            listOf(listOf(9753), listOf(9753)),
            fixture.verifier.verifiedStockProcessPids
        )
        assertFalse(fixture.store.committedExists(PACKAGE))
    }

    @Test
    fun `caller cancellation cannot interrupt corrupt committed recovery`() = runBlocking {
        val fixture = Fixture()
        fixture.store.corruptCommitted = true
        lateinit var executionJob: Job
        fixture.verifier.onRemove = {
            executionJob.cancel(CancellationException("caller cancelled corrupt committed recovery"))
            yield()
        }

        val execution = async {
            executionJob = requireNotNull(coroutineContext[Job])
            fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))
        }

        assertFailsWith<CancellationException> { execution.await() }
        assertTrue(fixture.verifier.removeCalls > 0)
        assertTrue(fixture.module.disabled)
        assertFalse(fixture.store.committedExists(PACKAGE))
    }

    @Test
    fun `rebuild preparation failure reports corrupt committed stock recovery`() = runBlocking {
        val fixture = Fixture()
        fixture.store.corruptCommitted = true
        fixture.module.spaceFailure = IllegalStateException("Insufficient rollback space")
        val patched = fixture.artifact("saved-patched.apk", 2, "saved-patched")
        val stock = fixture.artifact("installed-stock.apk", 2, "stock-2")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.MOUNT_ONLY,
                patched = patched.first,
                stock = stock.first
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootMountPhase.PREPARING, failure.phase)
        assertEquals(RootRecoveryState.NONE, failure.recoveryState)
        assertEquals("The stock app was restored and left unmounted.", failure.describeOutcome())
        assertTrue(fixture.module.disabled)
    }

    @Test
    fun `rebuild preparation failure reports corrupt committed uninstalled recovery`() = runBlocking {
        val fixture = Fixture(
            initial = defaultState().copy(
                installed = false,
                basePath = null,
                baseSha256 = null
            )
        )
        fixture.store.corruptCommitted = true
        fixture.module.spaceFailure = IllegalStateException("Insufficient rollback space")
        val patched = fixture.artifact("saved-patched.apk", 2, "saved-patched")
        val stock = fixture.artifact("installed-stock.apk", 2, "stock-2")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.MOUNT_ONLY,
                patched = patched.first,
                stock = stock.first
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootMountPhase.PREPARING, failure.phase)
        assertEquals(RootRecoveryState.NONE, failure.recoveryState)
        assertEquals(
            "Automatic recovery removed stale root mount state and left the app uninstalled.",
            failure.describeOutcome()
        )
        assertTrue(fixture.module.disabled)
    }

    @Test
    fun `bundle switch never calls PackageInstaller`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(emptyList(), fixture.installer.replaceCalls)
        assertEquals(0, fixture.installer.uninstallCalls)
        assertEquals(1, fixture.module.stageCalls)
        assertEquals(0, fixture.module.stockSnapshotCalls)
        assertEquals(listOf(true), fixture.verifier.lazyRecoveryCalls)
        assertEquals(listOf(0), fixture.scheduler.scheduledUsers)
    }

    @Test
    fun `successful bundle switch cleans the transient module snapshot after commit`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        var cleanupSawDurableCompletionMarker = false
        fixture.module.onCleanupCommittedSnapshot = {
            cleanupSawDurableCompletionMarker =
                fixture.store.active?.phase == RootMountPhase.COMPLETED &&
                    fixture.store.committed?.status == "MOUNTED"
        }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.cleanupCommittedSnapshotCalls)
        assertTrue(cleanupSawDurableCompletionMarker)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals("MOUNTED", fixture.store.committed?.status)
    }

    @Test
    fun `snapshot cleanup failure does not roll back a committed bundle switch`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.module.cleanupCommittedSnapshotFailure = IllegalStateException("cleanup failed")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.cleanupCommittedSnapshotCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertTrue(fixture.store.diagnostics.any { it.contains("transient module snapshot cleanup failed") })

        fixture.module.cleanupCommittedSnapshotFailure = null
        val recovered = fixture.coordinator.recoverIncompleteTransactions(0)

        assertIs<RootMountResult.Success>(recovered[PACKAGE])
        assertEquals(2, fixture.module.cleanupCommittedSnapshotCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals("MOUNTED", fixture.store.committed?.status)
    }

    @Test
    fun `bundle switch succeeds when target app immediately restarts`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.reader.stopResults.addAll(listOf(false, false, false))
        fixture.reader.running = listOf(2468)

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(2, fixture.verifier.processVerifyCalls)
        assertEquals(listOf(listOf(2468), listOf(2468)), fixture.verifier.verifiedProcessPids)
        assertEquals(listOf(false), fixture.module.verifiedRedirects)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertTrue(fixture.store.diagnostics.any { it.contains("restart-tolerant mounting") })
        assertTrue(fixture.store.diagnostics.any { it.contains("running process namespaces") })
    }

    @Test
    fun `bundle switch verifies the replacement pid when target process changes during verification`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.reader.stopResults.addAll(listOf(false, false, false))
        fixture.reader.runningResults.addAll(
            listOf(listOf(1001), listOf(1002), listOf(1002), listOf(1002))
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(3, fixture.verifier.processVerifyCalls)
        assertEquals(
            listOf(listOf(1001), listOf(1002), listOf(1002)),
            fixture.verifier.verifiedProcessPids
        )
        assertEquals("MOUNTED", fixture.store.committed?.status)
    }

    @Test
    fun `bundle switch rechecks the pid set after the second namespace probe`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.reader.stopResults.addAll(listOf(false, false, false))
        fixture.reader.running = listOf(1002)
        fixture.reader.runningResults.addAll(
            listOf(
                listOf(1001),
                listOf(1001),
                listOf(1002),
                listOf(1002),
                listOf(1002)
            )
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(4, fixture.verifier.processVerifyCalls)
        assertEquals(
            listOf(listOf(1001), listOf(1001), listOf(1002), listOf(1002)),
            fixture.verifier.verifiedProcessPids
        )
        assertEquals("MOUNTED", fixture.store.committed?.status)
    }

    @Test
    fun `bundle switch rolls back when restarted target process cannot see patched mount`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.reader.stopResults.addAll(listOf(false, false, false))
        fixture.reader.running = listOf(1357)
        fixture.verifier.processVerifyFailure = IllegalStateException("target process kept stale mount")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.PREVIOUS_MOUNT, failure.recoveryState)
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertEquals(1, fixture.module.restoreCalls)
    }

    @Test
    fun `failed module mutation journal write does not restore an untouched module`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.store.writeActiveFailureOnceWhen = { journal ->
            journal.phase == RootMountPhase.STAGING_PATCHED_PAYLOAD &&
                journal.moduleMutationStarted == true &&
                journal.moduleRestoreRequired == true
        }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.PREVIOUS_MOUNT, failure.recoveryState)
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(true, fixture.store.committed?.active)
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `bundle switch retargets an unchanged stock apk after Android moves its data path`() = runBlocking {
        val oldStock = defaultState()
        val relocatedStock = oldStock.copy(basePath = "/data/app/relocated/$PACKAGE/base.apk")
        val fixture = Fixture(relocatedStock)
        val previous = committed(oldStock)
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(relocatedStock.basePath, fixture.store.committed?.stockPath)
        assertEquals(relocatedStock.baseSha256, fixture.store.committed?.stockSha256)
        assertEquals(emptyList(), fixture.installer.replaceCalls)
    }

    @Test
    fun `unmount returns busy without rollback when target restarts before any mutation`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.reader.stops = false

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT)
        )

        val busy = assertIs<RootMountResult.Busy>(result)
        assertEquals(RootMountPhase.STOPPING_APP, busy.phase)
        assertEquals(0, fixture.verifier.removeCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(true, fixture.store.committed?.active)
        assertTrue(fixture.store.diagnostics.any { it.contains("before changing mounts") })
    }

    @Test
    fun `initial force stop shell failure leaves the existing mount untouched`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.shell.failOnceOn = "am force-stop"

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootMountPhase.STOPPING_APP, failure.phase)
        assertEquals(RootRecoveryState.NONE, failure.recoveryState)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(true, fixture.store.committed?.active)
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `bundle switch accepts a patched version code override with exact stock proof`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v2.apk", 2, "stock-2")
        val patched = fixture.artifact(
            "patched-max-version.apk",
            Int.MAX_VALUE.toLong(),
            "patched-max-version"
        )
        fixture.reader.artifacts[patched.first.path] = patched.second.copy(versionName = "2")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.SWITCH_PATCHED_BUILD,
                patched = patched.first,
                stock = stock.first
            ).copy(
                expectedVersionName = "2",
                expectedVersionCode = Int.MAX_VALUE.toLong(),
                expectedStockVersionCode = 2
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(emptyList(), fixture.installer.replaceCalls)
        assertEquals(2, fixture.store.committed?.versionCode)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `bundle switch keeps committed stock identity while the registered base is mounted`() = runBlocking {
        val stockState = defaultState()
        val mountedState = stockState.copy(baseSha256 = testSha256("previous-patched"))
        val fixture = Fixture(mountedState)
        val previous = committed(stockState)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.onRemove = { fixture.reader.state = stockState }
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val registeredStock = File(requireNotNull(fixture.initial.basePath))

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.SWITCH_PATCHED_BUILD,
                patched = patched.first,
                stock = registeredStock
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(stockState.baseSha256, fixture.store.committed?.stockSha256)
        assertEquals(listOf(patched.first.absolutePath), fixture.reader.inspectedPaths)
    }

    @Test
    fun `mount only rebuild uses committed stock identity behind the mounted base`() = runBlocking {
        val stockState = defaultState()
        val previous = committed(stockState)
        val fixture = Fixture(stockState.copy(baseSha256 = previous.patchedSha256))
        fixture.store.committed = previous
        // The module needs rebuilding, but the old bind is still visible at sourceDir.
        fixture.module.snapshotHash = null
        fixture.verifier.onRemove = { fixture.reader.state = stockState }
        val patched = fixture.artifact("saved-patched.apk", 2, "saved-patched")
        val registeredStock = File(requireNotNull(stockState.basePath))

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.MOUNT_ONLY,
                patched = patched.first,
                stock = registeredStock
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.stageCalls)
        assertEquals(stockState.baseSha256, fixture.store.committed?.stockSha256)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
        assertEquals(listOf(patched.first.absolutePath), fixture.reader.inspectedPaths)
    }

    @Test
    fun `progress observer failures cannot alter a verified transaction`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val stock = fixture.artifact("stock-v2.apk", 2, "stock-2")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.SWITCH_PATCHED_BUILD,
                patched = patched.first,
                stock = stock.first
            )
        ) { throw IllegalStateException("detached UI observer") }

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.stageCalls)
    }

    @Test
    fun `rollback progress cancellation cannot interrupt mandatory recovery`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.transientVerifyFailures = 1
        var rollbackProgressCalls = 0

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        ) { phase ->
            if (phase == RootMountPhase.ROLLING_BACK) {
                rollbackProgressCalls++
                throw CancellationException("detached UI cancelled rollback progress")
            }
        }

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.PREVIOUS_MOUNT, failure.recoveryState)
        assertEquals(1, rollbackProgressCalls)
        assertEquals(1, fixture.module.restoreCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `failure rollback completes when caller is cancelled during recovery`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.transientVerifyFailures = 1
        fixture.verifier.onRemove = {
            if (fixture.verifier.removeCalls >= 2) yield()
        }

        val execution = async {
            val executionJob = requireNotNull(coroutineContext[Job])
            fixture.coordinator.execute(
                fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
            ) { phase ->
                if (phase == RootMountPhase.ROLLING_BACK) {
                    executionJob.cancel(CancellationException("caller cancelled during rollback"))
                }
            }
        }

        assertFailsWith<CancellationException> { execution.await() }
        assertEquals(1, fixture.module.restoreCalls)
        assertTrue(fixture.verifier.removeCalls >= 2)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `cancellation from completed progress does not roll back a committed mount`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256

        assertFailsWith<CancellationException> {
            fixture.coordinator.execute(
                fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
            ) { phase ->
                if (phase == RootMountPhase.COMPLETED) {
                    throw CancellationException("cancelled after commit")
                }
            }
        }

        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
        assertEquals(0, fixture.module.restoreCalls)
        assertEquals(1, fixture.verifier.removeCalls)
    }

    @Test
    fun `cancellation before mutation clears the journal and releases the package lock`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val stock = fixture.artifact("stock-v2.apk", 2, "stock-2")
        fixture.shell.cancelOnceOn = "am force-stop"
        val phases = mutableListOf<RootMountPhase>()

        assertFailsWith<CancellationException> {
            fixture.coordinator.execute(
                fixture.request(
                    RootMountOperation.SWITCH_PATCHED_BUILD,
                    patched = patched.first,
                    stock = stock.first
                ),
                phases::add
            )
        }

        assertFalse(RootMountPhase.ROLLING_BACK in phases)
        assertEquals(1, fixture.lock.releaseCalls)
        assertEquals(null, fixture.store.active)
        assertFalse(fixture.module.disabled)
        assertEquals(0, fixture.verifier.removeCalls)
    }

    @Test
    fun `cancellation after stock commit restores the saved stock snapshot`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v3.apk", 3, "stock-3")
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        fixture.installer.onReplaceAttempt = { _, _ ->
            fixture.reader.state = fixture.rawState(3, "stock-3")
            throw CancellationException("cancelled after PackageInstaller commit")
        }
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        assertFailsWith<CancellationException> {
            fixture.coordinator.execute(
                fixture.request(
                    RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                    patched = patched.first,
                    stock = stock.first
                )
            ) { phase ->
                if (phase == RootMountPhase.ROLLING_BACK) {
                    throw CancellationException("detached UI cancelled rollback progress")
                }
            }
        }

        assertEquals(1, fixture.installer.backupRestoreCalls)
        assertEquals(fixture.initial, fixture.reader.state)
        assertEquals(null, fixture.store.active)
    }

    @Test
    fun `cancellation reports a failed rollback instead of hiding it`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v3.apk", 3, "stock-3")
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        fixture.installer.onReplaceAttempt = { _, _ ->
            fixture.reader.state = fixture.rawState(3, "stock-3")
            throw CancellationException("cancelled after PackageInstaller commit")
        }
        fixture.installer.backupRestoreResult = Result.failure(
            IllegalStateException("saved stock could not be restored")
        )

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.Failure>(result)
        assertTrue(result.message.contains("automatic recovery failed"))
    }

    @Test
    fun `cancellation during rollback is recovered and still reaches the caller`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.DowngradeRejected(IllegalStateException("downgrade rejected"))
        )
        var cancelRollback = true
        fixture.verifier.onRemove = {
            if (cancelRollback) {
                cancelRollback = false
                throw CancellationException("cancelled during rollback")
            }
        }

        assertFailsWith<CancellationException> {
            fixture.coordinator.execute(
                fixture.request(
                    RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                    patched = patched.first,
                    stock = stock.first
                )
            )
        }

        assertEquals(2, fixture.verifier.removeCalls)
        assertEquals(null, fixture.store.active)
        assertTrue(fixture.module.disabled)
        assertEquals(1, fixture.lock.releaseCalls)
    }

    @Test
    fun `same-version stock mismatch fails closed without PackageInstaller`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("rebuilt-stock-v2.apk", 2, "different-stock-2")
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.SWITCH_PATCHED_BUILD,
                patched = patched.first,
                stock = stock.first
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertTrue(failure.message.contains("Same-version stock input"))
        assertEquals(emptyList(), fixture.installer.replaceCalls)
        assertEquals(0, fixture.module.stageCalls)
    }

    @Test
    fun `bundle switch refuses to mount without exact stock proof`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Failure>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(emptyList(), fixture.scheduler.scheduledUsers)
    }

    @Test
    fun `bundle switch rejects a patched payload from another version`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Failure>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.stageCalls)
    }

    @Test
    fun `verified legacy module migrates into committed transaction state`() = runBlocking {
        val raw = defaultState()
        val fixture = Fixture(initial = raw.copy(baseSha256 = testSha256("legacy-patched")))
        val patched = fixture.artifact("legacy-patched-v2.apk", 2, "legacy-patched")
        fixture.module.legacyPayload = RootBackupArtifact(
            RootPaths.moduleApk(PACKAGE),
            testSha256("legacy-patched")
        )
        fixture.module.snapshotHash = testSha256("legacy-patched")
        fixture.verifier.onRemove = { fixture.reader.state = raw }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.stageCalls)
        assertEquals(testSha256("stock-2"), fixture.store.committed?.stockSha256)
        assertEquals(testSha256("legacy-patched"), fixture.store.committed?.patchedSha256)
        assertEquals(emptyList(), fixture.installer.replaceCalls)
        assertEquals(fixture.module.legacyPayload, fixture.module.preferredSnapshotPayload)
    }

    @Test
    fun `verified legacy mount can switch to a different patched build`() = runBlocking {
        val raw = defaultState()
        val fixture = Fixture(initial = raw.copy(baseSha256 = testSha256("legacy-patched")))
        val patched = fixture.artifact("new-patched-v2.apk", 2, "new-patched")
        fixture.module.legacyPayload = RootBackupArtifact(
            RootPaths.moduleApk(PACKAGE),
            testSha256("legacy-patched")
        )
        fixture.module.snapshotHash = testSha256("legacy-patched")
        fixture.verifier.onRemove = { fixture.reader.state = raw }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(testSha256("stock-2"), fixture.store.committed?.stockSha256)
        assertEquals(testSha256("new-patched"), fixture.store.committed?.patchedSha256)
        assertEquals(fixture.module.legacyPayload, fixture.module.preferredSnapshotPayload)
        assertEquals(emptyList(), fixture.installer.replaceCalls)
    }

    @Test
    fun `unmounting a verified legacy mount commits a disabled module that can remount`() = runBlocking {
        val raw = defaultState()
        val legacyHash = testSha256("legacy-patched")
        val fixture = Fixture(initial = raw.copy(baseSha256 = legacyHash))
        fixture.module.legacyPayload = RootBackupArtifact(
            RootPaths.moduleApk(PACKAGE),
            legacyHash
        )
        fixture.module.snapshotHash = legacyHash
        fixture.verifier.mounts += MountInfoEntry(
            mountId = 1,
            parentId = 0,
            root = "/",
            mountPoint = requireNotNull(fixture.initial.basePath),
            options = setOf("rw"),
            fileSystem = "ext4",
            source = RootPaths.moduleApk(PACKAGE),
            superOptions = setOf("rw")
        )
        fixture.verifier.onRemove = { fixture.reader.state = raw }

        val unmount = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT)
        )

        assertIs<RootMountResult.Success>(unmount)
        assertEquals(1, fixture.module.stageCalls)
        assertTrue(fixture.module.disabled)
        assertEquals(false, fixture.store.committed?.active)
        assertEquals("STOCK", fixture.store.committed?.status)
        assertEquals(legacyHash, fixture.store.committed?.patchedSha256)
        assertEquals(testSha256("stock-2"), fixture.store.committed?.stockSha256)

        val remount = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        assertIs<RootMountResult.Success>(remount)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(true, fixture.store.committed?.active)
        assertEquals("MOUNTED", fixture.store.committed?.status)
    }

    @Test
    fun `unmount accepts structurally valid split stock without committed state`() = runBlocking {
        val split = splitState()
        val fixture = Fixture(initial = split)

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.UNMOUNT))

        assertIs<RootMountResult.Success>(result)
        assertEquals(null, fixture.store.active)
        assertEquals(null, fixture.store.committed)
        assertTrue(fixture.module.disabled)
    }

    @Test
    fun `stale legacy module cannot authorize a bundle switch`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("new-patched-v2.apk", 2, "new-patched")
        fixture.module.legacyPayload = RootBackupArtifact(
            RootPaths.moduleApk(PACKAGE),
            testSha256("legacy-patched")
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Failure>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(emptyList(), fixture.scheduler.scheduledUsers)
    }

    @Test
    fun `bundle switch rejects stock that differs from committed hash`() = runBlocking {
        val fixture = Fixture(initial = defaultState().copy(baseSha256 = testSha256("rebuilt-stock-2")))
        val previous = committed(defaultState())
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(emptyList(), fixture.installer.replaceCalls)
    }

    @Test
    fun `unmount reports success only after exact raw stock is proven`() = runBlocking {
        val raw = defaultState()
        val fixture = Fixture(initial = raw.copy(baseSha256 = testSha256("previous-patched")))
        fixture.store.committed = committed(raw)
        fixture.verifier.onRemove = { fixture.reader.state = raw }

        assertIs<RootMountResult.Success>(
            fixture.coordinator.execute(fixture.request(RootMountOperation.UNMOUNT))
        )
        assertEquals("STOCK", fixture.store.committed?.status)
        assertEquals(listOf(PACKAGE), fixture.scheduler.stoppedPackages)
        assertEquals(listOf(true), fixture.verifier.lazyRecoveryCalls)

        val mismatch = Fixture(initial = raw.copy(baseSha256 = testSha256("previous-patched")))
        mismatch.store.committed = committed(raw)
        mismatch.verifier.onRemove = {
            mismatch.reader.state = raw.copy(baseSha256 = testSha256("untrusted-stock"))
        }

        assertIs<RootMountResult.Failure>(
            mismatch.coordinator.execute(mismatch.request(RootMountOperation.UNMOUNT))
        )
        assertTrue(mismatch.scheduler.stoppedPackages.isEmpty())
    }

    @Test
    fun `unmount snapshot cleanup failure remains discoverable for startup retry`() = runBlocking {
        val raw = defaultState()
        val fixture = Fixture(initial = raw.copy(baseSha256 = testSha256("previous-patched")))
        fixture.store.committed = committed(raw)
        fixture.verifier.onRemove = { fixture.reader.state = raw }
        fixture.module.cleanupCommittedSnapshotFailure = IllegalStateException("cleanup failed")

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.UNMOUNT))

        assertIs<RootMountResult.Success>(result)
        assertEquals(false, fixture.store.committed?.active)
        assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)

        fixture.module.cleanupCommittedSnapshotFailure = null
        val recovered = fixture.coordinator.recoverIncompleteTransactions(0)

        assertIs<RootMountResult.Success>(recovered[PACKAGE])
        assertEquals(2, fixture.module.cleanupCommittedSnapshotCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(false, fixture.store.committed?.active)
    }

    @Test
    fun `workers clean a completed unmount without stopping the relaunched stock app`() = runBlocking {
        for (target in listOf(null, PACKAGE)) {
            val stock = defaultState()
            val fixture = Fixture(initial = stock.copy(baseSha256 = testSha256("previous-patched")))
            fixture.store.committed = committed(stock)
            fixture.verifier.onRemove = { fixture.reader.state = stock }
            fixture.store.clearActiveFailure = IllegalStateException("journal busy")
            assertIs<RootMountResult.Success>(fixture.coordinator.execute(fixture.request(RootMountOperation.UNMOUNT)))
            val inactive = fixture.store.committed
            assertEquals(false, inactive?.active)
            assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)

            fixture.reader.running = listOf(2468)
            fixture.scheduler.tracked += PACKAGE
            fixture.shell.commands.clear()
            val writes = fixture.store.activeWrites.size
            fixture.store.clearActiveFailure = null
            fixture.coordinator.reconcileCommittedTransactions(0, target)

            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertEquals(writes, fixture.store.activeWrites.size)
            assertEquals(inactive, fixture.store.committed)
            assertFalse(fixture.store.activeExists(PACKAGE))
            assertFalse(PACKAGE in fixture.scheduler.tracked)
        }
    }

    @Test
    fun `worker retries only the unfinished cleanup of an inactive completion`() = runBlocking {
        val fixture = Fixture()
        val inactive = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.complete(journal(RootMountPhase.COMPLETED, fixture.initial), inactive)
        fixture.module.cleanupCommittedSnapshotFailure = IllegalStateException("snapshot busy")
        val writes = fixture.store.activeWrites.size

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertIs<RootMountResult.Busy>(result)
        assertTrue(fixture.store.activeExists(PACKAGE))
        fixture.module.cleanupCommittedSnapshotFailure = null
        fixture.coordinator.reconcileCommittedTransactions(0)

        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(writes, fixture.store.activeWrites.size)
        assertEquals(inactive, fixture.store.committed)
        assertTrue(fixture.shell.commands.none { "force-stop" in it })
    }

    @Test
    fun `unmount retains a newer same signer split stock update`() = runBlocking {
        val raw = defaultState()
        val previous = committed(raw)
        val fixture = Fixture(initial = raw.copy(baseSha256 = previous.patchedSha256))
        fixture.store.committed = previous
        fixture.verifier.onRemove = {
            fixture.reader.state = fixture.rawState(3, "stock-3").copy(
                splitPaths = listOf("/data/app/$PACKAGE/split_config.en.apk"),
                splitSha256 = mapOf("/data/app/$PACKAGE/split_config.en.apk" to testSha256("en"))
            )
        }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
        assertEquals(0, fixture.installer.backupRestoreCalls)
    }

    @Test
    fun `saved root module removal is snapshot backed and recoverable`() = runBlocking {
        val raw = defaultState()
        val previous = committed(raw)
        val success = Fixture(initial = raw.copy(baseSha256 = previous.patchedSha256))
        success.store.committed = previous
        success.module.snapshotHash = previous.patchedSha256
        success.verifier.onRemove = { success.reader.state = raw }

        assertIs<RootMountResult.Success>(
            success.coordinator.execute(
                success.request(RootMountOperation.UNMOUNT).copy(removeModuleAfterUnmount = true)
            )
        )
        assertEquals(1, success.module.removeCalls)
        assertEquals(1, success.module.purgeCalls)
        assertEquals(null, success.store.committed)

        val failure = Fixture(initial = raw.copy(baseSha256 = previous.patchedSha256))
        failure.store.committed = previous
        failure.module.snapshotHash = previous.patchedSha256
        failure.module.removeFailure = IllegalStateException("module deletion interrupted")
        failure.verifier.onRemove = { failure.reader.state = raw }

        val failedRemoval = assertIs<RootMountResult.Failure>(
            failure.coordinator.execute(
                failure.request(RootMountOperation.UNMOUNT).copy(removeModuleAfterUnmount = true)
            )
        )
        assertEquals(RootRecoveryState.PREVIOUS_MOUNT, failedRemoval.recoveryState)
        assertEquals(1, failure.module.restoreCalls)
        assertEquals(0, failure.module.purgeCalls)
    }

    @Test
    fun `permanent removal accepts changed stock without remounting the old payload`() = runBlocking {
        val raw = defaultState()
        val previous = committed(raw)
        val fixture = Fixture(initial = raw.copy(baseSha256 = previous.patchedSha256))
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.onRemove = {
            fixture.reader.state = raw.copy(
                baseSha256 = testSha256("changed-stock"),
                signerSha256 = testSha256("changed-signer"),
                launcherResolvable = false
            )
        }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT).copy(removeModuleAfterUnmount = true)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.removeCalls)
        assertEquals(0, fixture.verifier.mountCalls)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertEquals(null, fixture.store.committed)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `permanent removal refuses an unverifiable current split set`() = runBlocking {
        val raw = defaultState()
        val previous = committed(raw)
        val fixture = Fixture(initial = raw.copy(baseSha256 = previous.patchedSha256))
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.onRemove = {
            fixture.reader.state = raw.copy(
                baseSha256 = testSha256("changed-stock"),
                splitPaths = listOf("/data/app/$PACKAGE/split_config.en.apk"),
                splitSha256 = emptyMap()
            )
        }

        assertIs<RootMountResult.Failure>(
            fixture.coordinator.execute(
                fixture.request(RootMountOperation.UNMOUNT).copy(removeModuleAfterUnmount = true)
            )
        )
        assertEquals(0, fixture.module.removeCalls)
    }

    @Test
    fun `permanent module removal accepts relocated unchanged stock`() = runBlocking {
        val raw = defaultState()
        val previous = committed(raw)
        val relocated = raw.copy(basePath = "/data/app/relocated/$PACKAGE/base.apk")
        val fixture = Fixture(initial = relocated)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT).copy(removeModuleAfterUnmount = true)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.removeCalls)
        assertEquals(null, fixture.store.committed)
        assertEquals(listOf(PACKAGE), fixture.scheduler.stoppedPackages)
    }

    @Test
    fun `permanent module removal succeeds after package uninstall`() = runBlocking {
        val installed = defaultState()
        val previous = committed(installed)
        val fixture = Fixture(
            initial = RootPackageState(
                packageName = PACKAGE,
                userId = 0,
                installed = false
            )
        )
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT).copy(removeModuleAfterUnmount = true)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.verifier.removeCalls)
        assertEquals(1, fixture.module.removeCalls)
        assertEquals(1, fixture.module.purgeCalls)
        assertEquals(null, fixture.store.committed)
        assertEquals(listOf(PACKAGE), fixture.scheduler.stoppedPackages)
    }

    @Test
    fun `ordinary unmount still rejects an uninstalled package`() = runBlocking {
        val installed = defaultState()
        val fixture = Fixture(
            initial = RootPackageState(
                packageName = PACKAGE,
                userId = 0,
                installed = false
            )
        )
        fixture.store.committed = committed(installed)

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT)
        )

        assertIs<RootMountResult.Failure>(result)
        assertEquals(0, fixture.module.removeCalls)
    }

    @Test
    fun `backup cleanup failure cannot roll back a committed permanent removal`() = runBlocking {
        val raw = defaultState()
        val previous = committed(raw)
        val fixture = Fixture(initial = raw.copy(baseSha256 = previous.patchedSha256))
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.module.purgeFailure = IllegalStateException("cleanup failed")
        fixture.verifier.onRemove = { fixture.reader.state = raw }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT).copy(removeModuleAfterUnmount = true)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.purgeCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertEquals(null, fixture.store.committed)
        assertTrue(fixture.store.diagnostics.any { it.contains("backup cleanup failed") })
    }

    @Test
    fun `recovery clears stale committed metadata from interrupted initial commit`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial).copy(transactionId = "unproven-new-commit")
        fixture.store.active = journal(RootMountPhase.COMMITTING, fixture.initial)
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(null, fixture.store.committed)
    }

    @Test
    fun `recovery accepts unchanged split package from repair-required unmount`() = runBlocking {
        val split = splitState()
        val fixture = Fixture(initial = split)
        fixture.store.active = journal(
            RootMountPhase.ROLLING_BACK,
            split
        ).copy(
            operation = RootMountOperation.UNMOUNT,
            stockMutationStarted = false,
            registrationGap = false,
            status = "REPAIR_REQUIRED"
        )

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(null, fixture.store.active)
        assertEquals(null, fixture.store.committed)
        assertTrue(fixture.module.disabled)
    }

    @Test
    fun `request for another Android user cannot mutate committed state`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT).copy(userId = 10)
        )

        assertIs<RootMountResult.Failure>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.installer.uninstallCalls)
        assertEquals(0, fixture.module.stageCalls)
    }

    @Test
    fun `manual recovery cannot mutate another Android user transaction`() = runBlocking {
        val fixture = Fixture()
        val foreignJournal = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial.copy(userId = 10)
        )
        fixture.store.active = foreignJournal

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertTrue(failure.message.contains("belongs to Android user 10"))
        assertEquals(foreignJournal, fixture.store.active)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertFalse(fixture.module.disabled)
    }

    @Test
    fun `bundle switch stops before staging when previous payload snapshot is not proven`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        val patched = fixture.artifact("patched-v2-rebuilt.apk", 2, "patched-2-rebuilt")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.PREVIOUS_MOUNT, failure.recoveryState)
        assertEquals(0, fixture.module.stageCalls)
        assertEquals(0, fixture.installer.replaceCalls.size)
    }

    @Test
    fun `saved stock selection rejects the wrong build signer incomplete splits and patched bytes`() = runBlocking {
        val fixture = Fixture()
        val (file, stock) = fixture.artifact("saved-stock.apk", 3, "stock-3")
        val (patch, payload) = fixture.artifact("saved-patch.apk", 3, "patch-3")
        val request = fixture.request(RootMountOperation.REPLACE_STOCK_AND_MOUNT, patch, file)
            .copy(expectedVersionName = "3", expectedStockVersionCode = 3)
        val signer = fixture.coordinator.stockSignerForInstall(PACKAGE, fixture.initial.userId)
        for (invalid in listOf(
            stock.copy(packageName = "other.app"), stock.copy(versionCode = 4), stock.copy(versionName = "4"),
            stock.copy(signerSha256 = testSha256("foreign")), stock.copy(topology = "SPLIT"),
            stock.copy(sha256 = payload.sha256)
        )) {
            fixture.reader.artifacts[file.path] = invalid
            assertFalse(fixture.coordinator.matchesSavedStock(request, listOf(file), signer))
        }
        val (split, config) = fixture.artifact("config.apk", 3, "config")
        fixture.reader.artifacts[split.path] = config.copy(splitName = "config.en")
        fixture.reader.artifacts[file.path] = stock.copy(topology = "SPLIT")
        assertTrue(fixture.coordinator.matchesSavedStock(request, listOf(file, split), signer))
        fixture.reader.artifacts[file.path] = stock
        assertTrue(fixture.coordinator.matchesSavedStock(request, listOf(file), signer))
        fixture.installer.onReplace = { _, _ -> fixture.reader.state = fixture.rawState(3, "stock-3") }
        assertIs<RootMountResult.Success>(fixture.coordinator.execute(request))
        assertEquals(listOf(false), fixture.installer.replaceCalls)
        assertEquals(0, fixture.installer.uninstallCalls)
    }

    @Test
    fun `replacement source matches only a proven committed stock signer after soft reboot`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        val signer = testSha256("patch signer")
        val module = File(state.patchedPath).absolutePath
        val patch = RootArtifactState(
            state.patchedPath, PACKAGE, state.versionName, state.versionCode, signer, state.patchedSha256
        )
        fixture.reader.artifacts[module] = patch
        for (hash in listOf(state.stockSha256, state.patchedSha256)) {
            fixture.reader.state = fixture.initial.copy(signerSha256 = signer, baseSha256 = hash)
            assertTrue(fixture.coordinator.matchesCommittedStockSigner(PACKAGE, 0, "signer".toByteArray()))
            assertFalse(fixture.coordinator.matchesCommittedStockSigner(PACKAGE, 0, "foreign".toByteArray()))
        }
        fixture.reader.artifacts[module] = patch.copy(sha256 = testSha256("different"))
        assertFalse(fixture.coordinator.matchesCommittedStockSigner(PACKAGE, 0, "signer".toByteArray()))
        assertTrue(fixture.installer.replaceCalls.isEmpty())
    }

    @Test
    fun `saved downgrade cannot reuse consent after changing either APK`() = runBlocking {
        for (changeStock in listOf(true, false)) {
            val fixture = Fixture()
            val stock = fixture.artifact("stock.apk", 1, "stock-1")
            val patch = fixture.artifact("patch.apk", 1, "patch-1")
            val request = fixture.request(RootMountOperation.REPLACE_STOCK_AND_MOUNT, patch.first, stock.first)
            fixture.installer.replaceResults.add(
                RootPackageReplaceResult.DowngradeRejected(IllegalStateException("downgrade rejected"))
            )
            val prompt = assertIs<RootMountResult.RequiresDowngradeConfirmation>(fixture.coordinator.execute(request))
            val approval = requireNotNull(prompt.approval)
            assertEquals(stock.second.sha256, approval.stockHash)
            assertEquals(patch.second.sha256, approval.patchedHash)
            val changed = if (changeStock) stock else patch
            fixture.reader.artifacts[changed.first.path] = changed.second.copy(sha256 = testSha256("changed"))
            val result = fixture.coordinator.execute(request.copy(
                downgradeFallbackConfirmed = true, downgradeFallbackStock = approval.installed, savedDowngrade = approval
            ))
            assertFalse(result is RootMountResult.Success)
            assertEquals(listOf(true), fixture.installer.replaceCalls)
            assertEquals(0, fixture.installer.uninstallCalls)
        }
    }

    @Test
    fun `upgrade uses replace and never uninstall`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v3.apk", 3, "stock-3")
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        fixture.installer.onReplace = { _, _ -> fixture.reader.state = fixture.rawState(3, "stock-3") }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(listOf(false), fixture.installer.replaceCalls)
        assertEquals(0, fixture.installer.uninstallCalls)
        assertTrue(fixture.reader.stopChecks >= 3)
        assertTrue(fixture.shell.commands.any { it.contains("wait-for-background-handler") })
    }

    @Test
    fun `stock replacement keeps the original enabled and launcher expectations`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v3.apk", 3, "stock-3")
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        fixture.installer.onReplace = { _, _ ->
            fixture.reader.state = fixture.rawState(3, "stock-3").copy(
                enabled = false,
                launcherResolvable = false
            )
        }

        fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertEquals(true, fixture.reader.lastExpected?.enabled)
        assertEquals(true, fixture.reader.lastExpected?.launcherResolvable)
    }

    @Test
    fun `ambiguous upgrade failure restores previous verified stock`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v3.apk", 3, "stock-3")
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.Failure(IllegalStateException("commit response lost"))
        )
        fixture.installer.onReplaceAttempt = { _, _ -> fixture.reader.state = fixture.rawState(3, "unproven-stock") }
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(1, fixture.installer.backupRestoreCalls)
        assertEquals(fixture.initial, fixture.reader.state)
    }

    @Test
    fun `state read failure after a stock install attempt still restores the backup`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v3.apk", 3, "stock-3")
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.Failure(IllegalStateException("commit response lost"))
        )
        fixture.installer.onReplaceAttempt = { _, _ ->
            fixture.reader.state = fixture.rawState(3, "stock-3")
            fixture.reader.readFailures = 1
        }
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(1, fixture.installer.backupRestoreCalls)
        assertEquals(fixture.initial, fixture.reader.state)
    }

    @Test
    fun `ambiguous replacement response succeeds only after exact stable state is proven`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v3.apk", 3, "stock-3")
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.Failure(IllegalStateException("commit response lost"))
        )
        fixture.installer.onReplaceAttempt = { _, _ -> fixture.reader.state = fixture.rawState(3, "stock-3") }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertEquals(0, fixture.installer.uninstallCalls)
    }

    @Test
    fun `proven in-place downgrade never creates a confirmed fallback gap`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.Failure(IllegalStateException("commit response lost"))
        )
        fixture.installer.onReplaceAttempt = { _, _ -> fixture.reader.state = fixture.rawState(1, "stock-1") }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first,
                confirmed = true
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.installer.uninstallCalls)
    }

    @Test
    fun `rollback space failure and strict process ownership uncertainty abort before mount mutation`() = runBlocking {
        val lowStorage = Fixture()
        val patched = lowStorage.artifact("patched-v2.apk", 2, "patched-2")
        val stock = lowStorage.artifact("stock-v2.apk", 2, "stock-2")
        lowStorage.module.spaceFailure = IllegalStateException("insufficient rollback space")

        val storageResult = lowStorage.coordinator.execute(
            lowStorage.request(
                RootMountOperation.SWITCH_PATCHED_BUILD,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.Failure>(storageResult)
        assertEquals(null, lowStorage.store.active)
        assertEquals(0, lowStorage.verifier.removeCalls)
        assertEquals(0, lowStorage.module.stageCalls)

        val uncertainProcesses = Fixture()
        val secondPatched = uncertainProcesses.artifact("other-patched-v2.apk", 2, "other-patched-2")
        val secondStock = uncertainProcesses.artifact("other-stock-v2.apk", 2, "stock-2")
        uncertainProcesses.reader.stops = false

        val processResult = uncertainProcesses.coordinator.execute(
            uncertainProcesses.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = secondPatched.first,
                stock = secondStock.first
            )
        )

        assertIs<RootMountResult.Busy>(processResult)
        assertEquals(0, uncertainProcesses.verifier.removeCalls)
        assertEquals(0, uncertainProcesses.module.stageCalls)
        assertEquals(0, uncertainProcesses.installer.replaceCalls.size)
    }

    @Test
    fun `downgrade rejection requests confirmation before registration mutation`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.DowngradeRejected(IllegalStateException("downgrade rejected"))
        )

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.RequiresDowngradeConfirmation>(result)
        assertEquals(listOf(true), fixture.installer.replaceCalls)
        assertEquals(0, fixture.installer.uninstallCalls)
        assertEquals(fixture.initial, fixture.reader.state)
    }

    @Test
    fun `downgrade confirmation keeps the inactive mount when its archived payload is intact`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.rawState(1, "stock-1")).copy(active = false, status = "REPATCH_REQUIRED")
        fixture.store.committed = previous
        fixture.module.inactiveSnapshotHash = previous.patchedSha256
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.DowngradeRejected(IllegalStateException("downgrade rejected"))
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.REPLACE_STOCK_AND_MOUNT, patched.first, stock.first)
        )

        assertIs<RootMountResult.RequiresDowngradeConfirmation>(result)
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
        assertEquals(0, fixture.module.disableCompetingCalls)
        assertEquals(0, fixture.installer.uninstallCalls)
    }

    @Test
    fun `confirmed archive downgrade cannot replace stock that changed after the prompt`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        val approvedStock = fixture.initial.copy(baseSha256 = testSha256("earlier-stock"))

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT, patched.first, stock.first, confirmed = true
            ).copy(downgradeFallbackStock = approvedStock)
        )

        assertFalse(result is RootMountResult.Success)
        assertTrue(fixture.installer.replaceCalls.isEmpty())
        assertEquals(0, fixture.installer.uninstallCalls)
    }

    @Test
    fun `ordinary downgrade install failure never offers destructive fallback`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.Failure(IllegalStateException("insufficient storage"))
        )

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first,
                confirmed = true
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(0, fixture.installer.uninstallCalls)
    }

    @Test
    fun `failed first stock install restores the original uninstalled state`() = runBlocking {
        val initial = RootPackageState(packageName = PACKAGE, userId = 0, installed = false)
        val fixture = Fixture(initial)
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.Failure(IllegalStateException("insufficient storage"))
        )

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(initial, fixture.reader.state)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertFalse(fixture.store.committedExists(PACKAGE))
        assertEquals(listOf(PACKAGE), fixture.scheduler.stoppedPackages)
    }

    @Test
    fun `confirmed downgrade restores stock when uninstall fails after removing registration`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.DowngradeRejected(IllegalStateException("downgrade rejected"))
        )
        fixture.installer.onUninstall = {
            fixture.reader.state = fixture.initial.copy(installed = false, basePath = null, baseSha256 = null)
            throw IllegalStateException("uninstall acknowledgement lost")
        }
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first,
                confirmed = true
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(1, fixture.installer.uninstallCalls)
        assertEquals(1, fixture.installer.backupRestoreCalls)
        assertEquals(fixture.initial, fixture.reader.state)
    }

    @Test
    fun `confirmed downgrade restores stock when install fails`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.DowngradeRejected(IllegalStateException("downgrade rejected"))
        )
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.Failure(IllegalStateException("install failed"))
        )
        fixture.installer.onUninstall = {
            fixture.reader.state = fixture.initial.copy(installed = false, basePath = null, baseSha256 = null)
        }
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first,
                confirmed = true
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(listOf(true, false), fixture.installer.replaceCalls)
        assertEquals(1, fixture.installer.backupRestoreCalls)
    }

    @Test
    fun `confirmed downgrade restores stock when PackageManager never stabilizes`() = runBlocking {
        val fixture = Fixture()
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.DowngradeRejected(IllegalStateException("downgrade rejected"))
        )
        fixture.installer.onUninstall = {
            fixture.reader.state = fixture.initial.copy(installed = false, basePath = null, baseSha256 = null)
        }
        fixture.installer.onReplace = { call, _ ->
            if (call == 2) fixture.reader.state = fixture.rawState(1, "stock-1")
        }
        fixture.reader.stabilityFailures = 1
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first,
                confirmed = true
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(1, fixture.installer.backupRestoreCalls)
        assertEquals(fixture.initial, fixture.reader.state)
    }

    @Test
    fun `system app downgrade never removes per-user registration`() = runBlocking {
        val fixture = Fixture(initial = defaultState().copy(systemApp = true))
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.DowngradeRejected(IllegalStateException("downgrade rejected"))
        )

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first,
                confirmed = true
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(0, fixture.installer.uninstallCalls)
        assertTrue(fixture.reader.state.installed)
    }

    @Test
    fun `partial system package disappearance restores registration before backup`() = runBlocking {
        val fixture = Fixture(initial = defaultState().copy(systemApp = true))
        val stock = fixture.artifact("stock-v1.apk", 1, "stock-1")
        val patched = fixture.artifact("patched-v1.apk", 1, "patched-1")
        fixture.installer.replaceResults.add(
            RootPackageReplaceResult.Failure(IllegalStateException("session result lost"))
        )
        fixture.installer.onReplaceAttempt = { _, _ ->
            fixture.reader.state = fixture.initial.copy(installed = false, basePath = null, baseSha256 = null)
        }
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(1, fixture.installer.restoreRegistrationCalls)
        assertEquals(1, fixture.installer.backupRestoreCalls)
        assertEquals(0, fixture.installer.uninstallCalls)
    }

    @Test
    fun `recovery skips untouched pre-mutation journals and stays fail-safe after mutation`() = runBlocking {
        RootMountPhase.entries.forEach { phase ->
            val fixture = Fixture()
            fixture.store.active = journal(phase, fixture.initial)
            fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

            val result = fixture.coordinator.execute(
                fixture.request(RootMountOperation.RECOVER)
            )

            val mayHaveMutated =
                phase == RootMountPhase.ROLLING_BACK || phase >= RootMountPhase.REMOVING_OLD_MOUNTS
            if (mayHaveMutated) {
                assertIs<RootMountResult.RecoveredToStock>(result, "phase=$phase")
                assertTrue(fixture.module.disabled, "phase=$phase")
            } else {
                assertIs<RootMountResult.Success>(result, "phase=$phase")
                assertFalse(fixture.module.disabled, "phase=$phase")
                assertEquals(0, fixture.verifier.removeCalls, "phase=$phase")
            }
            assertEquals(null, fixture.store.active, "phase=$phase")
        }
    }

    @Test
    fun `interrupted pre-mutation transaction leaves an existing committed mount untouched`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial, previous)

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.module.disabled)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(true, fixture.store.committed?.active)
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `untouched journal cleanup failure never triggers rollback`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial, previous)
        fixture.store.clearActiveFailure = IllegalStateException("transaction storage is read-only")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootMountPhase.STOPPING_APP, failure.phase)
        assertEquals(RootRecoveryState.NONE, failure.recoveryState)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.module.disabled)
        assertTrue(fixture.store.activeExists(PACKAGE))
        assertEquals(true, fixture.store.committed?.active)
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
        assertTrue(fixture.store.diagnostics.any { it.contains("left for a later retry") })
    }

    @Test
    fun `persisted rollback with a false mount marker is recovered conservatively`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial, previous).copy(
            phase = RootMountPhase.ROLLING_BACK,
            rollbackFromPhase = RootMountPhase.STOPPING_APP,
            stockMutationStarted = false,
            registrationGap = false,
            mountMutationStarted = false
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToPreviousMount>(result)
        assertTrue(fixture.verifier.removeCalls > 0)
        assertTrue(
            fixture.store.activeWrites.any {
                it.phase == RootMountPhase.ROLLING_BACK && it.mountMutationStarted == true
            }
        )
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `rollback completed journal clear failure keeps the restored previous mount retryable`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.transientVerifyFailures = 1
        fixture.store.clearActiveFailure = IllegalStateException("rollback journal delete failed")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.PREVIOUS_MOUNT, failure.recoveryState)
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertEquals(1, fixture.module.restoreCalls)
        assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)

        fixture.store.clearActiveFailure = null
        val recovered = fixture.coordinator.recoverIncompleteTransactions(0)

        assertIs<RootMountResult.Success>(recovered[PACKAGE])
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `new mount records its identity before discarding the previous archive`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        val patched = fixture.artifact("replacement.apk", 2, "replacement-patched")
        val commitsAtCleanup = mutableListOf<RootCommittedState?>()
        fixture.module.onCommitSnapshot = { commitsAtCleanup += fixture.store.committed }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(listOf(patched.second.sha256), commitsAtCleanup.map { it?.patchedSha256 })
        assertEquals(true, commitsAtCleanup.single()?.active)
    }

    @Test
    fun `recovery retries archive cleanup for a durable mount`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        val patched = fixture.artifact("replacement.apk", 2, "replacement-patched")
        var attempts = 0
        fixture.module.onCommitSnapshot = {
            assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)
            if (++attempts == 1) error("Root storage temporarily unavailable")
        }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
        assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)
        assertEquals(0, fixture.module.disableCompetingCalls)

        val recovered = fixture.coordinator.recoverIncompleteTransactions(0)

        assertIs<RootMountResult.Success>(recovered[PACKAGE])
        assertEquals(2, attempts)
        assertEquals(1, fixture.module.disableCompetingCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `ambiguous previous rollback completion cleans snapshot before clearing journal`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.transientVerifyFailures = 1
        fixture.store.completeFailureAfterDurableWriteOnce =
            IllegalStateException("completion response was lost")
        var cleanupSawDurableCompletion = false
        fixture.module.onCleanupCommittedSnapshot = {
            cleanupSawDurableCompletion = fixture.store.active?.phase == RootMountPhase.COMPLETED
        }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.PREVIOUS_MOUNT, failure.recoveryState)
        assertEquals(1, fixture.module.cleanupCommittedSnapshotCalls)
        assertTrue(cleanupSawDurableCompletion)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `ambiguous rollback snapshot cleanup failure remains retryable`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.transientVerifyFailures = 1
        fixture.store.completeFailureAfterDurableWriteOnce =
            IllegalStateException("completion response was lost")
        fixture.module.cleanupCommittedSnapshotFailure = IllegalStateException("cleanup failed")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.PREVIOUS_MOUNT, failure.recoveryState)
        assertEquals(1, fixture.module.cleanupCommittedSnapshotCalls)
        assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)

        fixture.module.cleanupCommittedSnapshotFailure = null
        val recovered = fixture.coordinator.recoverIncompleteTransactions(0)

        assertIs<RootMountResult.Success>(recovered[PACKAGE])
        assertEquals(2, fixture.module.cleanupCommittedSnapshotCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `ambiguous stock fallback completion cleans snapshot before clearing journal`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.module.restoreResult = false
        fixture.verifier.transientVerifyFailures = 1
        fixture.store.completeFailureAfterDurableWriteOnce =
            IllegalStateException("completion response was lost")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals(1, fixture.module.restoreCalls)
        assertEquals(1, fixture.module.cleanupCommittedSnapshotCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(false, fixture.store.committed?.active)
    }

    @Test
    fun `completed journal clear failure keeps the newly committed mount retryable`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.store.clearActiveFailure = IllegalStateException("active journal delete failed")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertEquals(0, fixture.module.restoreCalls)
        assertEquals(1, fixture.verifier.removeCalls)
        assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)

        fixture.store.clearActiveFailure = null
        val recovered = fixture.coordinator.recoverIncompleteTransactions(0)

        assertIs<RootMountResult.Success>(recovered[PACKAGE])
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `completed journal clear cancellation leaves a retry marker without rolling back`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.store.clearActiveFailure = CancellationException("active journal delete cancelled")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.SWITCH_PATCHED_BUILD, patched = patched.first)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(patched.second.sha256, fixture.store.committed?.patchedSha256)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertEquals(0, fixture.module.restoreCalls)
        assertEquals(1, fixture.verifier.removeCalls)
        assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)

        fixture.store.clearActiveFailure = null
        val recovered = fixture.coordinator.recoverIncompleteTransactions(0)

        assertIs<RootMountResult.Success>(recovered[PACKAGE])
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `completed journal does not roll back an already durable commit`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val completed = previous.copy(
            transactionId = "completed",
            committedAtEpochMs = 2
        )
        fixture.store.committed = completed
        fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial, previous).copy(
            transactionId = completed.transactionId,
            phase = RootMountPhase.COMPLETED,
            mountMutationStarted = true,
            completionStateRecorded = true,
            completionCommittedState = completed
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertEquals(1, fixture.module.cleanupCommittedSnapshotCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(completed, fixture.store.committed)
        assertTrue(fixture.store.diagnostics.any { it.contains("already durable") })
    }

    @Test
    fun `completed recovery snapshot cleanup cancellation propagates`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val completed = previous.copy(
            transactionId = "completed",
            committedAtEpochMs = 2
        )
        fixture.store.committed = completed
        fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial, previous).copy(
            transactionId = completed.transactionId,
            phase = RootMountPhase.COMPLETED,
            mountMutationStarted = true,
            completionStateRecorded = true,
            completionCommittedState = completed
        )
        fixture.module.cleanupCommittedSnapshotFailure =
            CancellationException("snapshot cleanup cancelled")

        assertFailsWith<CancellationException> {
            fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))
        }

        assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)
        assertEquals(completed, fixture.store.committed)
    }

    @Test
    fun `completed recovery journal cleanup cancellation propagates`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val completed = previous.copy(
            transactionId = "completed",
            committedAtEpochMs = 2
        )
        fixture.store.committed = completed
        fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial, previous).copy(
            transactionId = completed.transactionId,
            phase = RootMountPhase.COMPLETED,
            mountMutationStarted = true,
            completionStateRecorded = true,
            completionCommittedState = completed
        )
        fixture.store.clearActiveFailure =
            CancellationException("completed journal cleanup cancelled")

        assertFailsWith<CancellationException> {
            fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))
        }

        assertEquals(RootMountPhase.COMPLETED, fixture.store.active?.phase)
        assertEquals(completed, fixture.store.committed)
    }

    @Test
    fun `legacy completed journal preserves a matching durable commit`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val completed = previous.copy(
            transactionId = "legacy-completed",
            committedAtEpochMs = 2
        )
        fixture.store.committed = completed
        fixture.store.active = journal(RootMountPhase.COMPLETED, fixture.initial, previous).copy(
            transactionId = completed.transactionId
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(completed, fixture.store.committed)
    }

    @Test
    fun `legacy completed unmount preserves an inactive durable commit`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val inactive = previous.copy(
            active = false,
            status = "STOCK",
            committedAtEpochMs = 2
        )
        fixture.store.committed = inactive
        fixture.store.active = journal(RootMountPhase.COMPLETED, fixture.initial, previous).copy(
            operation = RootMountOperation.UNMOUNT
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(inactive, fixture.store.committed)
    }

    @Test
    fun `legacy completed mount preserves a reactivated durable commit`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial).copy(
            active = false,
            status = "STOCK"
        )
        val mounted = previous.copy(
            active = true,
            status = "MOUNTED",
            committedAtEpochMs = 2
        )
        fixture.store.committed = mounted
        fixture.store.active = journal(RootMountPhase.COMPLETED, fixture.initial, previous).copy(
            operation = RootMountOperation.MOUNT_ONLY
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(mounted, fixture.store.committed)
    }

    @Test
    fun `legacy completed repeat mount preserves a matching durable commit`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val completed = previous.copy(committedAtEpochMs = 2)
        fixture.store.committed = completed
        fixture.store.active = journal(RootMountPhase.COMPLETED, fixture.initial, previous).copy(
            operation = RootMountOperation.MOUNT_ONLY,
            stockMutationStarted = false,
            registrationGap = false
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.restoreCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(completed, fixture.store.committed)
    }

    @Test
    fun `legacy completed reconciliation without final-state proof rolls back conservatively`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(RootMountPhase.COMPLETED, fixture.initial, previous).copy(
            operation = RootMountOperation.RECONCILE,
            stockMutationStarted = false,
            registrationGap = false
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToPreviousMount>(result)
        assertTrue(fixture.verifier.removeCalls > 0)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `legacy completed permanent removal preserves cleared committed metadata`() = runBlocking {
        val fixture = Fixture()
        fixture.store.active = journal(RootMountPhase.COMPLETED, fixture.initial).copy(
            operation = RootMountOperation.UNMOUNT,
            status = "MODULE_REMOVED"
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(null, fixture.store.committed)
    }

    @Test
    fun `completed marker without its committed write still rolls back`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val intended = previous.copy(
            transactionId = "new-completed",
            patchedSha256 = testSha256("new-completed-patch"),
            committedAtEpochMs = 2
        )
        fixture.store.committed = previous
        fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial, previous).copy(
            transactionId = intended.transactionId,
            phase = RootMountPhase.COMPLETED,
            stockMutationStarted = false,
            registrationGap = false,
            moduleMutationStarted = false,
            moduleRestoreRequired = false,
            mountMutationStarted = true,
            completionStateRecorded = true,
            completionCommittedState = intended
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToPreviousMount>(result)
        assertTrue(fixture.verifier.removeCalls > 0)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(previous.patchedSha256, fixture.store.committed?.patchedSha256)
    }

    @Test
    fun `completed null commit does not resurrect module state`() = runBlocking {
        val fixture = Fixture()
        fixture.module.committedState = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial).copy(
            phase = RootMountPhase.COMPLETED,
            mountMutationStarted = true,
            completionStateRecorded = true,
            completionCommittedState = null
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.module.readCommittedStateCalls)
        assertEquals(0, fixture.verifier.removeCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(null, fixture.store.committed)
    }

    @Test
    fun `mount request continues after discarding an untouched interrupted transaction`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val stock = fixture.artifact("stock-v2.apk", 2, "stock-2")
        fixture.store.active = journal(RootMountPhase.PREPARING, fixture.initial)

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.SWITCH_PATCHED_BUILD,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.stageCalls)
        assertEquals(null, fixture.store.active)
        assertEquals(1, fixture.lock.releaseCalls)
    }

    @Test
    fun `interrupted recovery progress cancellation cannot block mandatory rollback`() = runBlocking {
        val fixture = Fixture()
        fixture.store.active = journal(RootMountPhase.REMOVING_OLD_MOUNTS, fixture.initial)
        var rollbackProgressCalls = 0

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        ) { phase ->
            if (phase == RootMountPhase.ROLLING_BACK) {
                rollbackProgressCalls++
                throw CancellationException("detached UI cancelled interrupted recovery")
            }
        }

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(1, rollbackProgressCalls)
        assertTrue(fixture.verifier.removeCalls > 0)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `caller cancellation cannot interrupt rollback of an already mutated journal`() = runBlocking {
        val fixture = Fixture()
        fixture.store.active = journal(RootMountPhase.REMOVING_OLD_MOUNTS, fixture.initial)
        fixture.verifier.onRemove = { yield() }

        val execution = async {
            val executionJob = requireNotNull(coroutineContext[Job])
            fixture.coordinator.execute(
                fixture.request(RootMountOperation.RECOVER)
            ) { phase ->
                if (phase == RootMountPhase.ROLLING_BACK) {
                    executionJob.cancel(CancellationException("caller cancelled interrupted recovery"))
                }
            }
        }

        assertFailsWith<CancellationException> { execution.await() }
        assertTrue(fixture.verifier.removeCalls > 0)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `resumed preparation failure preserves interrupted recovery outcome`() = runBlocking {
        val fixture = Fixture()
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val stock = fixture.artifact("stock-v2.apk", 2, "stock-2")
        fixture.store.active = journal(RootMountPhase.REMOVING_OLD_MOUNTS, fixture.initial)
        fixture.lock.onRelease = {
            if (fixture.lock.releaseCalls == 1) {
                fixture.store.readActiveFailure = IllegalStateException("State read failed")
            }
        }

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.SWITCH_PATCHED_BUILD,
                patched = patched.first,
                stock = stock.first
            )
        )

        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootMountPhase.PREPARING, failure.phase)
        assertEquals(RootRecoveryState.STOCK, failure.recoveryState)
        assertEquals("The stock app was restored and left unmounted.", failure.describeOutcome())
        assertEquals(2, fixture.lock.releaseCalls)
    }

    @Test
    fun `mount only reports repatch after recovery retains updated stock`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v1.apk",
                packageName = PACKAGE,
                versionName = "1",
                versionCode = 1,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v1")
            )
        )
        fixture.reader.state = fixture.rawState(3, "stock-3")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        val repatch = assertIs<RootMountResult.RequiresRepatch>(result)
        assertTrue(repatch.reason.contains("APK set"))
        assertFalse(repatch.reason.contains("Repatch it"))
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertEquals(1, fixture.lock.releaseCalls)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
    }

    @Test
    fun `stock replacement does not resume after recovery retains updated stock`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val patched = fixture.artifact("patched-v2.apk", 2, "patched-2")
        val stock = fixture.artifact("stock-v2.apk", 2, "stock-2")
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v1.apk",
                packageName = PACKAGE,
                versionName = "1",
                versionCode = 1,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v1")
            )
        )
        fixture.reader.state = fixture.rawState(3, "stock-3")

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.REPLACE_STOCK_AND_MOUNT,
                patched = patched.first,
                stock = stock.first
            )
        )

        assertIs<RootMountResult.RequiresRepatch>(result)
        assertEquals(emptyList(), fixture.installer.replaceCalls)
        assertEquals(1, fixture.lock.releaseCalls)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
    }

    @Test
    fun `fresh patch for recovered updated stock resumes automatically`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val patched = fixture.artifact("patched-v3.apk", 3, "patched-3")
        val stock = fixture.artifact("stock-v3.apk", 3, "stock-3")
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v1.apk",
                packageName = PACKAGE,
                versionName = "1",
                versionCode = 1,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v1")
            )
        )
        fixture.reader.state = fixture.rawState(3, "stock-3")
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            fixture.request(
                RootMountOperation.SWITCH_PATCHED_BUILD,
                patched = patched.first,
                stock = stock.first
            ).copy(
                expectedVersionName = "3",
                expectedVersionCode = 3,
                expectedStockVersionCode = 3
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.stageCalls)
        assertEquals(2, fixture.lock.releaseCalls)
        assertEquals(3, fixture.store.committed?.versionCode)
        assertEquals("MOUNTED", fixture.store.committed?.status)
    }

    @Test
    fun `mount only immediately reports a persisted repatch requirement`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial).copy(
            active = false,
            status = "REPATCH_REQUIRED"
        )
        fixture.reader.state = fixture.rawState(3, "stock-3").copy(
            splitPaths = listOf("/data/app/$PACKAGE/split_config.en.apk"),
            splitSha256 = mapOf("/data/app/$PACKAGE/split_config.en.apk" to testSha256("en"))
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.MOUNT_ONLY)
        )

        val repatch = assertIs<RootMountResult.RequiresRepatch>(result)
        assertTrue(repatch.reason.contains("APK set"))
        assertFalse(repatch.reason.contains("Repatch it"))
        assertEquals(1, fixture.reader.readCalls)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.module.snapshotCalls)
        assertTrue(fixture.scheduler.scheduledPackages.isEmpty())
        assertEquals(null, fixture.store.active)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
        assertEquals(1, fixture.lock.releaseCalls)
    }

    @Test
    fun `soft reboot can remount exact stock with the committed patch signer`() = runBlocking {
        for (manual in listOf(false, true)) {
            val fixture = Fixture()
            val state = committed(fixture.initial).copy(
                active = !manual, status = if (manual) "REPATCH_REQUIRED" else "MOUNTED"
            )
            fixture.store.committed = state
            fixture.module.snapshotHash = state.patchedSha256
            val signer = testSha256("patch signer")
            fixture.reader.state = fixture.initial.copy(signerSha256 = signer)
            fixture.reader.artifacts[File(state.patchedPath).absolutePath] = RootArtifactState(
                state.patchedPath, PACKAGE, state.versionName, state.versionCode, signer, state.patchedSha256
            )
            val result = fixture.coordinator.execute(fixture.request(
                if (manual) RootMountOperation.MOUNT_ONLY else RootMountOperation.RECONCILE
            ))
            assertIs<RootMountResult.Success>(result, "manual=$manual: $result")
            assertEquals(1, fixture.verifier.mountCalls)
            assertEquals(state.signerSha256, fixture.store.committed?.signerSha256)
            assertEquals("MOUNTED", fixture.store.committed?.status)
            assertTrue(fixture.installer.replaceCalls.isEmpty())
        }
    }

    @Test
    fun `soft reboot repair retries an unreadable patch then enables the disabled module`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.module.committedState = state.copy(active = false, status = "STOCK")
        fixture.module.snapshotHash = state.patchedSha256
        val signer = testSha256("patch signer")
        fixture.reader.state = fixture.initial.copy(signerSha256 = signer)
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            suspend fun repair() = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)?.result
            assertIs<RootMountResult.Busy>(repair())
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertEquals(0, fixture.module.enableCalls)
            fixture.reader.artifacts[File(state.patchedPath).absolutePath] = RootArtifactState(
                state.patchedPath, PACKAGE, state.versionName, state.versionCode, signer, state.patchedSha256
            )
            assertIs<RootMountResult.Success>(repair())
            assertEquals(1, fixture.module.enableCalls)
            assertEquals(state.signerSha256, fixture.store.committed?.signerSha256)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `soft reboot inactive repair remounts a matching disabled module`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "REPATCH_REQUIRED")
        fixture.store.committed = state
        fixture.module.committedState = state.copy(active = false, status = "STOCK")
        fixture.module.snapshotHash = state.patchedSha256
        val signer = testSha256("patch signer")
        fixture.reader.state = fixture.initial.copy(signerSha256 = signer)
        fixture.reader.artifacts[File(state.patchedPath).absolutePath] = RootArtifactState(
            state.patchedPath, PACKAGE, state.versionName, state.versionCode, signer, state.patchedSha256
        )
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val result = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)?.result
            assertIs<RootMountResult.Success>(result, "$result")
            assertEquals(1, fixture.module.enableCalls)
            assertEquals("MOUNTED", fixture.store.committed?.status)
            assertEquals(state.signerSha256, fixture.store.committed?.signerSha256)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `soft reboot inactive repair rebuilds backups with the committed stock signer`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "REPAIR_REQUIRED")
        fixture.store.committed = state
        val signer = testSha256("patch signer")
        fixture.reader.state = fixture.initial.copy(signerSha256 = signer)
        fixture.reader.artifacts[File(state.patchedPath).absolutePath] = RootArtifactState(
            state.patchedPath, PACKAGE, state.versionName, state.versionCode, signer, state.patchedSha256
        )
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val patched = cache.resolve("backup-patched.apk").apply { writeText("patched") }
            val stock = cache.resolve("backup-stock.apk").apply { writeText("stock") }
            fixture.reader.artifacts[patched.absolutePath] = RootArtifactState(
                patched.absolutePath, PACKAGE, state.versionName, state.versionCode, signer, state.patchedSha256,
                topology = state.topology
            )
            fixture.reader.artifacts[stock.absolutePath] = RootArtifactState(
                stock.absolutePath, PACKAGE, state.versionName, state.versionCode, state.signerSha256,
                state.stockSha256, topology = state.topology
            )
            fixture.module.copiedPayloads = listOf(patched, stock)

            val result = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)?.result

            assertIs<RootMountResult.Success>(result, "$result")
            assertEquals(1, fixture.module.stageCalls)
            assertEquals(state.signerSha256, fixture.store.committed?.signerSha256)
            assertEquals(true, fixture.store.committed?.active)
            assertTrue(fixture.installer.replaceCalls.isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `soft reboot permanent module removal skips patch signer inspection`() = runBlocking {
        val raw = defaultState()
        val previous = committed(raw)
        val patchSigner = testSha256("patch signer")
        val fixture = Fixture(initial = raw.copy(signerSha256 = patchSigner))
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.verifier.onRemove = { fixture.reader.state = raw.copy(signerSha256 = patchSigner) }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT).copy(removeModuleAfterUnmount = true)
        )

        assertIs<RootMountResult.Success>(result, "$result")
        assertEquals(1, fixture.module.removeCalls)
        assertEquals(null, fixture.store.committed)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `soft reboot mount only defers an unreadable patch`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "REPATCH_REQUIRED")
        fixture.store.committed = state
        fixture.module.committedState = state.copy(active = false, status = "STOCK")
        fixture.module.snapshotHash = state.patchedSha256
        fixture.reader.state = fixture.initial.copy(signerSha256 = testSha256("patch signer"))

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertIs<RootMountResult.Busy>(result, "$result")
        assertTrue(fixture.store.activeWrites.isEmpty())
        assertEquals(0, fixture.module.enableCalls)
        assertEquals(0, fixture.verifier.mountCalls)
        assertEquals(state, fixture.store.committed)
    }

    @Test
    fun `soft reboot inactive repair defers an unreadable patch`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "REPATCH_REQUIRED")
        fixture.store.committed = state
        fixture.module.committedState = state.copy(active = false, status = "STOCK")
        fixture.module.snapshotHash = state.patchedSha256
        fixture.reader.state = fixture.initial.copy(signerSha256 = testSha256("patch signer"))
        val cache = kotlin.io.path.createTempDirectory().toFile()
        try {
            val result = fixture.coordinator.restoreCommittedPayload(PACKAGE, 0, cache)?.result
            assertIs<RootMountResult.Busy>(result, "$result")
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertEquals(0, fixture.module.enableCalls)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun `soft reboot rollback restores a verified previous bind without replacing stock`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.store.active = journal(RootMountPhase.MOUNTING, fixture.initial, state).copy(
            operation = RootMountOperation.MOUNT_ONLY, stockMutationStarted = false, registrationGap = false,
            moduleMutationStarted = false, mountMutationStarted = true
        )
        val signer = testSha256("patch signer")
        fixture.reader.state = fixture.initial.copy(signerSha256 = signer)
        fixture.reader.artifacts[File(state.patchedPath).absolutePath] = RootArtifactState(
            state.patchedPath, PACKAGE, state.versionName, state.versionCode, signer, state.patchedSha256
        )
        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))
        assertIs<RootMountResult.RecoveredToPreviousMount>(result, "$result")
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(state.signerSha256, fixture.store.committed?.signerSha256)
        assertTrue(fixture.installer.replaceCalls.isEmpty())
    }

    @Test
    fun `soft reboot cannot excuse foreign signer or changed bytes`() = runBlocking {
        for (change in listOf("foreign", "stock", "patch", "path")) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.committed = state
            val signer = testSha256("patch signer")
            fixture.reader.state = fixture.initial.copy(
                signerSha256 = if (change == "foreign") testSha256("foreign") else signer,
                baseSha256 = if (change == "stock") testSha256("update") else state.stockSha256,
                basePath = if (change == "path") "/data/app/new/base.apk" else state.stockPath
            )
            fixture.reader.artifacts[File(state.patchedPath).absolutePath] = RootArtifactState(
                state.patchedPath, PACKAGE, state.versionName, state.versionCode, signer,
                if (change == "patch") testSha256("replacement") else state.patchedSha256
            )
            val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECONCILE))
            assertIs<RootMountResult.RequiresRepatch>(result, change)
            assertEquals(0, fixture.verifier.mountCalls)
        }
    }

    @Test
    fun `manual mount retries a stale repatch status when stock identity still matches`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial).copy(active = false, status = "REPATCH_REQUIRED")
        fixture.store.committed = previous
        fixture.module.snapshotHash = previous.patchedSha256
        fixture.reader.state = fixture.initial.copy(launcherResolvable = false)

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertEquals(true, fixture.store.committed?.active)
        assertEquals(emptyList(), fixture.installer.replaceCalls)
    }

    @Test
    fun `unmount does not restart after recovery already leaves verified stock`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v1.apk",
                packageName = PACKAGE,
                versionName = "1",
                versionCode = 1,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v1")
            )
        )
        fixture.reader.state = fixture.rawState(3, "stock-3")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.UNMOUNT)
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.lock.releaseCalls)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
    }

    @Test
    fun `permanent unmount finishes module removal after updated stock recovery`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v1.apk",
                packageName = PACKAGE,
                versionName = "1",
                versionCode = 1,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v1")
            )
        )
        fixture.reader.state = fixture.rawState(3, "stock-3")
        fixture.module.snapshotHash = previous.patchedSha256

        val result = fixture.coordinator.execute(
            RootMountRequest(
                packageName = PACKAGE,
                operation = RootMountOperation.UNMOUNT,
                removeModuleAfterUnmount = true
            )
        )

        assertIs<RootMountResult.Success>(result)
        assertEquals(2, fixture.lock.releaseCalls)
        assertEquals(1, fixture.module.removeCalls)
        assertEquals(null, fixture.store.committed)
    }

    @Test
    fun `interrupted recovery retains a newer same signer stock update`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v1.apk",
                packageName = PACKAGE,
                versionName = "1",
                versionCode = 1,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v1")
            )
        )
        fixture.reader.state = fixture.rawState(3, "stock-3")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertEquals(null, fixture.store.active)
        assertEquals(false, fixture.store.committed?.active)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
        assertTrue(fixture.module.disabled)
    }

    @Test
    fun `interrupted recovery retains a newer same signer split stock update`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v1.apk",
                packageName = PACKAGE,
                versionName = "1",
                versionCode = 1,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v1")
            )
        )
        fixture.reader.state = fixture.rawState(3, "stock-3").copy(
            splitPaths = listOf("/data/app/$PACKAGE/split_config.en.apk"),
            splitSha256 = mapOf("/data/app/$PACKAGE/split_config.en.apk" to testSha256("en"))
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
        assertTrue(fixture.module.disabled)
    }

    @Test
    fun `interrupted recovery rejects an external update with an unsafe split path`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v1.apk",
                packageName = PACKAGE,
                versionName = "1",
                versionCode = 1,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v1")
            )
        )
        fixture.reader.state = fixture.rawState(3, "stock-3").copy(
            splitPaths = listOf("/data/app/$PACKAGE/../untrusted.apk")
        )
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToPreviousMount>(result)
        assertEquals(1, fixture.installer.backupRestoreCalls)
    }

    @Test
    fun `interrupted recovery retains an update below the requested replacement`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v4.apk",
                packageName = PACKAGE,
                versionName = "4",
                versionCode = 4,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v4")
            )
        )
        fixture.reader.state = fixture.rawState(3, "stock-3")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
    }

    @Test
    fun `interrupted recovery does not mistake transaction installed stock for an external update`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val requested = fixture.rawState(3, "stock-3")
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v3.apk",
                packageName = PACKAGE,
                versionName = requested.versionName,
                versionCode = requireNotNull(requested.versionCode),
                signerSha256 = requested.signerSha256,
                sha256 = requireNotNull(requested.baseSha256)
            )
        )
        fixture.reader.state = requested
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToPreviousMount>(result)
        assertEquals(1, fixture.installer.backupRestoreCalls)
    }

    @Test
    fun `corrupt journal recovery retains a newer same signer stock update`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.corruptActive = true
        fixture.reader.state = fixture.rawState(3, "stock-3")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertFalse(fixture.store.corruptActive)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
    }

    @Test
    fun `caller cancellation cannot interrupt corrupt journal recovery`() = runBlocking {
        val fixture = Fixture()
        fixture.store.corruptActive = true
        lateinit var executionJob: Job
        fixture.verifier.onRemove = {
            executionJob.cancel(CancellationException("caller cancelled corrupt journal recovery"))
            yield()
        }

        val execution = async {
            executionJob = requireNotNull(coroutineContext[Job])
            fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))
        }

        assertFailsWith<CancellationException> { execution.await() }
        assertTrue(fixture.verifier.removeCalls > 0)
        assertTrue(fixture.module.disabled)
        assertFalse(fixture.store.corruptActive)
    }

    @Test
    fun `corrupt journal recovery verifies stock in a restarted target process`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.corruptActive = true
        fixture.reader.stopResults.addAll(listOf(true, false))
        fixture.reader.runningResults.addAll(
            listOf(listOf(2468), listOf(2468), listOf(2468))
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertEquals(2, fixture.verifier.stockProcessVerifyCalls)
        assertEquals(
            listOf(listOf(2468), listOf(2468)),
            fixture.verifier.verifiedStockProcessPids
        )
        assertFalse(fixture.store.corruptActive)
    }

    @Test
    fun `corrupt journal recovery fails closed when restarted process still sees a stale mount`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.corruptActive = true
        fixture.reader.stopResults.addAll(listOf(true, false))
        fixture.reader.running = listOf(1357)
        fixture.verifier.stockProcessVerifyFailure = IllegalStateException("target process kept stale mount")

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Failure>(result)
        assertEquals(1, fixture.verifier.stockProcessVerifyCalls)
        assertTrue(fixture.store.corruptActive)
        assertEquals("REPAIR_REQUIRED", fixture.store.committed?.status)
    }

    @Test
    fun `recovery never trusts a newer package signed by someone else`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial,
            previous
        ).copy(
            stockArtifact = RootArtifactState(
                path = "/cache/requested-v1.apk",
                packageName = PACKAGE,
                versionName = "1",
                versionCode = 1,
                signerSha256 = fixture.initial.signerSha256,
                sha256 = testSha256("requested-v1")
            )
        )
        fixture.reader.state = fixture.rawState(3, "foreign-stock").copy(
            signerSha256 = testSha256("foreign-signer")
        )

        val result = fixture.coordinator.execute(
            fixture.request(RootMountOperation.RECOVER)
        )

        assertIs<RootMountResult.Failure>(result)
        assertEquals(1, fixture.installer.backupRestoreCalls)
        assertTrue(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `automatic recovery refuses a corrupt journal with no Android user`() = runBlocking {
        val fixture = Fixture()
        fixture.store.corruptActive = true

        val result = fixture.coordinator.recoverIncompleteTransactions(userId = 0)[PACKAGE]

        assertIs<RootMountResult.Failure>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertTrue(fixture.store.diagnostics.single().contains("no trustworthy Android user"))
    }

    @Test
    fun `automatic recovery reports one package read failure instead of throwing`() = runBlocking {
        val fixture = Fixture()
        fixture.store.active = journal(RootMountPhase.PREPARING, fixture.initial)
        fixture.store.readActiveFailure = IllegalStateException("active journal read failed")

        val result = fixture.coordinator.recoverIncompleteTransactions(userId = 0)[PACKAGE]

        val failure = assertIs<RootMountResult.Failure>(result)
        assertTrue(failure.message.contains("active journal read failed"))
        assertTrue(fixture.store.diagnostics.any { it.contains("Incomplete transaction scan failed") })
    }

    @Test
    fun `automatic recovery reports an invalid transaction package`() = runBlocking {
        val fixture = Fixture()
        val invalidPackage = "invalid"
        fixture.store.incompletePackages = listOf(invalidPackage)
        fixture.store.active = journal(RootMountPhase.PREPARING, fixture.initial)
            .copy(packageName = invalidPackage)

        val result = fixture.coordinator.recoverIncompleteTransactions(userId = 0)[invalidPackage]

        val failure = assertIs<RootMountResult.Failure>(result)
        assertTrue(failure.message.contains("Invalid package name"))
        assertTrue(fixture.store.diagnostics.any { it.contains("Incomplete transaction scan failed") })
    }

    @Test
    fun `automatic recovery leaves another Android user transaction untouched`() = runBlocking {
        val fixture = Fixture()
        fixture.store.active = journal(
            RootMountPhase.INSTALLING_STOCK,
            fixture.initial.copy(userId = 10)
        )

        val results = fixture.coordinator.recoverIncompleteTransactions(userId = 0)

        assertTrue(results.isEmpty())
        assertTrue(fixture.store.active != null)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.installer.backupRestoreCalls)
    }

    @Test
    fun `committed reconciliation cannot bypass unknown user journal refusal`() = runBlocking {
        val fixture = Fixture()
        fixture.store.corruptActive = true
        fixture.scheduler.tracked += PACKAGE

        val recovery = fixture.coordinator.recoverIncompleteTransactions(userId = 0)[PACKAGE]
        val reconciliation = fixture.coordinator.reconcileCommittedTransactions(userId = 0)[PACKAGE]

        assertIs<RootMountResult.Failure>(recovery)
        assertIs<RootMountResult.Failure>(reconciliation)
        assertTrue(fixture.store.activeExists(PACKAGE))
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertFalse(fixture.module.disabled)
    }

    @Test
    fun `invalid committed state cannot authorize corrupt journal recovery`() = runBlocking {
        val fixture = Fixture()
        fixture.store.corruptActive = true
        fixture.store.committed = committed(fixture.initial).copy(stockPath = "relative/base.apk")

        val result = fixture.coordinator.recoverIncompleteTransactions(userId = 0)[PACKAGE]

        assertIs<RootMountResult.Failure>(result)
        assertTrue(fixture.store.activeExists(PACKAGE))
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.installer.backupRestoreCalls)
        assertFalse(fixture.module.disabled)
    }

    @Test
    fun `recovery cannot report stock while a foreign mount remains`() = runBlocking {
        val fixture = Fixture()
        fixture.store.active = journal(RootMountPhase.INSTALLING_STOCK, fixture.initial)
        fixture.verifier.clearFailure = IllegalStateException("foreign mount remains")

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertIs<RootMountResult.Failure>(result)
        assertTrue(result.message.contains("automatic recovery failed"))
        assertTrue(fixture.store.active != null)
    }

    @Test
    fun `rollback remounts only a build compatible with restored stock`() = runBlocking {
        val compatible = Fixture()
        val previous = committed(compatible.initial)
        compatible.store.committed = previous
        compatible.store.active = journal(RootMountPhase.INSTALLING_STOCK, compatible.initial, previous)
        compatible.installer.onBackupRestore = { compatible.reader.state = compatible.initial }

        val restored = compatible.coordinator.execute(compatible.request(RootMountOperation.RECOVER))

        assertIs<RootMountResult.RecoveredToPreviousMount>(restored)
        assertEquals(2, compatible.verifier.verifyCalls)
        assertTrue(compatible.reader.stopChecks >= 2)

        val incompatible = Fixture()
        val stale = committed(incompatible.initial).copy(stockSha256 = testSha256("different-stock"))
        incompatible.store.committed = stale
        incompatible.store.active = journal(RootMountPhase.INSTALLING_STOCK, incompatible.initial, stale)
        incompatible.installer.onBackupRestore = { incompatible.reader.state = incompatible.initial }

        val leftStock = incompatible.coordinator.execute(incompatible.request(RootMountOperation.RECOVER))

        assertIs<RootMountResult.RecoveredToStock>(leftStock)
        assertEquals(0, incompatible.verifier.verifyCalls)
    }

    @Test
    fun `failed previous-mount verification is cleaned back to proven stock`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(RootMountPhase.INSTALLING_STOCK, fixture.initial, previous)
        fixture.installer.onBackupRestore = { fixture.reader.state = fixture.initial }
        fixture.verifier.verifyFailure = IllegalStateException("restored payload hash mismatch")

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertTrue(fixture.verifier.removeCalls >= 2)
        assertEquals(false, fixture.store.committed?.active)
    }

    @Test
    fun `external exact match remounts while mismatch and removal remain stock`() = runBlocking {
        val exact = Fixture()
        exact.store.committed = committed(exact.initial)
        assertIs<RootMountResult.Success>(
            exact.coordinator.execute(exact.request(RootMountOperation.RECONCILE))
        )
        assertEquals(2, exact.verifier.verifyCalls)
        assertEquals(1, exact.module.enableCalls)

        val movedPath = Fixture(
            initial = defaultState().copy(basePath = "/data/app/new/$PACKAGE/base.apk")
        )
        movedPath.store.committed = committed(defaultState())
        assertIs<RootMountResult.Success>(
            movedPath.coordinator.execute(movedPath.request(RootMountOperation.RECONCILE))
        )
        assertEquals("/data/app/new/$PACKAGE/base.apk", movedPath.module.updatedStates.single().stockPath)
        assertEquals("/data/app/new/$PACKAGE/base.apk", movedPath.store.committed?.stockPath)
        val verifyingJournal = movedPath.store.activeWrites.single { it.phase == RootMountPhase.VERIFYING }
        assertEquals(true, verifyingJournal.moduleMutationStarted)
        assertEquals(false, verifyingJournal.moduleRestoreRequired)
        assertEquals("/data/app/new/$PACKAGE/base.apk", verifyingJournal.expectedPackageState?.basePath)
        assertEquals("MODULE_STATE_RETARGET_PENDING", verifyingJournal.status)

        val failedRetarget = Fixture(
            initial = defaultState().copy(basePath = "/data/app/new/$PACKAGE/base.apk")
        )
        failedRetarget.store.committed = committed(defaultState())
        failedRetarget.verifier.verifyFailure = IllegalStateException("retargeted mount verification failed")
        val retargetFailure = assertIs<RootMountResult.Failure>(
            failedRetarget.coordinator.execute(failedRetarget.request(RootMountOperation.RECONCILE))
        )
        assertEquals(RootMountPhase.VERIFYING, retargetFailure.phase)
        assertEquals(RootRecoveryState.STOCK, retargetFailure.recoveryState)
        assertEquals("/data/app/new/$PACKAGE/base.apk", failedRetarget.store.committed?.stockPath)
        assertEquals(false, failedRetarget.store.committed?.active)
        assertEquals("/data/app/new/$PACKAGE/base.apk", failedRetarget.module.updatedStates.last().stockPath)

        val mismatch = Fixture(initial = defaultState().copy(versionCode = 3, versionName = "3"))
        mismatch.store.committed = committed(defaultState())
        assertIs<RootMountResult.RequiresRepatch>(
            mismatch.coordinator.execute(mismatch.request(RootMountOperation.RECONCILE))
        )
        assertEquals(0, mismatch.verifier.verifyCalls)
        assertTrue(mismatch.module.disabled)

        val removal = Fixture(
            initial = defaultState().copy(installed = false, basePath = null, baseSha256 = null)
        )
        removal.store.committed = committed(defaultState())
        assertIs<RootMountResult.Success>(
            removal.coordinator.execute(removal.request(RootMountOperation.RECONCILE))
        )
        assertEquals(0, removal.installer.replaceCalls.size)
        assertEquals(0, removal.installer.backupRestoreCalls)
        assertEquals("INACTIVE", removal.store.committed?.status)
        assertTrue(removal.module.disabled)
    }

    @Test
    fun `startup scan re-enables an already mounted committed module`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(listOf(false), fixture.module.enableRepairPayloads)
        assertEquals(1, fixture.module.cleanupCommittedSnapshotCalls)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(1, fixture.lock.releaseCalls)
    }

    private fun Fixture.withRedirect(
        state: RootCommittedState,
        payload: String = state.patchedPath,
        failedListings: Int = 0,
        staleTarget: String? = null
    ): RootMountTransactionCoordinator {
        val gateway = object : RootShellGateway {
            var failures = failedListings
            override suspend fun run(command: String): RootCommandResult {
                val output = when {
                    command.startsWith("for nm in") -> listOf("/data/adb/modules/nomount/bin/nm 22 (605)")
                    command.endsWith(" rule list") -> {
                        if (failures > 0) {
                            failures--
                            return RootCommandResult(1, emptyList(), listOf("listing unavailable"))
                        }
                        listOfNotNull(
                            "${state.stockPath} -> $payload [UID: 0-4294967295 excl 1000]",
                            staleTarget?.let { "$it -> /other.apk" }
                        )
                    }
                    command == "cat /proc/self/mountinfo" && staleTarget != null -> listOf(
                        ROOT_MOUNT,
                        "42 1 8:1 ${state.patchedPath} $staleTarget ro - ext4 /dev/block/test ro"
                    )
                    else -> return shell.run(command)
                }
                return RootCommandResult(0, output, emptyList())
            }
        }
        val realVerifier = RootMountVerifier(gateway, MountTableReader(gateway), reader, RootMountNamespaces(gateway))
        return RootMountTransactionCoordinator(gateway, reader, realVerifier, store, module, installer, lock, scheduler)
    }

    @Test
    fun `a repeated split in one observation cannot trigger bind repair`() = runBlocking {
        for (target in listOf(null, PACKAGE)) {
            val fixture = Fixture(splitState())
            val state = committed(fixture.initial)
            fixture.store.committed = state
            fixture.reader.running = listOf(2468)
            val mounted = fixture.initial.copy(baseSha256 = state.patchedSha256)
            var reads = 0
            val reader = object : PackageStateReader by fixture.reader {
                override suspend fun read(packageName: String, userId: Int): RootPackageState =
                    if (++reads == 1) mounted.copy(splitPaths = mounted.splitPaths + mounted.splitPaths.first())
                    else mounted
            }
            val gateway = object : RootShellGateway {
                override suspend fun run(command: String): RootCommandResult {
                    val rows = when {
                        command == "cat /proc/self/mountinfo" -> listOf(
                            ROOT_MOUNT,
                            "42 1 8:1 ${state.patchedPath} ${state.stockPath} ro - ext4 /dev/block/test ro"
                        )
                        command.startsWith("stat -c ") -> listOf("1:42")
                        else -> return fixture.shell.run(command)
                    }
                    return RootCommandResult(0, rows, emptyList())
                }
            }
            val verifier = RootMountVerifier(gateway, MountTableReader(gateway), reader, RootMountNamespaces(gateway))
            val coordinator = RootMountTransactionCoordinator(
                gateway, reader, verifier, fixture.store, fixture.module, fixture.installer, fixture.lock, fixture.scheduler
            )

            val first = coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertTrue(fixture.shell.commands.none { "force-stop" in it }, "Unexpected stop: $first")
            assertIs<RootMountResult.Busy>(first)
            assertEquals(2, reads)
            val retry = coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertFalse(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
            assertEquals(3, reads)
            assertTrue(fixture.shell.commands.none { "force-stop" in it || "preflight_stable=" in it })
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertEquals(state, fixture.store.committed)
            assertTrue(fixture.store.diagnostics.none { "Repaired committed mount" in it })
        }
    }

    @Test
    fun `a retried rule listing cannot turn a healthy redirect into a namespace repair`() = runBlocking {
        for (pending in listOf(false, true)) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.committed = state
            fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
            fixture.reader.running = listOf(2468)
            fixture.store.pendingBootStop = pending
            val coordinator = fixture.withRedirect(state, failedListings = 1)

            val result = coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

            assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
            if (pending) assertIs<RootMountResult.Busy>(result)
            else assertFalse(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
            assertEquals(pending, fixture.store.pendingBootStop)
        }
    }

    @Test
    fun `a failed user query defers reconciliation without stopping playback`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
        fixture.reader.running = listOf(2468)
        fixture.reader.failNextUserQuery = true
        val coordinator = fixture.withRedirect(state)

        val result = coordinator.reconcileCommittedTransactions(0)[PACKAGE]
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
        assertIs<RootMountResult.Busy>(result)
        assertFalse(fixture.store.activeExists(PACKAGE))
        val retry = coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
    }

    @Test
    fun `an inconclusive process check leaves the boot stop pending for retry`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
        fixture.store.pendingBootStop = true
        fixture.reader.failNextProcessQuery = true
        val coordinator = fixture.withRedirect(state)

        assertIs<RootMountResult.Busy>(coordinator.reconcileCommittedTransactions(0)[PACKAGE])
        assertTrue(fixture.store.pendingBootStop)
        assertTrue(fixture.module.verifiedRedirects.isEmpty())
        assertIs<RootMountResult.Success>(coordinator.reconcileCommittedTransactions(0)[PACKAGE])
        assertFalse(fixture.store.pendingBootStop)
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
    }

    @Test
    fun `failed rule inspections do not justify tearing down the redirect`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
        val result = fixture.withRedirect(state, failedListings = 2).reconcileCommittedTransactions(0)[PACKAGE]
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
        assertIs<RootMountResult.Busy>(result)
        Unit
    }

    @Test
    fun `interrupted rollback checks the current APK before journaling or stopping`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        val interrupted = journal(RootMountPhase.REMOVING_OLD_MOUNTS, fixture.initial, previous)
        fixture.store.active = interrupted
        val moved = previous.copy(stockPath = "/data/app/moved/base.apk")
        fixture.reader.state = fixture.initial.copy(basePath = moved.stockPath)
        val coordinator = fixture.withRedirect(moved, "/other.apk")

        val result = coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
        assertTrue(moved.stockPath in assertIs<RootMountResult.Failure>(result).message)
        assertEquals(interrupted, fixture.store.active)
        assertEquals(previous, fixture.store.committed)
        assertFalse(fixture.module.disabled)
    }

    @Test
    fun `corrupt recovery preserves foreign redirects and explains the conflict`() = runBlocking {
        for (corruptJournal in listOf(true, false)) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.corruptActive = corruptJournal
            fixture.store.corruptCommitted = !corruptJournal
            if (corruptJournal) fixture.store.committed = state
            val stale = "/data/app/old/base.apk"
            val coordinator = fixture.withRedirect(state, staleTarget = stale)

            val result = coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

            assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
            val message = assertIs<RootMountResult.Failure>(result).message
            assertTrue(stale in message && "manager that created" in message)
            assertFalse(fixture.module.disabled)
            assertEquals(corruptJournal, fixture.store.corruptActive)
            assertEquals(!corruptJournal, fixture.store.corruptCommitted)
            if (corruptJournal) assertEquals(state, fixture.store.committed)
        }
    }

    @Test
    fun `a failed rollback marker cannot start stock fallback`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        val interrupted = journal(RootMountPhase.REMOVING_OLD_MOUNTS, fixture.initial, previous)
        fixture.store.active = interrupted
        fixture.store.committed = previous
        fixture.store.writeActiveFailureOnceWhen = { it.phase == RootMountPhase.ROLLING_BACK }

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertTrue(fixture.shell.commands.none { "force-stop" in it })
        assertTrue("journal write failed" in assertIs<RootMountResult.Failure>(result).message)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(interrupted, fixture.store.active)
        assertEquals(previous, fixture.store.committed)
        assertFalse(fixture.module.disabled)
    }

    @Test
    fun `an unreadable rule table cannot authorize rollback or stock fallback`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.active = journal(RootMountPhase.REMOVING_OLD_MOUNTS, fixture.initial, previous)
        fixture.store.committed = previous
        val coordinator = fixture.withRedirect(previous, failedListings = 1)

        val result = coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertTrue("listing unavailable" in assertIs<RootMountResult.Failure>(result).message)
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
        assertTrue(fixture.store.activeWrites.isEmpty())
        assertEquals(previous, fixture.store.committed)
        assertFalse(fixture.module.disabled)
    }

    @Test
    fun `stock fallback rechecks ownership before another stop or disable`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.store.active = journal(RootMountPhase.REMOVING_OLD_MOUNTS, fixture.initial, previous)
        fixture.verifier.onRemove = {
            fixture.verifier.conflictingTarget = previous.stockPath
            error("first cleanup failed")
        }

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECOVER))

        assertEquals(1, fixture.shell.commands.count { "force-stop" in it })
        assertEquals(1, fixture.verifier.removeCalls)
        assertTrue("conflicting NoMount" in assertIs<RootMountResult.Failure>(result).message)
        assertFalse(fixture.module.disabled)
        assertEquals(previous, fixture.store.committed)
        assertTrue(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `a conflicting redirect on a discovered old mount blocks preflight`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = state
        fixture.module.committedState = state
        val stale = "/data/app/old/base.apk"
        val coordinator = fixture.withRedirect(state, staleTarget = stale)

        val result = coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootMountPhase.PREPARING, failure.phase)
        assertTrue(stale in failure.message)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `completed mount cleanup checks ownership before retiring competing hooks`() = runBlocking {
        for (worker in listOf(false, true)) {
            for (moved in listOf(false, true)) {
                val fixture = Fixture()
                val state = committed(fixture.initial)
                val target = if (moved) state.copy(stockPath = "/data/app/moved/base.apk") else state
                fixture.reader.state = fixture.initial.copy(basePath = target.stockPath)
                val coordinator = fixture.withRedirect(target, "/other.apk")
                fixture.store.complete(
                    journal(RootMountPhase.COMPLETED, fixture.initial).copy(finalizeMountOnCompletion = true),
                    state
                )
                val retained = fixture.store.active
                var archived = false
                fixture.module.onCommitSnapshot = { archived = true }

                val result = if (worker) coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
                else coordinator.execute(fixture.request(RootMountOperation.RECOVER))

                assertFalse(archived)
                assertEquals(0, fixture.module.disableCompetingCalls)
                assertEquals(0, fixture.module.cleanupCommittedSnapshotCalls)
                assertEquals(retained, fixture.store.active)
                assertEquals(state, fixture.store.committed)
                assertTrue(target.stockPath in assertIs<RootMountResult.Failure>(result).message)
                assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
            }
        }
    }

    @Test
    fun `unavailable rule inspection leaves completed mount cleanup retryable`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.complete(
            journal(RootMountPhase.COMPLETED, fixture.initial).copy(finalizeMountOnCompletion = true),
            state
        )
        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
        val coordinator = fixture.withRedirect(state, failedListings = 1)

        assertIs<RootMountResult.Busy>(coordinator.reconcileCommittedTransactions(0)[PACKAGE])
        assertEquals(0, fixture.module.disableCompetingCalls)
        assertEquals(0, fixture.module.cleanupCommittedSnapshotCalls)
        assertTrue(fixture.store.activeExists(PACKAGE))
        assertIs<RootMountResult.Success>(coordinator.reconcileCommittedTransactions(0)[PACKAGE])
        assertEquals(1, fixture.module.disableCompetingCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `manual repatch retry reports the foreign redirect before comparing stock hashes`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "REPATCH_REQUIRED")
        fixture.store.committed = state
        fixture.reader.state = fixture.initial.copy(baseSha256 = testSha256("foreign"))
        val coordinator = fixture.withRedirect(state, "/other.apk")

        val result = coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertTrue("conflicting NoMount" in assertIs<RootMountResult.Failure>(result).message)
        assertEquals(state, fixture.store.committed)
        assertTrue(fixture.store.activeWrites.isEmpty())
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
    }

    @Test
    fun `a new owner before the first mount stop is not interrupted`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = state
        fixture.module.snapshotHash = state.patchedSha256

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY)) { phase ->
            if (phase == RootMountPhase.STOPPING_APP) fixture.reader.installedUsers = setOf(0, 10)
        }

        assertTrue(fixture.shell.commands.none { "force-stop" in it })
        assertIs<RootMountResult.Failure>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(state, fixture.store.committed)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `a new owner during application cannot pass mount verification`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = state
        fixture.module.snapshotHash = state.patchedSha256
        fixture.verifier.onMount = { fixture.reader.installedUsers = setOf(0, 10) }
        var stoppedOtherOwnerBeforeRollback = false

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY)) { phase ->
            if (phase == RootMountPhase.ROLLING_BACK) {
                stoppedOtherOwnerBeforeRollback = fixture.shell.commands.any { "force-stop --user 10" in it }
            }
        }

        assertEquals(1, fixture.verifier.mountCalls)
        assertIs<RootMountResult.Failure>(result)
        assertFalse(stoppedOtherOwnerBeforeRollback)
        assertTrue(fixture.module.verifiedRedirects.isEmpty())
        assertFalse(fixture.store.committed?.active == true)
        assertTrue(fixture.verifier.removeCalls > 1)
    }

    @Test
    fun `a changed owner while waiting for exit cannot finalize the mount`() = runBlocking {
        for (owners in listOf(emptySet(), setOf(0, 10))) {
            val fixture = Fixture()
            val state = committed(fixture.initial).copy(active = false, status = "STOCK")
            fixture.store.committed = state
            fixture.module.snapshotHash = state.patchedSha256
            fixture.verifier.onMount = {
                fixture.reader.onNextStopCheck = { fixture.reader.installedUsers = owners }
            }

            val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

            assertEquals(1, fixture.verifier.mountCalls)
            assertIs<RootMountResult.Failure>(result)
            assertTrue(fixture.module.verifiedRedirects.isEmpty())
            assertFalse(fixture.store.committed?.active == true)
        }
    }

    @Test
    fun `worker clears untouched journals then verifies the live redirect without remounting`() = runBlocking {
        for (phase in listOf(RootMountPhase.PREPARING, RootMountPhase.STOPPING_APP)) {
            for (target in listOf(null, PACKAGE)) {
                val fixture = Fixture()
                val state = committed(fixture.initial)
                fixture.store.committed = state
                fixture.store.active = journal(phase, fixture.initial, state)
                fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
                fixture.reader.running = listOf(2468)
                val coordinator = fixture.withRedirect(state)

                val result = coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]

                assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
                assertFalse(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
                assertFalse(fixture.store.activeExists(PACKAGE))
                assertEquals(listOf(true), fixture.module.verifiedRedirects)
                assertEquals(state, fixture.store.committed)
            }
        }
    }

    @Test
    fun `worker defers an untouched journal that cannot be cleared`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial, state)
        fixture.store.clearActiveFailure = IllegalStateException("read-only storage")

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertIs<RootMountResult.Busy>(result)
        assertTrue(fixture.store.activeExists(PACKAGE))
        assertTrue(fixture.shell.commands.none { "force-stop" in it })
    }

    @Test
    fun `same path redirect restoration records the activated transaction for this boot`() = runBlocking {
        for (target in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            val previous = committed(fixture.initial)
            fixture.store.committed = previous
            fixture.scheduler.tracked += PACKAGE
            fixture.verifier.transientVerifyFailures = 1
            fixture.verifier.rootVerifyFailure = IllegalStateException("root mount is missing")
            fixture.verifier.onMount = { fixture.verifier.redirected = true }

            val result = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]

            assertTrue(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
            assertEquals(1, fixture.verifier.mountCalls)
            assertEquals(previous.transactionId, fixture.store.committed?.transactionId)
            assertEquals(listOf(PACKAGE to previous.transactionId), fixture.store.activations)
            fixture.reader.running = listOf(2468)
            val scan = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertFalse(assertIs<RootMountResult.Success>(scan).automaticallyRemounted)
            assertEquals(1, fixture.store.activations.size)
        }
    }

    @Test
    fun `a vanished redirect during the final stop cannot certify activation`() = runBlocking {
        checkRedirectAtFinalStop(loseRule = true)
    }

    @Test
    fun `a changed payload during the final stop cannot certify activation`() = runBlocking {
        checkRedirectAtFinalStop(loseRule = false)
    }

    private suspend fun checkRedirectAtFinalStop(loseRule: Boolean) {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = state
        fixture.module.committedState = state
        fixture.store.pendingBootStop = true
        var installed = false
        var stopped = false
        val gateway = object : RootShellGateway {
            override suspend fun run(command: String): RootCommandResult {
                val output = when {
                    command.startsWith("for nm in") -> listOf("/data/adb/modules/nomount/bin/nm 22 (605)")
                    command.endsWith(" rule list") -> if (installed) {
                        listOf("${state.stockPath} -> ${state.patchedPath} [UID: 0-4294967295 excl 1000]")
                    } else emptyList()
                    " rule add " in command -> {
                        installed = true
                        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
                        fixture.reader.onNextStopCheck = {
                            stopped = true
                            if (loseRule) installed = false
                            else fixture.reader.state = fixture.initial.copy(baseSha256 = testSha256("changed"))
                        }
                        emptyList()
                    }
                    " rule del " in command -> {
                        installed = false
                        fixture.reader.state = fixture.initial
                        emptyList()
                    }
                    else -> return fixture.shell.run(command)
                }
                return RootCommandResult(0, output, emptyList())
            }
        }
        val verifier = RootMountVerifier(gateway, MountTableReader(gateway), fixture.reader, RootMountNamespaces(gateway))
        val coordinator = RootMountTransactionCoordinator(
            gateway, fixture.reader, verifier, fixture.store, fixture.module, fixture.installer, fixture.lock, fixture.scheduler
        )
        val result = coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertTrue(stopped, "The redirect was never installed: $result")
        assertIs<RootMountResult.Failure>(result)
        assertTrue(fixture.store.pendingBootStop)
        assertTrue(fixture.store.activations.isEmpty())
        assertTrue(fixture.module.verifiedRedirects.isEmpty())
        assertFalse(fixture.store.committed?.active == true)
    }

    @Test
    fun `a method switch during the final stop invalidates the redirect receipt`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = state
        fixture.module.committedState = state
        fixture.store.pendingBootStop = true
        fixture.verifier.onMount = {
            fixture.verifier.redirected = true
            fixture.reader.onNextStopCheck = { fixture.verifier.redirected = false }
        }
        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))
        assertIs<RootMountResult.Failure>(result)
        assertTrue(fixture.store.pendingBootStop)
        assertTrue(fixture.store.activations.isEmpty())
        assertTrue(fixture.module.verifiedRedirects.isEmpty())
    }

    @Test
    fun `only a verified redirect can leave a boot activation receipt`() = runBlocking {
        for (redirected in listOf(false, true)) {
            val fixture = Fixture()
            fixture.store.committed = committed(fixture.initial).copy(active = false, status = "STOCK")
            fixture.module.committedState = fixture.store.committed
            fixture.verifier.onMount = { fixture.verifier.redirected = redirected }
            if (redirected) fixture.verifier.verifyFailure = IllegalStateException("verification failed")

            val result = fixture.coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

            if (redirected) assertIs<RootMountResult.Failure>(result) else assertIs<RootMountResult.Success>(result)
            assertEquals(1, fixture.verifier.mountCalls)
            assertTrue(fixture.store.activations.isEmpty())
        }
    }

    @Test
    fun `a pending stop alone cannot certify a new redirect for boot`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial).copy(status = "MOUNTED_PENDING_APP_STOP")
        fixture.verifier.redirected = true

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertIs<RootMountResult.Success>(result)
        assertEquals(0, fixture.verifier.mountCalls)
        assertTrue(fixture.store.activations.isEmpty())
    }

    @Test
    fun `failed activation receipt hands off the verified redirect before unlocking`() = runBlocking {
        for (operation in listOf(RootMountOperation.RECONCILE, RootMountOperation.MOUNT_ONLY, RootMountOperation.RECOVER)) {
            val fixture = Fixture()
            val previous = committed(fixture.initial)
            fixture.store.committed = if (operation == RootMountOperation.MOUNT_ONLY) {
                previous.copy(active = false, status = "STOCK")
            } else previous
            fixture.module.committedState = fixture.store.committed
            if (operation == RootMountOperation.RECOVER) {
                fixture.store.active = journal(RootMountPhase.STOPPING_APP, fixture.initial, previous).copy(
                    phase = RootMountPhase.ROLLING_BACK,
                    rollbackFromPhase = RootMountPhase.STOPPING_APP,
                    mountMutationStarted = false
                )
            }
            fixture.store.checkpointFailure = "activation"
            fixture.verifier.onMount = { fixture.verifier.redirected = true }
            var atRelease: RootCommittedState? = null
            fixture.lock.onRelease = { atRelease = fixture.module.updatedStates.lastOrNull() }

            val result = fixture.coordinator.execute(fixture.request(operation))

            if (operation == RootMountOperation.RECOVER) assertIs<RootMountResult.RecoveredToPreviousMount>(result)
            else assertIs<RootMountResult.Success>(result)
            assertTrue(fixture.store.activations.isEmpty())
            assertEquals(1, fixture.verifier.mountCalls)
            val current = requireNotNull(fixture.store.committed)
            assertTrue(current.active)
            assertTrue(current.transactionId != previous.transactionId, "unchanged handoff after $operation")
            assertEquals(current, atRelease)
            assertEquals(previous.patchedSha256, current.patchedSha256)
            assertFalse(fixture.store.activeExists(PACKAGE))
            val stops = fixture.reader.stopChecks
            fixture.reader.running = listOf(2468)
            val next = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
            assertFalse(assertIs<RootMountResult.Success>(next).automaticallyRemounted)
            assertEquals(stops, fixture.reader.stopChecks)
            assertEquals(1, fixture.verifier.mountCalls)
        }
    }

    @Test
    fun `failed handoff state write keeps boot blocked until cleanup can publish it`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.module.committedState = previous
        fixture.store.checkpointFailure = "activation"
        fixture.module.updateStateFailureOnceWhen = { true }
        fixture.verifier.onMount = { fixture.verifier.redirected = true }

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECONCILE))

        assertTrue(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
        val pending = fixture.store.active
        assertEquals(RootMountPhase.COMPLETED, pending?.phase, "lost handoff obligation")
        assertEquals(fixture.store.committed, pending?.completionCommittedState)
        assertTrue(fixture.module.updatedStates.isEmpty())
        val stops = fixture.reader.stopChecks
        fixture.reader.running = listOf(2468)
        val retry = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(fixture.store.committed, fixture.module.updatedStates.single())
        assertTrue(fixture.store.committed?.transactionId != previous.transactionId)
        assertEquals(stops, fixture.reader.stopChecks)
        assertEquals(1, fixture.verifier.mountCalls)
    }

    @Test
    fun `a failed activation receipt cannot roll back a verified redirect`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.store.checkpointFailure = "activation"
        fixture.verifier.onMount = { fixture.verifier.redirected = true }

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECONCILE))

        assertTrue(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(true, fixture.store.committed?.active)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `overlapping startup and worker scans restore a missing redirect only once`() = runBlocking {
        for (startupFirst in listOf(true, false)) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.committed = state
            fixture.verifier.verifyFailure = IllegalStateException("missing redirect")
            fixture.verifier.rootVerifyFailure = fixture.verifier.verifyFailure
            fixture.verifier.onRemove = { fixture.reader.state = fixture.initial }
            fixture.verifier.onMount = {
                fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
                fixture.verifier.redirected = true
                fixture.verifier.verifyFailure = null
                fixture.verifier.rootVerifyFailure = null
            }
            suspend fun scan(startup: Boolean) = fixture.coordinator.reconcileCommittedTransactions(
                0, if (startup) null else PACKAGE
            )[PACKAGE]

            lateinit var queued: Deferred<RootMountResult?>
            var stopsAtRestore: Int? = null
            fixture.lock.onRelease = {
                if (fixture.verifier.redirected && stopsAtRestore == null) {
                    stopsAtRestore = fixture.reader.stopChecks
                    fixture.reader.running = listOf(2468)
                }
                // Queue the other scan at the first opportunity, before the mutex unlocks.
                if (fixture.lock.releaseCalls == 1) {
                    queued = async(start = CoroutineStart.UNDISPATCHED) { scan(!startupFirst) }
                }
            }

            val first = scan(startupFirst)
            val results = listOf(first, queued.await()).map { assertIs<RootMountResult.Success>(it) }
            assertEquals(1, results.count { it.automaticallyRemounted }, results.toString())
            assertEquals(1, fixture.verifier.removeCalls)
            assertEquals(1, fixture.verifier.mountCalls)
            assertEquals(listOf(PACKAGE to state.transactionId), fixture.store.activations)
            assertEquals(stopsAtRestore, fixture.reader.stopChecks)
            assertEquals(state, fixture.store.committed)
            assertFalse(fixture.store.activeExists(PACKAGE))
        }
    }

    @Test
    fun `cancelled full reconciliation releases the scan lock once`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.verifier.transientVerifyFailures = 1
        fixture.verifier.rootVerifyFailure = IllegalStateException("missing redirect")
        fixture.shell.cancelOnceOn = "force-stop"

        assertFailsWith<CancellationException> { fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE) }

        assertTrue(fixture.shell.commands.any { "force-stop" in it })
        assertEquals(0, fixture.verifier.removeCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(state, fixture.store.committed)
        assertEquals(1, fixture.lock.releaseCalls)
    }

    @Test
    fun `running apps with a verified NoMount redirect survive repeated reconciliation`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
        fixture.reader.running = listOf(2468, 2469)
        val coordinator = fixture.withRedirect(state)

        for (target in listOf(null, PACKAGE)) {
            val result = coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertFalse(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
        }
        assertEquals(0, fixture.reader.stopChecks)
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule add" in it || "rule del" in it })
        assertTrue(fixture.store.diagnostics.none { "Repaired committed mount" in it })
        assertEquals(listOf(true, true), fixture.module.verifiedRedirects)
        assertEquals(state, fixture.store.committed)
    }

    @Test
    fun `completed journal cleanup returns to redirect verification without stopping playback`() = runBlocking {
        for (target in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.complete(journal(RootMountPhase.COMPLETED, fixture.initial), state)
            fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
            fixture.reader.running = listOf(2468)
            val coordinator = fixture.withRedirect(state)

            val result = coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertFalse(fixture.store.activeExists(PACKAGE))
            assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
            assertFalse(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
            assertEquals(listOf(true), fixture.module.verifiedRedirects)
            assertEquals(state, fixture.store.committed)
        }
    }

    @Test
    fun `boot checkpoint IO failures defer the scan without losing the pending stop`() = runBlocking {
        for (failure in listOf("read", "ack")) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.committed = state
            fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
            val coordinator = fixture.withRedirect(state)
            fixture.store.pendingBootStop = true
            fixture.store.checkpointFailure = failure

            assertIs<RootMountResult.Busy>(coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE])
            assertTrue(fixture.store.pendingBootStop)
            assertTrue(fixture.module.verifiedRedirects.isEmpty())
            fixture.store.checkpointFailure = null
            assertIs<RootMountResult.Success>(coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE])
            assertFalse(fixture.store.pendingBootStop)
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
        }
    }

    @Test
    fun `unavailable package identity cannot invalidate a running redirect`() = runBlocking {
        for (missingVersion in listOf(true, false)) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.committed = state
            val installed = fixture.initial.copy(baseSha256 = state.patchedSha256)
            fixture.reader.state = if (missingVersion) installed.copy(versionCode = null) else installed.copy(signerSha256 = null)
            fixture.reader.running = listOf(2468)
            val coordinator = fixture.withRedirect(state)

            assertIs<RootMountResult.Busy>(coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE])
            assertEquals(state, fixture.store.committed)
            assertTrue(fixture.store.activeWrites.isEmpty())
            fixture.reader.state = installed
            assertIs<RootMountResult.Success>(coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE])
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
        }
    }

    @Test
    fun `verified bind namespaces do not prove a boot survivor exited`() = runBlocking {
        for (first in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            fixture.store.committed = committed(fixture.initial).copy(preferNoMount = true)
            fixture.store.pendingBootStop = true
            fixture.reader.running = listOf(2468)

            val pending = fixture.coordinator.reconcileCommittedTransactions(0, first)[PACKAGE]
            assertIs<RootMountResult.Busy>(pending)
            assertTrue(fixture.store.pendingBootStop)
            assertTrue(fixture.module.verifiedRedirects.isEmpty())
            assertEquals(0, fixture.module.enableCalls)
            assertTrue(fixture.verifier.verifiedProcessPids.contains(listOf(2468)))

            fixture.reader.running = emptyList()
            val retry = fixture.coordinator.reconcileCommittedTransactions(0, if (first == null) PACKAGE else null)
            assertFalse(assertIs<RootMountResult.Success>(retry[PACKAGE]).automaticallyRemounted)
            assertFalse(fixture.store.pendingBootStop)
            fixture.reader.running = listOf(3579)
            val resumed = fixture.coordinator.reconcileCommittedTransactions(0, first)[PACKAGE]
            assertFalse(assertIs<RootMountResult.Success>(resumed).automaticallyRemounted)
            assertTrue(fixture.verifier.verifiedProcessPids.contains(listOf(3579)))
            assertEquals(listOf(false, false), fixture.module.verifiedRedirects)
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertTrue(fixture.store.activations.isEmpty())
            assertEquals(0, fixture.verifier.mountCalls)
        }
    }

    @Test
    fun `a stale bind survivor waits for natural exit after boot`() = runBlocking {
        checkBootSurvivorWithStaleNamespace()
    }

    @Test
    fun `an unreadable boot checkpoint cannot authorize a process repair`() = runBlocking {
        checkBootSurvivorWithStaleNamespace(unreadable = true)
    }

    @Test
    fun `a pending survivor exiting during inspection does not need a repair`() = runBlocking {
        checkBootSurvivorWithStaleNamespace(exitsDuringCheck = true)
    }

    private suspend fun checkBootSurvivorWithStaleNamespace(
        unreadable: Boolean = false,
        exitsDuringCheck: Boolean = false
    ) {
        for (first in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            val state = committed(fixture.initial).copy(preferNoMount = first != null)
            fixture.store.committed = state
            fixture.store.pendingBootStop = true
            if (unreadable) fixture.store.checkpointFailure = "read"
            if (exitsDuringCheck) fixture.reader.runningResults.addLast(listOf(2468))
            else fixture.reader.running = listOf(2468)
            fixture.verifier.processVerifyFailure = IllegalStateException("survivor sees stock")

            val result = fixture.coordinator.reconcileCommittedTransactions(0, first)[PACKAGE]
            assertEquals(listOf(listOf(2468)), fixture.verifier.verifiedProcessPids)
            assertTrue(fixture.shell.commands.none { "force-stop" in it }, "boot survivor was stopped: $result")
            assertIs<RootMountResult.Busy>(result)
            assertTrue(fixture.store.pendingBootStop)
            assertEquals(state, fixture.store.committed)
            assertEquals(0, fixture.module.enableCalls)
            assertTrue(fixture.module.verifiedRedirects.isEmpty())

            fixture.store.checkpointFailure = null
            val retry = if (first == null) PACKAGE else null
            if (!exitsDuringCheck) {
                assertIs<RootMountResult.Busy>(fixture.coordinator.reconcileCommittedTransactions(0, retry)[PACKAGE])
                assertTrue(fixture.store.pendingBootStop)
            }
            fixture.reader.running = emptyList()
            val exited = fixture.coordinator.reconcileCommittedTransactions(0, retry)[PACKAGE]
            assertFalse(assertIs<RootMountResult.Success>(exited).automaticallyRemounted)
            assertFalse(fixture.store.pendingBootStop)
            fixture.verifier.processVerifyFailure = null
            fixture.reader.running = listOf(3579)
            val resumed = fixture.coordinator.reconcileCommittedTransactions(0, first)[PACKAGE]
            assertFalse(assertIs<RootMountResult.Success>(resumed).automaticallyRemounted)
            assertTrue(fixture.verifier.verifiedProcessPids.contains(listOf(3579)))
            assertEquals(listOf(false, false), fixture.module.verifiedRedirects)
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertTrue(fixture.store.activations.isEmpty())
            assertEquals(0, fixture.verifier.mountCalls)
            assertEquals(0, fixture.verifier.removeCalls)
        }
    }

    @Test
    fun `startup waits for boot survivor exit despite Zygote drift`() = runBlocking {
        checkBootSurvivorWithZygoteDrift(first = null)
    }

    @Test
    fun `targeted scan waits for boot survivor exit despite Zygote drift`() = runBlocking {
        checkBootSurvivorWithZygoteDrift(first = PACKAGE)
    }

    @Test
    fun `startup cannot repair Zygote drift with an unreadable checkpoint`() = runBlocking {
        checkBootSurvivorWithZygoteDrift(first = null, unreadable = true)
    }

    @Test
    fun `targeted scan cannot repair Zygote drift with an unreadable checkpoint`() = runBlocking {
        checkBootSurvivorWithZygoteDrift(first = PACKAGE, unreadable = true)
    }

    private suspend fun checkBootSurvivorWithZygoteDrift(first: String?, unreadable: Boolean = false) {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(preferNoMount = first != null)
        fixture.store.committed = state
        fixture.store.pendingBootStop = true
        if (unreadable) fixture.store.checkpointFailure = "read"
        fixture.reader.running = listOf(2468)
        val retry = if (first == null) PACKAGE else null

        suspend fun deferred(target: String?) {
            fixture.verifier.transientVerifyFailures = 1
            val result = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertTrue(fixture.shell.commands.none { "force-stop" in it }, "Zygote drift stopped boot survivor: $result")
            assertIs<RootMountResult.Busy>(result)
            assertTrue(fixture.store.pendingBootStop)
            assertEquals(state, fixture.store.committed)
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertEquals(0, fixture.verifier.mountCalls)
            assertEquals(0, fixture.module.enableCalls)
            assertTrue(fixture.module.verifiedRedirects.isEmpty())
        }

        deferred(first)
        assertEquals(1, fixture.verifier.rootVerifyCalls)
        assertEquals(0, fixture.verifier.processVerifyCalls)
        fixture.store.checkpointFailure = null
        deferred(retry)
        fixture.reader.failNextProcessQuery = true
        deferred(first)
        assertFalse(fixture.reader.failNextProcessQuery)
        fixture.reader.running = emptyList()
        fixture.store.checkpointFailure = "ack"
        deferred(retry)
        fixture.store.checkpointFailure = null
        fixture.verifier.transientVerifyFailures = 1
        val repaired = fixture.coordinator.reconcileCommittedTransactions(0, retry)[PACKAGE]
        assertTrue(assertIs<RootMountResult.Success>(repaired).automaticallyRemounted)
        assertFalse(fixture.store.pendingBootStop)
        assertEquals(2, fixture.shell.commands.count { "force-stop" in it })
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(listOf(false), fixture.module.verifiedRedirects)
        fixture.reader.running = listOf(3579)
        val resumed = fixture.coordinator.reconcileCommittedTransactions(0, first)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(resumed).automaticallyRemounted)
        assertTrue(fixture.verifier.verifiedProcessPids.contains(listOf(3579)))
        assertEquals(2, fixture.shell.commands.count { "force-stop" in it })
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(state, fixture.store.committed)
        assertTrue(fixture.store.activeWrites.isEmpty())
        assertTrue(fixture.store.activations.isEmpty())
    }

    @Test
    fun `bind checkpoint failures defer acknowledgement without remounting`() = runBlocking {
        for (failure in listOf("read", "ack")) {
            val fixture = Fixture()
            fixture.store.committed = committed(fixture.initial)
            fixture.store.pendingBootStop = true
            fixture.store.checkpointFailure = failure
            assertIs<RootMountResult.Busy>(fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE])
            assertTrue(fixture.store.pendingBootStop)
            assertTrue(fixture.module.verifiedRedirects.isEmpty())
            fixture.store.checkpointFailure = null
            assertIs<RootMountResult.Success>(fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE])
            assertFalse(fixture.store.pendingBootStop)
            assertEquals(0, fixture.reader.stopChecks)
            assertEquals(0, fixture.verifier.mountCalls)
        }
    }

    @Test
    fun `completed bind stop acknowledges boot recovery without a redirect activation`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial).copy(status = "MOUNTED_PENDING_APP_STOP")
        fixture.store.pendingBootStop = true
        assertIs<RootMountResult.Success>(fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE])
        assertEquals(1, fixture.reader.stopChecks)
        assertFalse(fixture.store.pendingBootStop)
        fixture.reader.running = listOf(3579)
        val retry = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
        assertEquals(1, fixture.reader.stopChecks)
        assertTrue(fixture.store.activations.isEmpty())
    }

    @Test
    fun `unfinished NoMount boot stop defers success until the app exits`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
        fixture.reader.running = listOf(2468)
        val coordinator = fixture.withRedirect(state)
        fixture.store.pendingBootStop = true

        assertIs<RootMountResult.Busy>(coordinator.reconcileCommittedTransactions(0)[PACKAGE])
        assertTrue(fixture.store.pendingBootStop)
        assertTrue(fixture.module.verifiedRedirects.isEmpty())
        fixture.reader.running = emptyList()
        assertIs<RootMountResult.Success>(coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE])
        assertFalse(fixture.store.pendingBootStop)
        fixture.reader.running = listOf(3579)
        val resumed = coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(resumed).automaticallyRemounted)
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule add" in it || "rule del" in it })
    }

    @Test
    fun `foreign redirects block remount before stopping the app`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(active = false, status = "STOCK")
        fixture.store.committed = state
        fixture.module.committedState = state
        val coordinator = fixture.withRedirect(state, "/other.apk")

        val result = coordinator.execute(fixture.request(RootMountOperation.MOUNT_ONLY))

        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it || "rule add" in it })
        val failure = assertIs<RootMountResult.Failure>(result)
        assertEquals(RootMountPhase.PREPARING, failure.phase)
        assertTrue(failure.message.contains("NoMount"))
        assertEquals(state, fixture.store.committed)
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `a failed redirect probe cannot justify repairing a verified bind`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.reader.running = listOf(2468)
        val noMount = RootNoMount(object : RootShellGateway {
            override suspend fun run(command: String): RootCommandResult =
                RootCommandResult(1, emptyList(), listOf("probe failed"))
        })
        fixture.verifier.verifyFailure = assertFailsWith<Exception> {
            noMount.verifiedRedirect(state.stockPath, state.patchedPath)
        }

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertTrue(fixture.shell.commands.none { "force-stop" in it })
        assertIs<RootMountResult.Busy>(result)
        assertEquals(0, fixture.verifier.mountCalls)
    }

    @Test fun `a thrown Zygote probe cannot trigger bind repair`() = checkBindProbe(false, "throw")
    @Test fun `a thrown process probe cannot trigger bind repair`() = checkBindProbe(true, "throw")
    @Test fun `invalid process IDs cannot trigger bind repair`() = checkBindProbe(true, "invalidPid")

    @Test fun `only completed namespace drift authorizes bind repair`() {
        for (process in listOf(false, true)) {
            checkBindProbe(process, "cancel")
            checkBindProbe(process, "failed")
            checkBindProbe(process, "drift")
        }
    }

    private fun checkBindProbe(process: Boolean, outcome: String) = runBlocking {
        for (target in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            val state = committed(fixture.initial).copy(preferNoMount = false)
            fixture.store.committed = state
            fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
            fixture.reader.running = listOf(if (outcome == "invalidPid") 1 else 2468)
            val probe = if (process) "target process namespace verification" else "Zygote namespace verification"
            var probes = 0
            val gateway = object : RootShellGateway {
                override suspend fun run(command: String): RootCommandResult {
                    val rows = when {
                        command == "cat /proc/self/mountinfo" -> listOf(
                            ROOT_MOUNT,
                            "42 1 8:1 ${state.patchedPath} ${state.stockPath} ro - ext4 /dev/test ro"
                        )
                        command.startsWith("stat -c ") -> listOf("1:42")
                        else -> return fixture.shell.run(command)
                    }
                    return RootCommandResult(0, rows, emptyList())
                }

                override suspend fun runIsolatedBounded(
                    command: String,
                    timeoutSeconds: Long,
                    operation: String
                ): RootCommandResult {
                    if (operation == probe && ++probes == 1) {
                        when (outcome) {
                            "throw" -> throw java.io.IOException("probe interrupted")
                            "cancel" -> throw CancellationException("cancelled probe")
                            "failed" -> return RootCommandResult(1, emptyList(), emptyList())
                            "drift" -> return RootCommandResult(42, emptyList(), emptyList())
                        }
                    }
                    return run(command)
                }
            }
            val verifier = RootMountVerifier(gateway, MountTableReader(gateway), fixture.reader, RootMountNamespaces(gateway))
            val coordinator = RootMountTransactionCoordinator(
                gateway, fixture.reader, verifier, fixture.store, fixture.module, fixture.installer, fixture.lock, fixture.scheduler
            )
            suspend fun scan() = coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            if (outcome == "cancel") {
                assertFailsWith<CancellationException> { scan() }
            } else {
                val result = scan()
                if (outcome == "drift") {
                    assertTrue(assertIs<RootMountResult.Success>(result, "$probe: $result").automaticallyRemounted)
                    assertTrue(fixture.shell.commands.any { "force-stop" in it })
                    assertTrue(fixture.shell.commands.any { "preflight_stable=" in it })
                    continue
                }
                assertTrue(fixture.shell.commands.none { "force-stop" in it }, "Unexpected stop after $probe: $outcome")
                assertIs<RootMountResult.Busy>(result)
            }
            assertEquals(if (outcome == "invalidPid") 0 else 1, probes)
            assertEquals(0, fixture.reader.stopChecks)
            assertEquals(0, fixture.module.enableCalls)
            assertEquals(state, fixture.store.committed)
            fixture.reader.running = listOf(2468)
            assertFalse(assertIs<RootMountResult.Success>(scan()).automaticallyRemounted)
            assertTrue(fixture.shell.commands.none { "force-stop" in it || "preflight_stable=" in it })
            assertTrue(fixture.store.activeWrites.isEmpty())
        }
    }

    @Test
    fun `mount table errors and namespace timeouts are not bind drift`() = runBlocking {
        for (failure in listOf(
            RootCommandException("Read mount table", RootCommandResult(1, emptyList(), emptyList())),
            IllegalStateException("namespace verification timed out", java.util.concurrent.TimeoutException()),
            java.util.concurrent.TimeoutException()
        )) {
            val fixture = Fixture()
            fixture.store.committed = committed(fixture.initial)
            fixture.reader.running = listOf(2468)
            fixture.verifier.verifyFailure = failure

            val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
            assertIs<RootMountResult.Busy>(result)
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertEquals(0, fixture.verifier.mountCalls)
        }
    }

    @Test
    fun `unavailable process snapshots do not justify bind namespace repair`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.reader.running = listOf(2468)
        fixture.reader.failNextProcessQuery = true

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertIs<RootMountResult.Busy>(result)
        assertEquals(0, fixture.verifier.mountCalls)
        assertEquals(0, fixture.reader.stopChecks)
        val retry = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
        assertEquals(2, fixture.verifier.processVerifyCalls)
        assertTrue(fixture.shell.commands.none { "force-stop" in it })
    }

    @Test
    fun `failed package reads cannot force reconciliation of a healthy redirect`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
        fixture.reader.running = listOf(2468)
        fixture.reader.readFailures = 2
        val coordinator = fixture.withRedirect(state)

        val result = coordinator.reconcileCommittedTransactions(0)[PACKAGE]
        assertIs<RootMountResult.Busy>(result)
        assertFalse(fixture.store.activeExists(PACKAGE))
        val retry = coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
    }

    @Test
    fun `package reconciliation leaves a healthy committed mount running`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.scheduler.tracked += PACKAGE
        fixture.reader.running = listOf(2468)

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertFalse(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(2, fixture.verifier.processVerifyCalls)
        assertEquals(listOf(listOf(2468), listOf(2468)), fixture.verifier.verifiedProcessPids)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(0, fixture.reader.stopChecks)
        assertTrue(fixture.shell.commands.none { it.contains("force-stop") })
    }

    @Test
    fun `package reconciliation repairs a stale running target process namespace`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.scheduler.tracked += PACKAGE
        fixture.reader.running = listOf(1357)
        fixture.verifier.processVerifyFailure = IllegalStateException("target process sees stale mount")

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertTrue(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
        assertEquals(1, fixture.verifier.processVerifyCalls)
        assertEquals(listOf(listOf(1357)), fixture.verifier.verifiedProcessPids)
        assertEquals(2, fixture.verifier.rootVerifyCalls)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(0, fixture.verifier.removeCalls)
        assertTrue(fixture.shell.commands.any { it.contains("force-stop --user 0") })
        assertTrue(fixture.store.diagnostics.any { it.contains("Repaired committed mount namespaces in place") })
    }

    private fun Fixture.bindWithDrift(oldPath: String) {
        store.committed = committed(initial)
        verifier.transientVerifyFailures = 1
        verifier.mounts += MountInfoEntry(
            mountId = 42,
            parentId = 1,
            root = RootPaths.moduleApk(PACKAGE),
            mountPoint = oldPath,
            options = setOf("ro"),
            fileSystem = "ext4",
            source = "/dev/block/test",
            superOptions = setOf("ro")
        )
    }

    @Test
    fun `bind repair checks discovered redirects before stopping the app`() = runBlocking {
        val stale = "/data/app/old/base.apk"
        for (target in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            fixture.bindWithDrift(stale)
            fixture.verifier.conflictingTarget = stale

            val result = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]

            assertEquals(1, fixture.verifier.rootVerifyCalls)
            assertTrue(fixture.shell.commands.none { "force-stop" in it })
            assertEquals(0, fixture.verifier.mountCalls)
            assertEquals(0, fixture.verifier.removeCalls)
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertTrue(stale in assertIs<RootMountResult.Failure>(result).message)
            assertEquals(committed(fixture.initial), fixture.store.committed)
        }
    }

    @Test
    fun `a failed ownership read defers bind repair before the first stop`() = runBlocking {
        val fixture = Fixture()
        fixture.bindWithDrift("/data/app/old/base.apk")
        fixture.verifier.ownershipFailure = RootCommandException(
            "Read NoMount rules", RootCommandResult(1, emptyList(), emptyList())
        )

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertTrue(fixture.shell.commands.none { "force-stop" in it })
        assertIs<RootMountResult.Busy>(result)
        assertEquals(0, fixture.verifier.mountCalls)
        assertTrue(fixture.store.activeWrites.isEmpty())
        fixture.verifier.ownershipFailure = null
        fixture.verifier.transientVerifyFailures = 1
        val retry = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertTrue(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(0, fixture.verifier.removeCalls)
    }

    @Test
    fun `bind repair rechecks old targets between stop and mutation`() = runBlocking {
        val stale = "/data/app/old/base.apk"
        val fixture = Fixture()
        fixture.bindWithDrift(stale)
        fixture.reader.onNextStopCheck = { fixture.verifier.conflictingTarget = stale }

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertEquals(0, fixture.verifier.mountCalls)
        assertEquals(1, fixture.shell.commands.count { "force-stop" in it })
        assertTrue(stale in assertIs<RootMountResult.Failure>(result).message)
        assertEquals(0, fixture.verifier.removeCalls)
        assertTrue(fixture.store.activeWrites.isEmpty())
    }

    @Test
    fun `bind repair checks discovered redirects again before the final stop`() = runBlocking {
        val stale = "/data/app/old/base.apk"
        val fixture = Fixture()
        fixture.bindWithDrift(stale)
        fixture.verifier.onMount = { fixture.verifier.conflictingTarget = stale }

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(1, fixture.shell.commands.count { "force-stop" in it })
        assertTrue(stale in assertIs<RootMountResult.Failure>(result).message)
        assertTrue(fixture.store.activeWrites.isEmpty())
        assertEquals(0, fixture.verifier.removeCalls)
    }

    @Test
    fun `pending mount completion checks discovered redirects before stopping the app`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(status = "MOUNTED_PENDING_APP_STOP")
        fixture.store.committed = state
        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
        val stale = "/data/app/old/base.apk"
        val coordinator = fixture.withRedirect(state, staleTarget = stale)

        val result = coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
        val message = assertIs<RootMountResult.Failure>(result).message
        assertTrue(stale in message && "manager that created" in message)
        assertEquals(state, fixture.store.committed)
        assertTrue(fixture.store.activeWrites.isEmpty())
    }

    @Test
    fun `inconclusive bind repair cannot skip the final stop on a healthy retry`() = runBlocking {
        for (target in listOf(null, PACKAGE)) {
            for (duringMount in listOf(true, false)) {
                val fixture = Fixture()
                val state = committed(fixture.initial)
                fixture.store.committed = state
                fixture.verifier.transientVerifyFailures = 1
                fixture.verifier.onMount = {
                    if (duringMount) {
                        val shell = object : RootShellGateway {
                            override suspend fun run(command: String) = RootCommandResult(43, emptyList(), emptyList())
                        }
                        RootMountNamespaces(shell).mount(it)
                    } else {
                        fixture.verifier.verifyFailure = RootCommandException(
                            "Inspect repaired bind", RootCommandResult(1, emptyList(), emptyList())
                        )
                    }
                }

                val first = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
                assertIs<RootMountResult.Busy>(first)
                assertEquals(1, fixture.reader.stopChecks)
                assertEquals(0, fixture.module.enableCalls)
                fixture.verifier.verifyFailure = null
                fixture.reader.running = listOf(2468)
                val retry = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
                assertEquals(2, fixture.reader.stopChecks)
                assertTrue(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
                assertEquals(state, fixture.store.committed)
                assertEquals(listOf(false), fixture.module.enableRepairPayloads)
                val next = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
                assertFalse(assertIs<RootMountResult.Success>(next).automaticallyRemounted)
                assertEquals(2, fixture.shell.commands.count { "force-stop" in it })
                assertEquals(1, fixture.verifier.mountCalls)
                assertEquals(0, fixture.verifier.removeCalls)
                assertTrue(fixture.store.activeWrites.isEmpty())
            }
        }
    }

    private suspend fun Fixture.cancelBindRepair(target: String?): RootCommittedState {
        val state = committed(initial)
        store.committed = state
        verifier.transientVerifyFailures = 1
        verifier.onMount = { throw CancellationException("interrupted bind repair") }
        assertFailsWith<CancellationException> { coordinator.reconcileCommittedTransactions(0, target) }
        assertEquals("MOUNTED_PENDING_APP_STOP", store.committed?.status)
        assertEquals(1, reader.stopChecks)
        reader.state = initial.copy(baseSha256 = state.patchedSha256)
        reader.running = listOf(2468)
        return state
    }

    @Test
    fun `a previous boot bind repair cannot interrupt a verified redirect`() = runBlocking {
        for (target in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            val state = fixture.cancelBindRepair(target)
            fixture.shell.bootId = NEXT_BOOT
            val coordinator = fixture.withRedirect(state)
            repeat(2) {
                val result = coordinator.reconcileCommittedTransactions(0, if (target == null) PACKAGE else null)[PACKAGE]
                assertEquals(1, fixture.reader.stopChecks, "$result")
                assertFalse(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
                assertEquals(state, fixture.store.committed)
            }
            assertEquals(1, fixture.shell.commands.count { "force-stop" in it })
            assertTrue(fixture.store.activations.isEmpty())
        }
    }

    @Test
    fun `a pending stop on the new boot still waits for natural exit`() = runBlocking {
        val fixture = Fixture()
        val state = fixture.cancelBindRepair(PACKAGE)
        fixture.shell.bootId = NEXT_BOOT
        fixture.store.pendingBootStop = true
        val coordinator = fixture.withRedirect(state)
        assertIs<RootMountResult.Busy>(coordinator.reconcileCommittedTransactions(0)[PACKAGE])
        assertTrue(fixture.store.pendingBootStop)
        fixture.reader.running = emptyList()
        val result = coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
        assertFalse(fixture.store.pendingBootStop)
        assertEquals(1, fixture.reader.stopChecks)
        assertEquals(state, fixture.store.committed)
    }

    @Test
    fun `a failed boot ID read cannot authorize a new bind repair`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.verifier.transientVerifyFailures = 1
        fixture.shell.bootId = null
        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertEquals(0, fixture.reader.stopChecks, "$result")
        assertIs<RootMountResult.Busy>(result)
        assertEquals(0, fixture.verifier.mountCalls)
        assertEquals(state, fixture.store.committed)
    }

    @Test
    fun `unreadable boot identity defers a pending bind stop until a same boot retry`() = runBlocking {
        val fixture = Fixture()
        val state = fixture.cancelBindRepair(null)
        val pending = fixture.store.committed
        for (id in listOf(null, "", NEXT_BOOT.dropLast(1))) {
            fixture.shell.bootId = id
            val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
            assertEquals(1, fixture.reader.stopChecks, "$result")
            assertIs<RootMountResult.Busy>(result)
            assertEquals(pending, fixture.store.committed)
        }
        fixture.shell.bootId = FIRST_BOOT
        val retry = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]
        assertTrue(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
        assertEquals(2, fixture.reader.stopChecks)
        assertEquals(state, fixture.store.committed)
    }

    @Test
    fun `cancelled namespace mutation leaves a durable stop for the next scan`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.verifier.transientVerifyFailures = 1
        var atMount: RootCommittedState? = null
        fixture.verifier.onMount = {
            atMount = fixture.store.committed
            throw CancellationException("cancelled after bind")
        }

        assertFailsWith<CancellationException> { fixture.coordinator.reconcileCommittedTransactions(0) }
        assertEquals(1, fixture.lock.releaseCalls)
        assertEquals(state.copy(status = "MOUNTED_PENDING_APP_STOP", pendingStopBootId = FIRST_BOOT), atMount)
        assertEquals(atMount, fixture.store.committed)
        val retry = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertTrue(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
        assertEquals(2, fixture.reader.stopChecks)
        assertEquals(state, fixture.store.committed)
        assertEquals(1, fixture.verifier.mountCalls)
    }

    @Test
    fun `bind repair requires a durable pending stop before mounting`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.verifier.transientVerifyFailures = 1
        fixture.store.checkpointFailure = "MOUNTED_PENDING_APP_STOP"

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertEquals(0, fixture.verifier.mountCalls)
        assertIs<RootMountResult.Busy>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(state, fixture.store.committed)
        assertTrue(fixture.store.activeWrites.isEmpty())
    }

    @Test
    fun `failed bind completion write never starts another mount`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.verifier.transientVerifyFailures = 1
        fixture.store.checkpointFailure = "MOUNTED"

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]
        assertIs<RootMountResult.Busy>(result)
        val pending = state.copy(status = "MOUNTED_PENDING_APP_STOP", pendingStopBootId = FIRST_BOOT)
        assertEquals(pending, fixture.store.committed)
        fixture.store.checkpointFailure = null
        assertIs<RootMountResult.Success>(fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE])
        assertEquals(state, fixture.store.committed)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(0, fixture.verifier.removeCalls)
    }

    @Test
    fun `repair of a bind fallback never adds a redirect over the live bind`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(preferNoMount = true)
        fixture.store.committed = state
        fixture.verifier.transientVerifyFailures = 1
        var requested: RootCommittedState? = null
        fixture.verifier.onMount = { requested = it }

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]
        assertIs<RootMountResult.Success>(result)
        assertEquals(state.copy(preferNoMount = false), requested)
        assertEquals(state, fixture.store.committed)
        assertTrue(fixture.store.activations.isEmpty())
    }

    @Test
    fun `a failed second preflight leaves no pending stop`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state
        fixture.verifier.transientVerifyFailures = 1
        fixture.reader.onNextStopCheck = {
            fixture.verifier.ownershipFailure = RootCommandException(
                "Read NoMount rules", RootCommandResult(1, emptyList(), emptyList())
            )
        }

        assertIs<RootMountResult.Busy>(fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE])
        assertEquals(state, fixture.store.committed)
        fixture.verifier.ownershipFailure = null
        val retry = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
        assertEquals(1, fixture.reader.stopChecks)
        assertEquals(0, fixture.verifier.mountCalls)
    }

    @Test
    fun `a namespace wrapper preflight failure cannot tear down a working root bind`() = runBlocking {
        for (target in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.committed = state
            fixture.verifier.transientVerifyFailures = 1
            fixture.verifier.onMount = {
                val shell = object : RootShellGateway {
                    override suspend fun run(command: String) = RootCommandResult(44, emptyList(), emptyList())
                }
                RootMountNamespaces(shell).mount(it)
            }
            val result = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertIs<RootMountResult.Busy>(result)
            assertEquals(state, fixture.store.committed)
            assertEquals(1, fixture.reader.stopChecks)
            assertEquals(0, fixture.verifier.removeCalls)
            assertTrue(fixture.store.activeWrites.isEmpty())
            assertEquals(0, fixture.module.enableCalls)

            val retry = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertFalse(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
            assertEquals(1, fixture.reader.stopChecks)
            assertEquals(1, fixture.verifier.mountCalls)
        }
    }

    @Test
    fun `failed bind repair after confirmed drift falls back to full reconciliation`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.verifier.transientVerifyFailures = 1
        fixture.shell.failOnceOn = "preflight_stable=0"
        fixture.verifier.onMount = { RootMountNamespaces(fixture.shell).mount(it) }

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertTrue(fixture.shell.commands.any { "preflight_stable=0" in it })
        assertTrue(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
        assertEquals(2, fixture.verifier.mountCalls)
        assertEquals(1, fixture.verifier.removeCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertTrue(fixture.store.diagnostics.any { "falling back to full reconciliation" in it })
    }

    @Test
    fun `package reconciliation repairs namespace drift without unmounting the committed mount`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.scheduler.tracked += PACKAGE
        fixture.verifier.transientVerifyFailures = 1

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertIs<RootMountResult.Success>(result)
        assertEquals(3, fixture.verifier.verifyCalls)
        assertEquals(2, fixture.verifier.rootVerifyCalls)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(0, fixture.verifier.removeCalls)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(listOf(false), fixture.module.enableRepairPayloads)
        assertTrue(fixture.shell.commands.any { it.contains("force-stop --user 0") })
        assertTrue(fixture.store.diagnostics.any { it.contains("Repaired committed mount namespaces in place") })
    }

    @Test
    fun `package reconciliation verifies a repeatedly reopened target process instead of deferring`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.scheduler.tracked += PACKAGE
        fixture.verifier.transientVerifyFailures = 1
        fixture.reader.stops = false
        fixture.reader.running = listOf(1234)

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(3, fixture.verifier.verifyCalls)
        assertEquals(2, fixture.verifier.processVerifyCalls)
        assertEquals(listOf(listOf(1234), listOf(1234)), fixture.verifier.verifiedProcessPids)
        assertEquals(0, fixture.verifier.removeCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(true, fixture.store.committed?.active)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertTrue(fixture.store.diagnostics.any { it.contains("Repaired committed mount namespaces in place") })
    }

    @Test
    fun `package reconciliation accepts a verified target restart after namespace repair`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.scheduler.tracked += PACKAGE
        fixture.verifier.transientVerifyFailures = 1
        fixture.reader.stopResults.addAll(listOf(true, false))
        fixture.reader.running = listOf(4321)

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(3, fixture.verifier.verifyCalls)
        assertEquals(2, fixture.verifier.processVerifyCalls)
        assertEquals(listOf(listOf(4321), listOf(4321)), fixture.verifier.verifiedProcessPids)
        assertEquals(0, fixture.verifier.removeCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(true, fixture.store.committed?.active)
        assertEquals("MOUNTED", fixture.store.committed?.status)
    }

    @Test
    fun `startup restores absent mounts without attempting namespace repair`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.verifier.transientVerifyFailures = 1
        fixture.verifier.rootVerifyFailure = IllegalStateException("root mount is missing")

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertTrue(assertIs<RootMountResult.Success>(result).automaticallyRemounted)
        assertEquals(1, fixture.verifier.rootVerifyCalls)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(listOf(true), fixture.module.enableRepairPayloads)
        assertTrue(fixture.store.diagnostics.any { it.contains("Committed mount is absent") })
        assertFalse(fixture.store.diagnostics.any { it.contains("Non-destructive committed mount repair") })
        assertFalse(fixture.store.activeExists(PACKAGE))
    }

    @Test
    fun `startup retries an empty diagnostic mount table after two clear reads`() = runBlocking {
        checkMissingBindInspection(null, emptyList())
    }

    @Test
    fun `targeted scan retries a damaged diagnostic mount table after two clear reads`() = runBlocking {
        checkMissingBindInspection(PACKAGE, listOf(ROOT_MOUNT, "truncated"))
    }

    @Test
    fun `cancelling the diagnostic mount read releases the scan lock`() = runBlocking {
        checkMissingBindInspection(PACKAGE, null)
    }

    private suspend fun checkMissingBindInspection(target: String?, diagnostic: List<String>?) {
        val fixture = Fixture()
        val state = committed(fixture.initial).copy(preferNoMount = false)
        fixture.store.committed = state
        fixture.reader.running = listOf(2468)
        var reads = 0
        val gateway = object : RootShellGateway {
            override suspend fun run(command: String): RootCommandResult {
                val rows = when {
                    command == "cat /proc/self/mountinfo" -> when (++reads) {
                        1, 2 -> listOf(ROOT_MOUNT)
                        3 -> diagnostic ?: throw CancellationException("cancelled mount read")
                        else -> listOf(
                            ROOT_MOUNT,
                            "42 1 8:1 ${state.patchedPath} ${state.stockPath} ro - ext4 /dev/test ro"
                        )
                    }
                    command.startsWith("stat -c ") -> listOf("1:42")
                    else -> return fixture.shell.run(command)
                }
                return RootCommandResult(0, rows, emptyList())
            }
        }
        val verifier = RootMountVerifier(gateway, MountTableReader(gateway), fixture.reader, RootMountNamespaces(gateway))
        val coordinator = RootMountTransactionCoordinator(
            gateway, fixture.reader, verifier, fixture.store, fixture.module, fixture.installer, fixture.lock, fixture.scheduler
        )
        if (diagnostic == null) {
            assertFailsWith<CancellationException> { coordinator.reconcileCommittedTransactions(0, target) }
        } else {
            val result = coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertEquals(RootMountPhase.VERIFYING, assertIs<RootMountResult.Busy>(result, "$result").phase)
        }
        assertEquals(3, reads)
        assertEquals(1, fixture.lock.releaseCalls)
        assertEquals(listOf(PACKAGE), fixture.scheduler.scheduledPackages)
        assertTrue(fixture.scheduler.stoppedPackages.isEmpty())
        assertTrue(fixture.store.diagnostics.none { "Startup reconciliation failed" in it })
        assertEquals(0, fixture.module.enableCalls)
        assertTrue(fixture.shell.commands.none { "umount " in it || "rule del" in it || "rule add" in it })

        fixture.reader.state = fixture.initial.copy(baseSha256 = state.patchedSha256)
        val retry = coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
        assertFalse(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
        assertEquals(4, reads)
        assertEquals(state, fixture.store.committed)
        assertTrue(fixture.store.activeWrites.isEmpty())
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "preflight_stable=" in it })
    }

    @Test
    fun `a missing mount waits for package identity before stopping the app`() = runBlocking {
        checkIdentityRetry(afterCleanup = false) { reader.state = initial.copy(versionCode = null) }
        checkIdentityRetry(afterCleanup = false) { reader.state = initial.copy(signerSha256 = null) }
    }

    @Test
    fun `a failed package read before reconciliation does not stop the app`() = runBlocking {
        checkIdentityRetry(afterCleanup = false) { reader.readFailures = 1 }
    }

    @Test
    fun `reconciliation checks a moved APK again before stopping the app`() = runBlocking {
        checkTargetChangeBeforeCleanup()
    }

    @Test
    fun `a moved APK for the remaining owner is checked at the stop boundary`() = runBlocking {
        checkTargetChangeBeforeCleanup(remainingOwner = true)
    }

    @Test
    fun `a competing redirect added after preflight blocks the first stop`() = runBlocking {
        checkTargetChangeBeforeCleanup(moved = false)
    }

    @Test
    fun `an unclaimed new target requires fresh transaction preparation`() = runBlocking {
        checkTargetChangeBeforeCleanup(conflict = false)
    }

    @Test
    fun `a moved target during the stop prevents cleanup on stale paths`() = runBlocking {
        checkTargetChangeBeforeCleanup(duringStop = true)
    }

    private suspend fun checkTargetChangeBeforeCleanup(
        remainingOwner: Boolean = false,
        moved: Boolean = true,
        conflict: Boolean = true,
        duringStop: Boolean = false
    ) {
        for (target in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.committed = state
            fixture.verifier.transientVerifyFailures = 1
            fixture.verifier.rootVerifyFailure = IllegalStateException("missing mount")
            if (remainingOwner) {
                fixture.reader.state = RootPackageState(PACKAGE, 0, installed = false)
                fixture.reader.installedUsers = setOf(10)
                fixture.shell.otherUserPaths = listOf(state.stockPath)
            }
            val path = if (moved) "/data/app/moved/base.apk" else state.stockPath
            val change = {
                if (remainingOwner) fixture.shell.otherUserPaths = listOf(path)
                else fixture.reader.state = fixture.initial.copy(basePath = path)
                if (conflict) fixture.verifier.conflictingTarget = path
            }
            if (duringStop) fixture.reader.onNextStopCheck = change
            else fixture.store.onStoppingApp = change

            val result = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]

            assertTrue(fixture.store.activeWrites.any { it.phase == RootMountPhase.STOPPING_APP })
            assertEquals(if (duringStop) 1 else 0, fixture.shell.commands.count { "force-stop" in it }, "$result")
            assertEquals(0, fixture.verifier.removeCalls)
            assertEquals(0, fixture.verifier.mountCalls)
            assertFalse(fixture.store.activeExists(PACKAGE))
            assertEquals(state, fixture.store.committed)
            assertFalse(fixture.module.disabled)
            if (conflict) assertTrue(path in assertIs<RootMountResult.Failure>(result).message)
            else assertIs<RootMountResult.Busy>(result)
        }
    }

    @Test
    fun `identity lost at the first reconciliation stop leaves the app running`() = runBlocking {
        val fixture = Fixture()
        val state = committed(fixture.initial)
        fixture.store.committed = state

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECONCILE)) { phase ->
            if (phase == RootMountPhase.STOPPING_APP) fixture.reader.state = fixture.initial.copy(signerSha256 = null)
        }

        assertIs<RootMountResult.Busy>(result)
        assertTrue(fixture.shell.commands.none { "force-stop" in it })
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(state, fixture.store.committed)
        assertEquals(0, fixture.verifier.removeCalls)
    }

    @Test
    fun `identity lost after mount cleanup cannot require repatching`() = runBlocking {
        checkIdentityRetry(afterCleanup = true) { reader.state = initial.copy(versionCode = null) }
        checkIdentityRetry(afterCleanup = true) { reader.state = initial.copy(signerSha256 = null) }
    }

    @Test
    fun `failed reads after mount cleanup defer without rollback`() = runBlocking {
        checkIdentityRetry(afterCleanup = true) { reader.readFailures = 1 }
        checkIdentityRetry(afterCleanup = true) { reader.failNextUserQuery = true }
    }

    private suspend fun checkIdentityRetry(afterCleanup: Boolean, loseIdentity: Fixture.() -> Unit) {
        for (target in listOf(null, PACKAGE)) {
            val fixture = Fixture()
            val state = committed(fixture.initial)
            fixture.store.committed = state
            fixture.scheduler.tracked += PACKAGE
            fixture.verifier.transientVerifyFailures = 2
            fixture.verifier.rootVerifyFailure = IllegalStateException("root mount is missing")
            if (afterCleanup) fixture.verifier.onRemove = { fixture.loseIdentity() } else fixture.loseIdentity()

            val result = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]

            assertIs<RootMountResult.Busy>(result)
            assertEquals(state, fixture.store.committed)
            assertFalse(fixture.store.activeExists(PACKAGE))
            assertFalse(fixture.module.disabled)
            assertTrue(fixture.scheduler.stoppedPackages.isEmpty())
            assertEquals(0, fixture.verifier.mountCalls)
            assertEquals(if (afterCleanup) 1 else 0, fixture.verifier.removeCalls)
            assertEquals(if (afterCleanup) 1 else 0, fixture.shell.commands.count { "force-stop" in it })
            if (!afterCleanup) assertTrue(fixture.store.activeWrites.isEmpty())

            fixture.reader.state = fixture.initial
            fixture.verifier.onRemove = null
            val retry = fixture.coordinator.reconcileCommittedTransactions(0, target)[PACKAGE]
            assertTrue(assertIs<RootMountResult.Success>(retry).automaticallyRemounted)
            assertEquals(1, fixture.verifier.mountCalls)
            assertEquals(true, fixture.store.committed?.active)
        }
    }

    @Test
    fun `a confirmed second owner still requires cleanup without local signer metadata`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.reader.installedUsers = setOf(0, 10)
        fixture.reader.state = fixture.initial.copy(signerSha256 = null)

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertIs<RootMountResult.RequiresRepatch>(result)
        assertEquals(1, fixture.verifier.removeCalls)
        assertTrue(fixture.module.disabled)
    }

    @Test
    fun `full reconciliation stays retryable when app reopens before mount changes`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.scheduler.tracked += PACKAGE
        fixture.verifier.transientVerifyFailures = 1
        fixture.verifier.rootVerifyFailure = IllegalStateException("root mount is missing")
        fixture.reader.stopResults.add(false)

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertIs<RootMountResult.Busy>(result)
        assertEquals(0, fixture.verifier.removeCalls)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(true, fixture.store.committed?.active)
        assertTrue(fixture.store.diagnostics.any { it.contains("before changing mounts") })
    }

    @Test
    fun `full reconciliation commits a verified mount when app reopens during mount`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.scheduler.tracked += PACKAGE
        fixture.verifier.transientVerifyFailures = 1
        fixture.verifier.rootVerifyFailure = IllegalStateException("root mount is missing")
        fixture.reader.stopResults.addAll(listOf(true, false, false))
        fixture.reader.running = listOf(5678)

        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.verifier.removeCalls)
        assertEquals(1, fixture.verifier.mountCalls)
        assertEquals(2, fixture.verifier.processVerifyCalls)
        assertEquals(listOf(listOf(5678), listOf(5678)), fixture.verifier.verifiedProcessPids)
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(true, fixture.store.committed?.active)
        assertEquals("MOUNTED", fixture.store.committed?.status)
        assertTrue(fixture.store.diagnostics.any { it.contains("restarted target process namespaces") })
    }

    @Test
    fun `startup scan continues after package lock release failure`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.lock.releaseFailure = IllegalStateException("release failed")

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertIs<RootMountResult.Success>(result)
        assertEquals(1, fixture.module.enableCalls)
        assertEquals(1, fixture.lock.releaseCalls)
        assertTrue(fixture.store.diagnostics.any { it.contains("Failed to release package lock cleanly") })
    }

    @Test
    fun `startup scan reports one package failure instead of throwing`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.module.enableFailure = IllegalStateException("module enable failed")

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        val failure = assertIs<RootMountResult.Failure>(result)
        assertTrue(failure.message.contains("module enable failed"))
        assertTrue(fixture.store.diagnostics.any { it.contains("Startup reconciliation failed") })
    }

    @Test
    fun `cleanup checks the APK still installed for another user before stopping it`() = runBlocking {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.reader.state = RootPackageState(PACKAGE, 0, installed = false)
        fixture.reader.installedUsers = setOf(10)
        val moved = previous.copy(stockPath = "/data/app/moved/base.apk")
        fixture.shell.otherUserPaths = listOf(moved.stockPath)
        val coordinator = fixture.withRedirect(moved, "/other.apk")

        val result = coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]

        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it })
        assertTrue(moved.stockPath in assertIs<RootMountResult.Failure>(result).message)
        assertEquals(previous, fixture.store.committed)
        assertFalse(fixture.module.disabled)
    }

    @Test
    fun `split only owner listing defers cleanup until the moved redirect can be checked`() = runBlocking {
        checkIncompleteOwnerPaths("split_en.apk", "split_fr.apk")
    }

    @Test
    fun `one named split cannot authorize stopping a remaining owner`() = runBlocking {
        checkIncompleteOwnerPaths("base.config.apk")
        checkIncompleteOwnerPaths("feature.apk")
    }

    private suspend fun checkIncompleteOwnerPaths(vararg splits: String) {
        val fixture = Fixture()
        val previous = committed(fixture.initial)
        fixture.store.committed = previous
        fixture.reader.state = RootPackageState(PACKAGE, 0, installed = false)
        fixture.reader.installedUsers = setOf(10)
        val moved = previous.copy(stockPath = "/data/app/moved/base.apk")
        val coordinator = fixture.withRedirect(moved, "/other.apk")
        fixture.shell.otherUserPaths = splits.map { "/data/app/moved/$it" }

        val first = coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertTrue(fixture.shell.commands.none { "force-stop" in it }, "Unexpected stop: $first")
        assertIs<RootMountResult.Busy>(first)
        fixture.shell.otherUserPaths += moved.stockPath
        val retry = coordinator.reconcileCommittedTransactions(0)[PACKAGE]
        assertTrue(moved.stockPath in assertIs<RootMountResult.Failure>(retry).message)
        assertTrue(fixture.shell.commands.none { "force-stop" in it || "rule del" in it || "umount " in it })
        assertTrue(fixture.store.activeWrites.isEmpty())
        assertEquals(previous, fixture.store.committed)
        assertFalse(fixture.module.disabled)
    }

    @Test
    fun `remaining user cleanup needs a readable current path and stops only that owner`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.reader.state = RootPackageState(PACKAGE, 0, installed = false)
        fixture.reader.installedUsers = setOf(10)

        val blocked = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertIs<RootMountResult.Busy>(blocked)
        assertTrue(fixture.shell.commands.none { "force-stop" in it })
        assertEquals(0, fixture.verifier.removeCalls)
        assertFalse(fixture.module.disabled)

        fixture.shell.otherUserPaths = listOf("/data/app/moved/base.apk")
        val result = fixture.coordinator.reconcileCommittedTransactions(0, PACKAGE)[PACKAGE]
        assertIs<RootMountResult.RequiresRepatch>(result)
        assertTrue(fixture.shell.commands.any { "force-stop --user 10" in it })
        assertTrue(fixture.shell.commands.none { "force-stop --user 0" in it })
        assertEquals(1, fixture.verifier.removeCalls)
        assertTrue(fixture.module.disabled)
    }

    @Test
    fun `startup scan removes a committed mount when another Android user has the package`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial)
        fixture.reader.installedUsers = setOf(0, 10)

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertIs<RootMountResult.RequiresRepatch>(result)
        assertEquals(1, fixture.verifier.removeCalls)
        assertTrue(fixture.module.disabled)
        assertTrue(fixture.shell.commands.any { it.contains("force-stop --user 0") })
        assertTrue(fixture.shell.commands.any { it.contains("force-stop --user 10") })
        assertEquals(false, fixture.store.committed?.active)
        assertEquals("REPATCH_REQUIRED", fixture.store.committed?.status)
        assertEquals(listOf(PACKAGE), fixture.scheduler.stoppedPackages)
    }

    @Test
    fun `startup scan fails closed when committed state is unreadable`() = runBlocking {
        val fixture = Fixture()
        fixture.store.corruptCommitted = true

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertTrue(fixture.module.disabled)
        assertEquals(1, fixture.verifier.removeCalls)
        assertFalse(fixture.store.committedExists(PACKAGE))
        assertEquals(listOf(PACKAGE), fixture.scheduler.stoppedPackages)
    }

    @Test
    fun `startup scan fails closed when committed safety fields are invalid`() = runBlocking {
        val fixture = Fixture()
        fixture.store.committed = committed(fixture.initial).copy(
            stockPath = "relative/base.apk"
        )

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertIs<RootMountResult.RecoveredToStock>(result)
        assertTrue(fixture.module.disabled)
        assertEquals(1, fixture.verifier.removeCalls)
        assertFalse(fixture.store.committedExists(PACKAGE))
        assertEquals(listOf(PACKAGE), fixture.scheduler.stoppedPackages)
    }

    @Test
    fun `reconcile without committed state stops package tracking`() = runBlocking {
        val fixture = Fixture()

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECONCILE))

        assertIs<RootMountResult.Success>(result)
        assertEquals(listOf(PACKAGE), fixture.scheduler.stoppedPackages)
    }

    @Test
    fun `startup scan removes tracked package with no transaction state`() = runBlocking {
        val fixture = Fixture()
        fixture.scheduler.tracked += PACKAGE

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertIs<RootMountResult.Success>(result)
        assertEquals(listOf(PACKAGE), fixture.scheduler.stoppedPackages)
    }

    @Test
    fun `pretransaction lock failure is retryable and creates no repair state`() = runBlocking {
        val fixture = Fixture()
        fixture.lock.acquireFailure = IllegalStateException("lock timeout")

        val result = fixture.coordinator.execute(fixture.request(RootMountOperation.RECONCILE))

        val busy = assertIs<RootMountResult.Busy>(result)
        assertTrue(busy.reason.orEmpty().contains("temporarily unavailable"))
        assertFalse(fixture.store.activeExists(PACKAGE))
        assertEquals(0, fixture.lock.releaseCalls)
    }

    @Test
    fun `startup lock failure remains busy instead of becoming repair required`() = runBlocking {
        val fixture = Fixture()
        fixture.scheduler.tracked += PACKAGE
        fixture.lock.acquireFailure = IllegalStateException("lock timeout")

        val result = fixture.coordinator.reconcileCommittedTransactions(0)[PACKAGE]

        assertIs<RootMountResult.Busy>(result)
        Unit
    }

    private class Fixture(
        val initial: RootPackageState = defaultState(),
        preferNoMountSetting: suspend () -> Boolean = { true }
    ) {
        val shell = FakeShell()
        val reader = FakePackageReader(initial)
        val verifier = FakeVerifier(reader)
        val store = FakeStore()
        val module = FakeModule(reader)
        val installer = FakeInstaller()
        val lock = FakeLock()
        val scheduler = FakeScheduler()
        val coordinator = RootMountTransactionCoordinator(
            shell,
            reader,
            verifier,
            store,
            module,
            installer,
            lock,
            scheduler,
            preferNoMountSetting
        )

        fun artifact(name: String, version: Long, hash: String): Pair<File, RootArtifactState> {
            val file = File(name).absoluteFile
            val artifact = RootArtifactState(
                path = file.path,
                packageName = PACKAGE,
                versionName = version.toString(),
                versionCode = version,
                signerSha256 = testSha256("signer"),
                sha256 = testSha256(hash)
            )
            reader.artifacts[file.path] = artifact
            return file to artifact
        }

        fun rawState(version: Long, hash: String): RootPackageState = initial.copy(
            installed = true,
            versionName = version.toString(),
            versionCode = version,
            basePath = "/data/app/$PACKAGE/base.apk",
            baseSha256 = testSha256(hash)
        )

        fun request(
            operation: RootMountOperation,
            patched: File? = null,
            stock: File? = null,
            confirmed: Boolean = false
        ) = RootMountRequest(
            packageName = PACKAGE,
            operation = operation,
            patchedApk = patched,
            stockApks = listOfNotNull(stock),
            downgradeFallbackConfirmed = confirmed
        )
    }

    private class FakeShell : RootShellGateway {
        val commands = mutableListOf<String>()
        var cancelOnceOn: String? = null
        var failOnceOn: String? = null
        var otherUserPaths = emptyList<String>()
        var bootId: String? = FIRST_BOOT
        override suspend fun run(command: String): RootCommandResult {
            commands += command
            if (command == "cat /proc/sys/kernel/random/boot_id") {
                return RootCommandResult(if (bootId == null) 1 else 0, listOfNotNull(bootId), emptyList())
            }
            if (command == "cat /proc/self/mountinfo") {
                return RootCommandResult(0, listOf(ROOT_MOUNT), emptyList())
            }
            if (command.startsWith("pm path --user 10 ")) {
                return RootCommandResult(0, otherUserPaths.map { "package:$it" }, emptyList())
            }
            cancelOnceOn?.takeIf(command::contains)?.let {
                cancelOnceOn = null
                throw CancellationException("cancelled during $it")
            }
            failOnceOn?.takeIf(command::contains)?.let {
                failOnceOn = null
                return RootCommandResult(1, emptyList(), listOf("forced shell failure during $it"))
            }
            return RootCommandResult(0, emptyList(), emptyList())
        }
    }

    private class FakePackageReader(initial: RootPackageState) : PackageStateReader {
        var state = initial
        val artifacts = mutableMapOf<String, RootArtifactState>()
        var stabilityFailures = 0
        var readFailures = 0
        var readCalls = 0
        var stops = true
        val stopResults = ArrayDeque<Boolean>()
        var stopChecks = 0
        var lastExpected: RootPackageState? = null
        var installedUsers: Set<Int>? = null
        var failNextUserQuery = false
        var failNextProcessQuery = false
        var running = emptyList<Int>()
        val runningResults = ArrayDeque<List<Int>>()
        val inspectedPaths = mutableListOf<String>()

        override suspend fun read(packageName: String, userId: Int): RootPackageState {
            readCalls++
            if (readFailures > 0) {
                readFailures--
                throw IllegalStateException("PackageManager state read failed")
            }
            return state
        }
        override suspend fun installedUserIds(packageName: String): Set<Int> {
            if (failNextUserQuery) {
                failNextUserQuery = false
                error("PackageManager user query failed")
            }
            return installedUsers ?: if (state.installed) setOf(state.userId) else emptySet()
        }
        override fun inspect(file: File): RootArtifactState {
            inspectedPaths += file.absolutePath
            return requireNotNull(artifacts[file.absolutePath])
        }
        override suspend fun waitForStable(expected: RootPackageState, consecutiveReads: Int): RootPackageState {
            lastExpected = expected
            if (stabilityFailures > 0) {
                stabilityFailures--
                throw IllegalStateException("PackageManager stability timeout")
            }
            return state
        }
        override suspend fun runningPids(packageName: String): List<Int> {
            if (failNextProcessQuery) {
                failNextProcessQuery = false
                throw RootCommandException("Inspect processes", RootCommandResult(1, emptyList(), emptyList()))
            }
            return if (runningResults.isEmpty()) running else runningResults.removeFirst()
        }
        var onNextStopCheck: (() -> Unit)? = null
        override suspend fun waitUntilStopped(packageName: String, timeoutMs: Long): Boolean {
            stopChecks++
            onNextStopCheck?.also { onNextStopCheck = null }?.invoke()
            return if (stopResults.isEmpty()) stops else stopResults.removeFirst()
        }
    }

    private class FakeStore : RootTransactionStorage {
        val activations = mutableListOf<Pair<String, String>>()
        override suspend fun recordNoMountActivation(packageName: String, transactionId: String) {
            check(checkpointFailure != "activation")
            activations += packageName to transactionId
        }

        var pendingBootStop = false
        var checkpointFailure: String? = null
        override suspend fun pendingBootStop(packageName: String, transactionId: String): String? {
            check(checkpointFailure != "read")
            return if (pendingBootStop && committed?.transactionId == transactionId) "unfinished" else null
        }

        override suspend fun acknowledgeBootStop(packageName: String, checkpoint: String) {
            check(checkpointFailure != "ack")
            check(checkpoint == "unfinished")
            pendingBootStop = false
        }

        var active: RootMountJournal? = null
        var committed: RootCommittedState? = null
        var corruptActive = false
        var corruptCommitted = false
        var readActiveFailure: Throwable? = null
        var clearActiveFailure: Throwable? = null
        var incompletePackages: List<String>? = null
        var writeActiveFailureOnceWhen: ((RootMountJournal) -> Boolean)? = null
        var onStoppingApp: (() -> Unit)? = null
        var completeFailureAfterDurableWriteOnce: Throwable? = null
        val diagnostics = mutableListOf<String>()
        val activeWrites = mutableListOf<RootMountJournal>()

        override suspend fun initialize() = Unit
        override suspend fun writeActive(journal: RootMountJournal) {
            val failWhen = writeActiveFailureOnceWhen
            if (failWhen != null && failWhen(journal)) {
                writeActiveFailureOnceWhen = null
                throw IllegalStateException("Root transaction journal write failed")
            }
            active = journal
            activeWrites += journal
            if (journal.phase == RootMountPhase.STOPPING_APP) onStoppingApp?.invoke()
        }
        override suspend fun readActive(packageName: String): RootMountJournal? {
            readActiveFailure?.let { throw it }
            return active
        }
        override suspend fun activeExists(packageName: String): Boolean = corruptActive || active != null
        override suspend fun clearActive(packageName: String) {
            clearActiveFailure?.let { throw it }
            active = null
            corruptActive = false
        }
        override suspend fun clearCommitted(packageName: String) {
            committed = null
            corruptCommitted = false
        }
        override suspend fun writeCommitted(state: RootCommittedState) {
            check(checkpointFailure != state.status) { "Committed state write failed" }
            committed = state
        }
        override suspend fun readCommitted(packageName: String): RootCommittedState? = committed
        override suspend fun committedExists(packageName: String): Boolean =
            corruptCommitted || committed != null
        override suspend fun complete(journal: RootMountJournal, committed: RootCommittedState?) {
            val completedJournal = journal.copy(
                phase = RootMountPhase.COMPLETED,
                completionStateRecorded = true,
                completionCommittedState = committed
            )
            active = completedJournal
            activeWrites += completedJournal
            if (committed != null) this.committed = committed
            completeFailureAfterDurableWriteOnce?.let { failure ->
                completeFailureAfterDurableWriteOnce = null
                throw failure
            }
        }
        override suspend fun appendDiagnostic(packageName: String, diagnosticId: String, message: String) {
            diagnostics += "$diagnosticId:$message"
        }
        override suspend fun markRepatchRequired(packageName: String, reason: String): RootCommittedState? {
            committed = committed?.copy(active = false, status = "REPATCH_REQUIRED")
            return committed
        }
        override suspend fun listIncompletePackages(): List<String> =
            incompletePackages ?: if (corruptActive || active != null) listOf(PACKAGE) else emptyList()
        override suspend fun listCommittedPackages(): List<String> =
            if (corruptCommitted || committed != null) listOf(PACKAGE) else emptyList()
        override suspend fun exportDiagnostics(packageName: String): String = diagnostics.joinToString("\n")
    }

    private class FakeModule(private val reader: FakePackageReader) : RootModuleStorage {
        var stageCalls = 0
        var onStage: ((String, File, String) -> Unit)? = null
        var snapshotCalls = 0
        var stockSnapshotCalls = 0
        var ensureSpaceCalls = 0
        var disabled = false
        var spaceFailure: Throwable? = null
        var removeFailure: Throwable? = null
        var snapshotHash: String? = null
        var inactiveSnapshotHash: String? = null
        var disableCompetingCalls = 0
        var legacyPayload: RootBackupArtifact? = null
        var committedState: RootCommittedState? = null
        var readCommittedStateCalls = 0
        var preferredSnapshotPayload: RootBackupArtifact? = null
        var restoreCalls = 0
        var restoreResult = true
        var removeCalls = 0
        var purgeCalls = 0
        var purgeFailure: Throwable? = null
        var cleanupCommittedSnapshotCalls = 0
        var cleanupCommittedSnapshotFailure: Throwable? = null
        var onCleanupCommittedSnapshot: (suspend () -> Unit)? = null
        var enableCalls = 0
        val enableRepairPayloads = mutableListOf<Boolean>()
        var enableFailure: Throwable? = null
        var updateStateFailureOnceWhen: ((RootCommittedState) -> Boolean)? = null
        val updatedStates = mutableListOf<RootCommittedState>()
        override suspend fun ensureRollbackSpace(packageName: String, stockPaths: List<String>, incomingBytes: Long) {
            ensureSpaceCalls++
            spaceFailure?.let { throw it }
        }
        override suspend fun snapshot(
            packageName: String,
            preferredPayload: RootBackupArtifact?
        ): String? {
            snapshotCalls++
            preferredSnapshotPayload = preferredPayload
            return snapshotHash
        }
        var installedStockPathsForRestore: List<String>? = null
        var copiedPayloads: List<File> = emptyList()

        override suspend fun copyCommittedPayloads(
            state: RootCommittedState,
            directory: File,
            installedStockPaths: List<String>
        ): List<File> {
            installedStockPathsForRestore = installedStockPaths
            return copiedPayloads
        }

        override suspend fun snapshotInactive(state: RootCommittedState): String? =
            inactiveSnapshotHash ?: snapshot(state.packageName)

        override suspend fun disableCompetingBootHooks(packageName: String) {
            disableCompetingCalls++
        }

        override suspend fun readLegacyPayload(packageName: String): RootBackupArtifact? = legacyPayload
        override suspend fun readCommittedState(packageName: String): RootCommittedState? {
            readCommittedStateCalls++
            return committedState
        }
        override suspend fun snapshotStock(packageName: String, paths: List<String>): List<RootBackupArtifact> {
            stockSnapshotCalls++
            return paths.mapIndexed { index, path ->
                val hash = if (path == reader.state.basePath) requireNotNull(reader.state.baseSha256)
                    else reader.state.splitSha256.getValue(path)
                RootBackupArtifact("/data/adb/urv/transactions/$packageName/backup/package/$index.apk", hash)
            }
        }
        var onCommitSnapshot: (() -> Unit)? = null

        override suspend fun commitSnapshot(packageName: String) {
            onCommitSnapshot?.invoke()
        }
        override suspend fun cleanupCommittedSnapshot(packageName: String) {
            cleanupCommittedSnapshotCalls++
            onCleanupCommittedSnapshot?.invoke()
            cleanupCommittedSnapshotFailure?.let { throw it }
        }
        override suspend fun stageAndActivate(
            transactionId: String,
            packageName: String,
            label: String,
            patchedApk: File,
            compatible: RootPackageState,
            patchedHash: String,
            preferNoMount: Boolean
        ): String {
            stageCalls++
            onStage?.invoke(transactionId, patchedApk, patchedHash)
            return RootPaths.moduleApk(packageName)
        }
        override suspend fun updateState(state: RootCommittedState) {
            if (updateStateFailureOnceWhen?.invoke(state) == true) {
                updateStateFailureOnceWhen = null
                throw IllegalStateException("module state write failed")
            }
            updatedStates += state
        }
        override suspend fun restorePrevious(packageName: String): Boolean {
            restoreCalls++
            return restoreResult
        }
        val verifiedRedirects = mutableListOf<Boolean>()
        override suspend fun recordVerifiedMount(packageName: String, redirected: Boolean) {
            verifiedRedirects += redirected
        }
        override suspend fun enable(packageName: String, repairPayloads: Boolean) {
            enableCalls++
            enableRepairPayloads += repairPayloads
            enableFailure?.let { throw it }
        }
        override suspend fun disable(packageName: String) { disabled = true }
        override suspend fun removeActive(packageName: String) {
            removeCalls++
            removeFailure?.let { throw it }
        }
        override suspend fun purgeBackups(packageName: String) {
            purgeCalls++
            purgeFailure?.let { throw it }
        }
    }

    private class FakeInstaller : RootPackageInstallation {
        val replaceCalls = mutableListOf<Boolean>()
        var lastInstalledFiles = emptyList<File>()
        val replaceResults = ArrayDeque<RootPackageReplaceResult>()
        var uninstallCalls = 0
        var backupRestoreCalls = 0
        var restoredBackups = emptyList<RootBackupArtifact>()
        var restoreRegistrationCalls = 0
        var backupRestoreResult: Result<Unit> = Result.success(Unit)
        var onReplace: (suspend (Int, Boolean) -> Unit)? = null
        var onReplaceAttempt: (suspend (Int, Boolean) -> Unit)? = null
        var onUninstall: (suspend () -> Unit)? = null
        var onBackupRestore: (suspend () -> Unit)? = null

        override suspend fun replace(
            apks: List<File>,
            userId: Int,
            allowDowngrade: Boolean
        ): RootPackageReplaceResult {
            replaceCalls += allowDowngrade
            lastInstalledFiles = apks
            val call = replaceCalls.size
            onReplaceAttempt?.invoke(call, allowDowngrade)
            val result = if (replaceResults.isEmpty()) {
                RootPackageReplaceResult.Success
            } else {
                replaceResults.removeFirst()
            }
            if (result is RootPackageReplaceResult.Success) onReplace?.invoke(call, allowDowngrade)
            return result
        }
        override suspend fun uninstallKeepData(packageName: String, userId: Int) {
            uninstallCalls++
            onUninstall?.invoke()
        }
        override suspend fun restoreSystemRegistration(packageName: String, userId: Int): Boolean {
            restoreRegistrationCalls++
            return true
        }
        override suspend fun replaceRootBackup(path: String, expectedSha256: String, userId: Int): Result<Unit> {
            backupRestoreCalls++
            onBackupRestore?.invoke()
            return backupRestoreResult
        }
        override suspend fun replaceRootBackups(apks: List<RootBackupArtifact>, userId: Int): Result<Unit> {
            restoredBackups = apks
            return replaceRootBackup(apks.first().path, apks.first().sha256, userId)
        }
    }

    private class FakeVerifier(private val reader: FakePackageReader) : RootMountVerification {
        var redirected = false
        var verifyCalls = 0
        var rootVerifyCalls = 0
        var processVerifyCalls = 0
        var stockProcessVerifyCalls = 0
        var mountCalls = 0
        var removeCalls = 0
        val verifiedProcessPids = mutableListOf<List<Int>>()
        val verifiedStockProcessPids = mutableListOf<List<Int>>()
        val mounts = mutableListOf<MountInfoEntry>()
        val lazyRecoveryCalls = mutableListOf<Boolean>()
        var onRemove: (suspend () -> Unit)? = null
        var verifyFailure: Throwable? = null
        var transientVerifyFailures = 0
        var rootVerifyFailure: Throwable? = null
        var processVerifyFailure: Throwable? = null
        var stockProcessVerifyFailure: Throwable? = null
        var clearFailure: Throwable? = null
        var conflictingTarget: String? = null
        var ownershipFailure: Throwable? = null
        var onMount: (suspend (RootCommittedState) -> Unit)? = null
        override suspend fun checkRedirectOwnership(packageName: String, targets: Set<String>) {
            ownershipFailure?.let { throw it }
            check(conflictingTarget !in targets) { "A conflicting NoMount rule redirects $conflictingTarget" }
        }
        override suspend fun mountEverywhere(expected: RootCommittedState) {
            mountCalls++
            onMount?.invoke(expected)
        }
        override suspend fun findUrvMounts(packageName: String, extraTargets: Set<String>): List<MountInfoEntry> = mounts.toList()
        override suspend fun verifyTargetsClear(targets: Set<String>) {
            clearFailure?.let { throw it }
        }
        override suspend fun removeAllUrvMounts(
            packageName: String,
            extraTargets: Set<String>,
            allowLazyRecovery: Boolean,
            includeCompeting: Boolean
        ): List<String> {
            removeCalls++
            lazyRecoveryCalls += allowLazyRecovery
            onRemove?.invoke()
            return emptyList()
        }
        override suspend fun verifyRootMounted(expected: RootCommittedState): VerifiedRootMount {
            rootVerifyCalls++
            rootVerifyFailure?.let { throw it }
            return VerifiedRootMount(reader.state, redirected)
        }
        override suspend fun verifyMounted(expected: RootCommittedState): VerifiedRootMount {
            verifyCalls++
            if (transientVerifyFailures > 0) {
                transientVerifyFailures--
                throw IllegalStateException("transient namespace verification failure")
            }
            verifyFailure?.let { throw it }
            return VerifiedRootMount(reader.state, redirected)
        }
        override suspend fun verifyProcessMounted(expected: RootCommittedState, pids: List<Int>) {
            processVerifyCalls++
            verifiedProcessPids += pids
            processVerifyFailure?.let { throw it }
        }
        override suspend fun verifyProcessStock(
            packageName: String,
            userId: Int,
            stockPath: String,
            pids: List<Int>
        ) {
            stockProcessVerifyCalls++
            verifiedStockProcessPids += pids
            stockProcessVerifyFailure?.let { throw it }
        }
    }

    private class FakeLock : RootPackageLocking {
        var releaseCalls = 0
        var acquireFailure: Throwable? = null
        var releaseFailure: Throwable? = null
        var onAcquire: (() -> Unit)? = null
        var onRelease: (() -> Unit)? = null
        override suspend fun acquire(packageName: String, transactionId: String): RootLockHandle {
            acquireFailure?.let { throw it }
            onAcquire?.invoke()
            return RootLockHandle(
                packageName,
                "/lock",
                "/lock/owner",
                123,
                "456",
                transactionId
            )
        }
        override suspend fun release(handle: RootLockHandle) {
            releaseCalls++
            onRelease?.invoke()
            releaseFailure?.let { throw it }
        }
    }

    private class FakeScheduler : RootReconciliationScheduling {
        val scheduledUsers = mutableListOf<Int>()
        val scheduledPackages = mutableListOf<String>()
        val stoppedPackages = mutableListOf<String>()
        val tracked = mutableSetOf<String>()

        override fun ensureScheduled(userId: Int, packageName: String) {
            scheduledUsers += userId
            scheduledPackages += packageName
        }

        override fun stopScheduled(userId: Int, packageName: String) {
            stoppedPackages += packageName
            tracked -= packageName
        }

        override fun trackedPackages(userId: Int): Set<String> = tracked.toSet()
    }

    private companion object {
        const val PACKAGE = "com.example.app"
        const val ROOT_MOUNT = "1 0 0:1 / / rw - rootfs rootfs rw"
        const val FIRST_BOOT = "43a8d5ea-3c4f-4936-938b-d6c44a7c343e"
        const val NEXT_BOOT = "7a70fec9-6312-4387-92a6-9806e22e925a"

        fun splitState(): RootPackageState {
            val paths = listOf("/data/app/$PACKAGE/split_config.en.apk", "/data/app/$PACKAGE/split_config.arm64_v8a.apk")
            return defaultState().copy(splitPaths = paths, splitSha256 = paths.associateWith(::testSha256))
        }

        fun defaultState() = RootPackageState(
            packageName = PACKAGE,
            userId = 0,
            installed = true,
            versionName = "2",
            versionCode = 2,
            signerSha256 = testSha256("signer"),
            basePath = "/data/app/$PACKAGE/base.apk",
            baseSha256 = testSha256("stock-2"),
            enabled = true,
            launcherResolvable = true
        )

        fun committed(state: RootPackageState) = RootCommittedState(
            transactionId = "previous",
            packageName = state.packageName,
            userId = state.userId,
            versionName = state.versionName,
            versionCode = requireNotNull(state.versionCode),
            signerSha256 = state.signerSha256,
            stockPath = requireNotNull(state.basePath),
            stockSha256 = requireNotNull(state.baseSha256),
            patchedPath = RootPaths.moduleApk(state.packageName),
            patchedSha256 = testSha256("previous-patched"),
            topology = state.topology,
            enabled = state.enabled,
            launcherResolvable = state.launcherResolvable,
            committedAtEpochMs = 1,
            stockSplits = state.verifiedSplits()
        )

        fun journal(
            phase: RootMountPhase,
            initial: RootPackageState,
            previous: RootCommittedState? = null
        ) = RootMountJournal(
            transactionId = "interrupted",
            packageName = initial.packageName,
            userId = initial.userId,
            operation = RootMountOperation.REPLACE_STOCK_AND_MOUNT,
            phase = phase,
            startedAtEpochMs = 1,
            initialPackageState = initial,
            previousCommitted = previous,
            stockMutationStarted = phase >= RootMountPhase.INSTALLING_STOCK,
            registrationGap = phase >= RootMountPhase.INSTALLING_STOCK
        )

        fun testSha256(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray())
                .joinToString("") { byte ->
                    (byte.toInt() and 0xff).toString(16).padStart(2, '0')
                }
    }
}
