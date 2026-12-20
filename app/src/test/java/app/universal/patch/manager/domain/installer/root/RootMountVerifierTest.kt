package app.universal.patch.manager.domain.installer.root

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RootMountVerifierTest {
    @Test
    fun `opaque mount ownership batches source probes and refreshes each discovery`() = runBlocking {
        val shell = MountShell(TARGET, opaqueSource = true)
        val verifier = verifier(shell)

        repeat(2) {
            assertEquals(listOf(TARGET), verifier.findUrvMounts(PACKAGE, emptySet()).map { it.mountPoint })
        }

        // One source batch and one fresh target probe per discovery, even though most
        // candidate paths are absent and stat returns a nonzero status for the batch.
        assertEquals(4, shell.commands.count { it.startsWith("stat -c") })
        val batches = shell.commands.filter { it.startsWith("stat -c") && !it.contains(shellQuote(TARGET)) }
        assertEquals(2, batches.size)
        assertTrue(batches.all { it.contains(shellQuote("${RootPaths.LEGACY}/$PACKAGE/$PACKAGE.apk")) })
    }

    @Test
    fun `opaque foreign mount is rejected with batched source probes`() = runBlocking {
        val shell = MountShell(TARGET, source = "/data/adb/modules/other/payload.apk", opaqueSource = true)

        assertTrue(verifier(shell).findUrvMounts(PACKAGE, emptySet()).isEmpty())
        assertEquals(2, shell.commands.count { it.startsWith("stat -c") })
    }

    @Test
    fun `current and legacy payload inodes identify stale mounts without sourceDir`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(target, source = "/data/adb/revanced/com.example.app/com.example.app.apk")
        val verifier = verifier(shell)

        val mounts = verifier.findUrvMounts(PACKAGE, emptySet())

        assertEquals(listOf(target), mounts.map { it.mountPoint })
    }

    @Test
    fun `unrelated mount at a package path is not treated as UPM owned`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(target, source = "/data/adb/modules/other-tool/payload.apk")
        val verifier = verifier(shell)

        val mounts = verifier.findUrvMounts(PACKAGE, setOf(target))

        assertTrue(mounts.isEmpty())
        assertFailsWith<IllegalStateException> {
            verifier.verifyTargetsClear(setOf(target))
        }
        Unit
    }

    @Test
    fun `competing ReVanced mount is cleared only when adopting its stock target`() = runBlocking {
        val source = "${RootPaths.competingModule(PACKAGE)}/$PACKAGE.apk"
        val shell = MountShell(TARGET, source = source)
        val verifier = verifier(shell)

        verifier.removeAllUrvMounts(PACKAGE, setOf(TARGET), allowLazyRecovery = true)
        assertTrue(shell.mounted)

        verifier.removeAllUrvMounts(
            PACKAGE, setOf(TARGET), allowLazyRecovery = true, includeCompeting = true
        )
        assertFalse(shell.mounted)
    }

    @Test
    fun `incomplete bind inspection is not drift and the next scan reads again`() = runBlocking {
        val expected = committedState()
        val layers = listOf(requireNotNull(expected.stockShadowPath), expected.patchedPath)
        val mounted = MountShell(TARGET, mountLayerSources = layers)
        val shell = object : RootShellGateway {
            var reads = 0
            override suspend fun run(command: String): RootCommandResult {
                if (command == "cat /proc/self/mountinfo" && ++reads <= 2) {
                    return RootCommandResult(0, emptyList(), emptyList())
                }
                return mounted.run(command)
            }
        }
        val verifier = verifier(shell, MatchingPackageReader(expected))
        assertFailsWith<RootInspectionException> { verifier.verifyMounted(expected) }
        assertFailsWith<RootInspectionException> { verifier.verifyRootMounted(expected) }
        assertFalse(verifier.verifyMounted(expected).redirected)
        assertEquals(3, shell.reads)
    }

    @Test
    fun `malformed layer on recheck prevents unmount`() = runBlocking {
        val mounted = MountShell(TARGET)
        val shell = object : RootShellGateway {
            var reads = 0
            override suspend fun run(command: String): RootCommandResult {
                val result = mounted.run(command)
                return if (command == "cat /proc/self/mountinfo" && ++reads == 2) {
                    result.copy(stdout = result.stdout + "99 1 8:1 / $TARGET rw - ext4")
                } else result
            }
        }
        assertFailsWith<RootInspectionException> {
            verifier(shell).removeAllUrvMounts(PACKAGE, setOf(TARGET), allowLazyRecovery = true)
        }
        assertTrue(mounted.mounted)
        assertFalse(mounted.commands.any { it.startsWith("umount ") })
    }

    @Test
    fun `normal unmount is verified without lazy fallback`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(target)
        val verifier = verifier(shell)

        val lazy = verifier.removeAllUrvMounts(PACKAGE, setOf(target), allowLazyRecovery = false)

        assertEquals(emptyList(), lazy)
        assertFalse(shell.commands.any { it.startsWith("umount -l") })
        assertFalse(shell.commands.any { it.startsWith("stat -c") })
        assertFalse(shell.mounted)
    }

    @Test
    fun `stacked UPM layers with filesystem relative roots are discovered and peeled`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(target, mountLayers = 2, exposeSourcePath = false)
        val verifier = verifier(shell)

        val discovered = verifier.findUrvMounts(PACKAGE, setOf(target))
        val lazy = verifier.removeAllUrvMounts(PACKAGE, setOf(target), allowLazyRecovery = false)

        assertEquals(2, discovered.size)
        assertEquals(emptyList(), lazy)
        assertEquals(2, shell.commands.count { it.startsWith("umount ") })
        assertFalse(shell.mounted)
    }

    @Test
    fun `foreign layer above a UPM mount is never unmounted`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(target, includeForeignLayer = true)
        val verifier = verifier(shell)

        assertFailsWith<IllegalStateException> {
            verifier.removeAllUrvMounts(PACKAGE, setOf(target), allowLazyRecovery = true)
        }

        assertTrue(shell.mounted)
        assertFalse(shell.commands.any { it.startsWith("umount ") })
    }

    @Test
    fun `verification rejects preserved mount without a stock shadow layer`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(target, mountLayers = 2)
        val verifier = verifier(shell)
        val expected = committedState().copy(stockPath = target)

        val failure = assertFailsWith<IllegalStateException> { verifier.verifyMounted(expected) }

        assertTrue(failure.message.orEmpty().contains("Stock shadow mount layer is missing"))
    }

    @Test
    fun `verification accepts bounded duplicate UPM layers from namespace propagation`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(
            target,
            mountLayerSources = listOf(
                RootPaths.moduleStockApk(PACKAGE),
                RootPaths.moduleApk(PACKAGE),
                RootPaths.moduleApk(PACKAGE)
            )
        )
        val expected = committedState().copy(stockPath = target)
        val verifier = verifier(shell, MatchingPackageReader(expected))

        val verified = verifier.verifyMounted(expected)

        assertEquals(expected.patchedSha256, verified.packageState.baseSha256)
        assertFalse(verified.redirected)
    }

    @Test
    fun `soft reboot accepts only the verified bind payload signer`() = runBlocking {
        val expected = committedState().copy(signerSha256 = "a".repeat(64))
        val shell = MountShell(
            TARGET,
            mountLayerSources = listOf(RootPaths.moduleStockApk(PACKAGE), RootPaths.moduleApk(PACKAGE))
        )
        val patchSigner = "b".repeat(64)
        val matching = MatchingPackageReader(expected.copy(signerSha256 = patchSigner))
        var digest = expected.patchedSha256
        val reader = object : PackageStateReader by matching {
            override suspend fun inspectCommittedPatch(state: RootCommittedState) = RootArtifactState(
                state.patchedPath, PACKAGE, expected.versionName, expected.versionCode, patchSigner, digest
            )
        }
        val verifier = verifier(shell, reader)
        assertFalse(verifier.verifyMounted(expected).redirected)
        assertFalse(verifier.verifyRootMounted(expected).redirected)
        digest = expected.stockSha256
        assertFailsWith<IllegalStateException> { verifier.verifyMounted(expected) }
        Unit
    }

    @Test
    fun `launcher visibility is not part of mounted APK identity`() = runBlocking {
        val expected = committedState().copy(launcherResolvable = true)
        val shell = MountShell(
            TARGET,
            mountLayerSources = listOf(RootPaths.moduleStockApk(PACKAGE), RootPaths.moduleApk(PACKAGE))
        )
        val matching = MatchingPackageReader(expected)
        val reader = object : PackageStateReader by matching {
            override suspend fun read(packageName: String, userId: Int) =
                matching.read(packageName, userId).copy(launcherResolvable = false)
        }

        assertFalse(verifier(shell, reader).verifyMounted(expected).packageState.launcherResolvable)
    }

    @Test
    fun `noMount redirect verifies without a bind mount`() = runBlocking {
        val expected = committedState()
        val verifier = verifier(NoMountShell(), MatchingPackageReader(expected))

        val verified = verifier.verifyMounted(expected)

        assertEquals(expected.patchedSha256, verified.packageState.baseSha256)
        assertTrue(verified.redirected)
    }

    @Test
    fun `failed bind inode reads do not prove a mismatch`(): Unit = runBlocking {
        val expected = committedState().copy(preserveStockAcrossBoot = false)
        val mounted = MountShell(TARGET)
        for (result in listOf(
            RootCommandResult(1, listOf("8:8"), emptyList()),
            RootCommandResult(0, emptyList(), emptyList())
        )) {
            val shell = object : RootShellGateway {
                override suspend fun run(command: String) =
                    if (command.startsWith("stat -c") && command.contains(shellQuote(TARGET))) result
                    else mounted.run(command)
            }
            val verifier = verifier(shell, MatchingPackageReader(expected))
            assertFailsWith<RootInspectionException> { verifier.verifyMounted(expected) }
            assertFailsWith<RootInspectionException> { verifier.verifyRootMounted(expected) }
        }
    }

    @Test
    fun `deleted patched bind requires reconciliation for both mountinfo aliases`() = runBlocking {
        val expected = committedState()
        val listing = RootCommandResult(0, listOf(requireNotNull(expected.stockShadowPath), "complete"), emptyList())
        for (absolute in listOf(false, true)) {
            assertMissingPayload(expected, failedSourceVerifier(expected, listing, absolute = absolute))
        }
    }

    @Test
    fun `deleted bind without a surviving APK needs a module state witness`(): Unit = runBlocking {
        val listing = RootCommandResult(0, listOf("${RootPaths.module(PACKAGE)}/state.env", "complete"), emptyList())
        val noShadow = committedState().copy(
            preserveStockAcrossBoot = false, stockShadowPath = null, stockShadowSha256 = null
        )
        for (expected in listOf(noShadow, committedState())) {
            assertMissingPayload(expected, failedSourceVerifier(expected, listing, shadowDeleted = true))
            val empty = RootCommandResult(0, listOf("complete"), emptyList())
            val verifier = failedSourceVerifier(expected, empty, shadowDeleted = true)
            assertFailsWith<RootInspectionException> { verifier.verifyRootMounted(expected) }
        }
        assertFailsWith<RootInspectionException> {
            failedSourceVerifier(committedState(), listing).verifyRootMounted(committedState())
        }
    }

    @Test
    fun `failed source stat and inconclusive listings cannot prove deletion`() = runBlocking {
        val expected = committedState()
        val shadow = requireNotNull(expected.stockShadowPath)
        val absent = RootCommandResult(0, listOf(shadow, "complete"), emptyList())
        val probes = listOf(
            failedSourceVerifier(expected, absent, deleted = false),
            failedSourceVerifier(expected, absent, deleted = false, shadowDeleted = true),
            failedSourceVerifier(expected, absent, stat = RootCommandResult(-1, emptyList(), emptyList())),
            failedSourceVerifier(expected, absent, stat = RootCommandResult(1, listOf("7:7"), emptyList())),
            failedSourceVerifier(expected, absent, stat = RootCommandResult(1, emptyList(), listOf("denied"))),
            failedSourceVerifier(expected, absent, stat = RootCommandResult(0, emptyList(), emptyList()))
        ) + listOf(
            absent.copy(status = 1),
            absent.copy(stderr = listOf("denied")),
            absent.copy(stdout = listOf(shadow)),
            absent.copy(stdout = listOf("complete")),
            absent.copy(stdout = listOf("unexpected") + absent.stdout),
            absent.copy(stdout = listOf(expected.patchedPath) + absent.stdout)
        ).map { failedSourceVerifier(expected, it) }
        for (verifier in probes) {
            assertFailsWith<RootInspectionException> { verifier.verifyMounted(expected) }
            assertFailsWith<RootInspectionException> { verifier.verifyRootMounted(expected) }
        }
    }

    private suspend fun assertMissingPayload(expected: RootCommittedState, verifier: RootMountVerifier) {
        for (failure in listOf(
            assertFailsWith<IllegalStateException> { verifier.verifyMounted(expected) },
            assertFailsWith<IllegalStateException> { verifier.verifyRootMounted(expected) }
        )) {
            assertFalse(failure is RootInspectionException, "A deleted patched bind must reach repair")
            assertEquals("Patched payload is missing", failure.message)
        }
    }

    private fun failedSourceVerifier(
        expected: RootCommittedState,
        listing: RootCommandResult,
        absolute: Boolean = false,
        deleted: Boolean = true,
        shadowDeleted: Boolean = false,
        stat: RootCommandResult = RootCommandResult(1, emptyList(), emptyList())
    ): RootMountVerifier {
        val suffix = "\\040(deleted)"
        val layers = buildList {
            expected.stockShadowPath?.let { add(if (shadowDeleted) it + suffix else it) }
            add(if (deleted) expected.patchedPath + suffix else expected.patchedPath)
        }
        val mounted = MountShell(TARGET, exposeSourcePath = absolute, mountLayerSources = layers)
        val shell = object : RootShellGateway {
            override suspend fun run(command: String) = when {
                command.startsWith("stat -c") && shellQuote(expected.patchedPath) in command -> stat
                command.contains("find ${shellQuote(RootPaths.module(PACKAGE))}") -> listing
                command.startsWith("sha256sum") && shadowDeleted -> RootCommandResult(1, emptyList(), emptyList())
                else -> mounted.run(command)
            }
        }
        return verifier(shell, MatchingPackageReader(expected))
    }

    @Test
    fun `confirmed missing stock shadow requires reconciliation`() = runBlocking {
        val expected = committedState()
        val shell = NoMountShell(
            shadow = RootCommandResult(1, emptyList(), emptyList()),
            listing = RootCommandResult(0, listOf(expected.patchedPath, "complete"), emptyList())
        )
        val verifier = verifier(shell, MatchingPackageReader(expected))
        for (failure in listOf(
            assertFailsWith<IllegalStateException> { verifier.verifyMounted(expected) },
            assertFailsWith<IllegalStateException> { verifier.verifyRootMounted(expected) }
        )) {
            assertFalse(failure is RootInspectionException, "A missing payload must reach repair")
            assertEquals("Stock shadow is missing", failure.message)
        }
        assertEquals(2, shell.listings)
    }

    @Test
    fun `failed partial and ambiguous shadow listings do not authorize repair`() = runBlocking {
        val expected = committedState()
        val missing = listOf(expected.patchedPath, "complete")
        for (listing in listOf(
            RootCommandResult(1, missing, emptyList()),
            RootCommandResult(0, missing, listOf("Permission denied")),
            RootCommandResult(0, emptyList(), emptyList()),
            RootCommandResult(0, listOf("complete"), emptyList()),
            RootCommandResult(0, listOf(expected.patchedPath), emptyList()),
            RootCommandResult(0, listOf("unexpected") + missing, emptyList()),
            RootCommandResult(0, listOf(requireNotNull(expected.stockShadowPath)) + missing, emptyList())
        )) {
            val shell = NoMountShell(RootCommandResult(1, emptyList(), emptyList()), listing)
            val verifier = verifier(shell, MatchingPackageReader(expected))
            assertFailsWith<RootInspectionException> { verifier.verifyMounted(expected) }
            assertFailsWith<RootInspectionException> { verifier.verifyRootMounted(expected) }
            assertEquals(2, shell.listings)
        }
    }

    @Test
    fun `only a failed hash without output can trigger a missing shadow check`() = runBlocking {
        val expected = committedState()
        val absent = RootCommandResult(0, listOf(expected.patchedPath, "complete"), emptyList())
        for (hash in listOf(
            RootCommandResult(-1, emptyList(), emptyList()),
            RootCommandResult(1, listOf(STOCK_HASH), emptyList()),
            RootCommandResult(1, emptyList(), listOf("Permission denied")),
            RootCommandResult(0, emptyList(), emptyList()),
            RootCommandResult(0, listOf("incomplete"), emptyList()),
            RootCommandResult(0, listOf("$PATCHED_HASH  ${expected.patchedPath}"), emptyList()),
            RootCommandResult(0, listOf("$PATCHED_HASH error"), emptyList()),
            RootCommandResult(0, listOf(PATCHED_HASH), listOf("Permission denied"))
        )) {
            val shell = NoMountShell(hash, absent)
            assertFailsWith<RootInspectionException> {
                verifier(shell, MatchingPackageReader(expected)).verifyRootMounted(expected)
            }
            assertEquals(0, shell.listings)
        }
        val healthy = NoMountShell(listing = absent)
        assertTrue(verifier(healthy, MatchingPackageReader(expected)).verifyMounted(expected).redirected)
        assertEquals(0, healthy.listings)
    }

    @Test
    fun `unreadable stock shadow is distinct from a verified hash mismatch`() = runBlocking {
        val expected = committedState()
        for (hash in listOf(
            RootCommandResult(1, listOf(STOCK_HASH), emptyList()),
            RootCommandResult(0, emptyList(), emptyList()),
            RootCommandResult(0, listOf("x".repeat(64)), emptyList())
        )) {
            val verifier = verifier(NoMountShell(hash), MatchingPackageReader(expected))
            assertFailsWith<RootInspectionException> { verifier.verifyMounted(expected) }
            assertFailsWith<RootInspectionException> { verifier.verifyRootMounted(expected) }
        }
        val wrongHash = RootCommandResult(0, listOf("$PATCHED_HASH  ${expected.stockShadowPath}"), emptyList())
        val mismatch = assertFailsWith<IllegalStateException> {
            verifier(NoMountShell(wrongHash), MatchingPackageReader(expected)).verifyRootMounted(expected)
        }
        assertFalse(mismatch is RootInspectionException)
        assertEquals("Stock shadow hash mismatch", mismatch.message)
    }

    @Test
    fun `namespace inspection failures are distinct from confirmed drift`() = runBlocking {
        val expected = committedState()
        for (status in listOf(1, 42)) {
            val shell = object : RootShellGateway {
                override suspend fun run(command: String) = RootCommandResult(status, emptyList(), listOf("namespace"))
            }
            val namespaces = RootMountNamespaces(shell)
            for (failure in listOf(
                assertFailsWith<Exception> { namespaces.verify(expected) },
                assertFailsWith<Exception> { namespaces.verifyProcesses(expected, listOf(2468)) }
            )) {
                assertEquals(status == 1, failure is RootCommandException)
            }
        }
    }

    @Test
    fun `opt out does not reuse or bind over an existing redirect`() = runBlocking {
        val expected = committedState().copy(preferNoMount = false)
        val failure = kotlin.test.assertFailsWith<IllegalStateException> {
            verifier(NoMountShell()).mountEverywhere(expected)
        }
        assertTrue(failure.message.orEmpty().contains("Cannot bind mount"))
    }

    @Test
    fun `a bind-only install cannot verify through an owned redirect`() = runBlocking {
        val expected = committedState().copy(preferNoMount = false)
        val verifier = verifier(NoMountShell(), MatchingPackageReader(expected))
        kotlin.test.assertFailsWith<IllegalStateException> { verifier.verifyMounted(expected) }
        kotlin.test.assertFailsWith<IllegalStateException> { verifier.verifyRootMounted(expected) }
        Unit
    }

    @Test
    fun `a redirect alone does not verify a surviving process`() = runBlocking {
        val expected = committedState()
        val verifier = verifier(NoMountShell(), MatchingPackageReader(expected))
        kotlin.test.assertFailsWith<IllegalStateException> {
            verifier.verifyProcessMounted(expected, listOf(123))
        }
        Unit
    }

    @Test
    fun `full verification hashes the stock shadow after namespace verification`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(
            target,
            mountLayerSources = listOf(
                RootPaths.moduleStockApk(PACKAGE),
                RootPaths.moduleApk(PACKAGE)
            )
        )
        val expected = committedState().copy(stockPath = target)
        val verifier = verifier(shell, MatchingPackageReader(expected))

        verifier.verifyMounted(expected)

        val namespaceVerification = shell.commands.indexOfFirst {
            it.contains("Zygote namespaces did not stabilize during verification")
        }
        val shadowHash = shell.commands.indexOfLast {
            it.startsWith("sha256sum") && it.contains(shellQuote(RootPaths.moduleStockApk(PACKAGE)))
        }
        assertTrue(namespaceVerification >= 0)
        assertTrue(shadowHash > namespaceVerification)
        assertEquals(
            1,
            shell.commands.count {
                it.startsWith("sha256sum") && it.contains(shellQuote(RootPaths.moduleStockApk(PACKAGE)))
            }
        )
    }

    @Test
    fun `normal unmount failure cannot silently become lazy unmount`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(target, failNormalUnmount = true)
        val verifier = verifier(shell)

        assertFailsWith<RootCommandException> {
            verifier.removeAllUrvMounts(PACKAGE, setOf(target), allowLazyRecovery = false)
        }
        assertTrue(shell.mounted)
        assertFalse(shell.commands.any { it.startsWith("umount -l") })
    }

    @Test
    fun `failed normal unmount is accepted when the owned layer disappears during recheck`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(
            target,
            failNormalUnmount = true,
            dropUrvMountOnFailedNormalUnmount = true
        )
        val verifier = verifier(shell)

        val lazy = verifier.removeAllUrvMounts(PACKAGE, setOf(target), allowLazyRecovery = false)

        assertEquals(emptyList(), lazy)
        assertFalse(shell.mounted)
        assertFalse(shell.commands.any { it.startsWith("umount -l") })
    }

    @Test
    fun `lazy unmount is available when the caller has quiesced the package`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(target, failNormalUnmount = true)
        val verifier = verifier(shell)

        val lazy = verifier.removeAllUrvMounts(PACKAGE, setOf(target), allowLazyRecovery = true)

        assertEquals(listOf(target), lazy)
        assertTrue(shell.commands.any { it.startsWith("umount -l") })
        assertFalse(shell.mounted)
    }

    @Test
    fun `stale stacks beyond the old peel limit keep using normal unmount while it succeeds`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(target, mountLayers = 10)
        val verifier = verifier(shell)

        val lazy = verifier.removeAllUrvMounts(PACKAGE, setOf(target), allowLazyRecovery = true)

        assertEquals(emptyList(), lazy)
        assertEquals(10, shell.commands.count { it.startsWith("umount ") && !it.startsWith("umount -l") })
        assertFalse(shell.commands.any { it.startsWith("umount -l") })
        assertFalse(shell.mounted)
    }

    @Test
    fun `lazy fallback rechecks ownership after a normal unmount failure`() = runBlocking {
        val target = "/data/app/com.example.app/base.apk"
        val shell = MountShell(
            target,
            failNormalUnmount = true,
            foreignLayerOnMountTableRead = 3
        )
        val verifier = verifier(shell)

        assertFailsWith<IllegalStateException> {
            verifier.removeAllUrvMounts(PACKAGE, setOf(target), allowLazyRecovery = true)
        }

        assertTrue(shell.mounted)
        assertFalse(shell.commands.any { it.startsWith("umount -l") })
    }

    @Test
    fun `zygote targets are checked before root bind mounts are created`() = runBlocking {
        val shell = CapturingShell()
        RootMountNamespaces(shell).mount(committedState())

        val command = shell.commands.single()
        val preflight = command.indexOf("for pid in ${'$'}before; do")
        val rootReuseCheck = command.indexOf("self_pid=")
        val rootShadowBind = command.indexOf(
            "mount -o bind ${shellQuote(RootPaths.moduleStockApk(PACKAGE))} ${shellQuote(TARGET)}"
        )
        val rootPrivate = command.indexOf("mount -o private none ${shellQuote(TARGET)}")
        val rootBind = command.indexOf(
            "mount -o bind ${shellQuote(RootPaths.moduleApk(PACKAGE))} ${shellQuote(TARGET)}"
        )
        assertTrue(preflight >= 0)
        assertTrue(rootReuseCheck > preflight)
        assertTrue(rootShadowBind > rootReuseCheck)
        assertTrue(rootPrivate > rootShadowBind)
        assertTrue(rootBind > rootPrivate)
        assertTrue(command.contains("-v patched_root='${RootPaths.moduleApk(PACKAGE).removePrefix("/data")}'"))
        assertTrue(command.contains("-v shadow_root='${RootPaths.moduleStockApk(PACKAGE).removePrefix("/data")}'"))
        assertFalse(command.contains("-m sha256sum"))
        assertEquals(1, Regex("sha256sum").findAll(command).count())
        assertEquals(2, Regex("validate_shadow_hash").findAll(command).count())
        assertTrue(command.contains("live_zygote_pids"))
        assertTrue(command.contains("-v shadow=${shellQuote(RootPaths.moduleStockApk(PACKAGE))}"))
        assertTrue(command.contains("nsenter --mount=\"/proc/${'$'}pid/ns/mnt\" -- awk"))
        assertTrue(command.contains("nsenter --mount=\"/proc/${'$'}pid/ns/mnt\" -- mount -o bind"))
        assertTrue(command.contains("nsenter --mount=\"/proc/${'$'}pid/ns/mnt\" -- mount -o private none"))
        assertTrue(command.contains("nsenter --mount=\"/proc/${'$'}pid/ns/mnt\" -- stat -c"))
        assertFalse(command.contains("nsenter -t"))
        assertTrue(command.contains("[ \"${'$'}candidate\" -gt 1 ] && validate_zygote \"${'$'}candidate\" || return 1"))
        assertTrue(command.contains("/proc/${'$'}pid/cmdline"))
        assertTrue(command.contains("zygote|zygote64|zygote\\ *|zygote64\\ *"))
        assertFalse(command.contains("/proc/${'$'}1/comm"))
        assertTrue(command.contains("validate_zygote \"${'$'}pid\" || { zygote_changed=1; continue; }"))
        assertTrue(command.contains("Zygote namespaces did not stabilize during mount preflight"))
        assertTrue(command.contains("Zygote namespaces did not stabilize while applying mounts"))
        assertFalse(command.contains("disappeared during mount preflight"))
        assertFalse(command.contains("Zygote set changed during mount"))
        assertEquals(listOf(60L to "root and Zygote namespace mount"), shell.boundedOperations)
    }

    @Test
    fun `zygote verification retries process churn before failing`() = runBlocking {
        val shell = CapturingShell()
        RootMountNamespaces(shell).verify(committedState())

        val command = shell.commands.single()
        assertTrue(command.contains("while [ \"${'$'}verify_attempt\" -lt 20 ]"))
        assertEquals(1, Regex("validate_shadow_hash").findAll(command).count())
        assertTrue(command.contains("validate_shadow_file"))
        assertTrue(command.contains("validate_zygote \"${'$'}pid\" || { zygote_changed=1; continue; }"))
        assertTrue(command.contains("Zygote namespaces did not stabilize during verification"))
        assertFalse(command.contains("disappeared during verification"))
        assertEquals(listOf(60L to "Zygote namespace verification"), shell.boundedOperations)
    }

    @Test
    fun `single and dual ABI Zygotes are inspected before and after binding`() = runBlocking {
        for ((scenario, pids) in mapOf("single64" to listOf(101), "single32" to listOf(202), "dual" to listOf(101, 202))) {
            val shell = ZygoteShell(scenario)
            val namespaces = RootMountNamespaces(shell)
            val expected = committedState().copy(preserveStockAcrossBoot = false)
            namespaces.verify(expected)
            assertEquals(pids, shell.inspected, scenario)
            shell.inspected.clear()
            namespaces.mount(expected)
            assertEquals(pids + pids.flatMap { listOf(it, it) }, shell.inspected, scenario)
            assertEquals(listOf("label", "bind"), shell.mutations, scenario)
        }
    }

    @Test fun `failed second ABI lookup invalidates the Zygote snapshot`() = inconclusiveZygotes("failed")
    @Test fun `nonzero pidof with partial output cannot verify Zygotes`() = inconclusiveZygotes("partial")
    @Test fun `empty successful pidof does not prove an ABI is absent`() = inconclusiveZygotes("empty")
    @Test fun `invalid PID among Zygotes invalidates the snapshot`() = inconclusiveZygotes("malformed")
    @Test fun `unreadable Zygote identity invalidates the snapshot`() = inconclusiveZygotes("unreadable")
    @Test fun `failed closing snapshot cannot confirm Zygote drift`() = inconclusiveZygotes("closingFailure")
    @Test fun `failed namespace read cannot confirm Zygote drift`() = inconclusiveZygotes("readFailure")
    @Test fun `earlier drift cannot mask an unreadable namespace`() = inconclusiveZygotes("mixedFailure")
    @Test fun `persistent PID churn cannot confirm Zygote drift`() = inconclusiveZygotes("unstable")

    private fun inconclusiveZygotes(scenario: String) = runBlocking {
        val shell = ZygoteShell(scenario)
        val failure = assertFailsWith<RootCommandException> {
            RootMountNamespaces(shell).verify(committedState().copy(preserveStockAcrossBoot = false))
        }
        assertEquals(1, failure.result.status, failure.message)
        assertTrue(shell.mutations.isEmpty())
    }

    @Test
    fun `verification discards drift in a disappearing Zygote`() = runBlocking {
        val shell = ZygoteShell("churn")
        RootMountNamespaces(shell).verify(committedState().copy(preserveStockAcrossBoot = false))
        assertEquals(listOf(101, 202, 101, 303), shell.inspected)
    }

    @Test
    fun `only stable Zygote drift reaches repair`() = runBlocking {
        val shell = ZygoteShell("drift")
        assertFailsWith<IllegalStateException> {
            RootMountNamespaces(shell).verify(committedState().copy(preserveStockAcrossBoot = false))
        }
        assertEquals(42, shell.status)
        assertEquals(listOf(101, 202), shell.inspected)
    }

    @Test
    fun `partial Zygote preflight prevents root mutation`() = runBlocking {
        val shell = ZygoteShell("unreadable")
        val failure = assertFailsWith<RootInspectionException> {
            RootMountNamespaces(shell).mount(committedState().copy(preserveStockAcrossBoot = false))
        }
        assertTrue(failure.cause is RootCommandException)
        assertTrue(shell.mutations.isEmpty())
    }

    @Test fun `failed first target read prevents any bind`() = failedBindInspection("firstRead")
    @Test fun `partial last target read prevents any bind`() = failedBindInspection("partialRead")
    @Test fun `empty namespace table is not a clear target`() = failedBindInspection("emptyTable")
    @Test fun `bad namespace row is not a clear target`() = failedBindInspection("badTable")
    @Test fun `first conflict cannot hide a failed sibling read`() = failedBindInspection("conflictThenError")
    @Test fun `failed root target read prevents any bind`() = failedBindInspection("rootRead")
    @Test fun `failed root split stat prevents any bind`() = failedBindInspection("rootSplit")
    @Test fun `failed split stat prevents any bind`() = failedBindInspection("splitRead")
    @Test fun `invalid split inode prevents any bind`() = failedBindInspection("splitInvalid")
    @Test fun `failed patched inode read is not a conflict`() = failedBindInspection("inodeRead")
    @Test fun `failed shadow inode read is not a conflict`() = failedBindInspection("shadowRead", shadow = true)
    @Test fun `partial shadow hash prevents any bind`() = failedBindInspection("shadowHash", shadow = true)
    @Test fun `late target read failure retains stop proof`() = failedBindInspection("lateRead", late = true)
    @Test fun `late split stat failure retains stop proof`() = failedBindInspection("lateSplit", late = true)
    @Test fun `failed final inode read retains stop proof`() = failedBindInspection("finalStat", late = true)

    private fun bindState(shadow: Boolean) = committedState().copy(
        preserveStockAcrossBoot = shadow,
        stockShadowPath = if (shadow) "shadow.apk" else null,
        topology = "SPLIT",
        stockSplits = mapOf("split.apk" to STOCK_HASH)
    )

    private fun failedBindInspection(scenario: String, late: Boolean = false, shadow: Boolean = false) = runBlocking {
        val shell = ZygoteShell(scenario)
        val failure = runCatching { RootMountNamespaces(shell).mount(bindState(shadow)) }.exceptionOrNull()
        assertEquals(if (late) 43 else 44, shell.status, "$scenario: ${shell.mutations}")
        if (late) {
            assertTrue(failure is RootCommandException)
            val mirrors = if (scenario == "finalStat") listOf("mirror") else emptyList()
            assertEquals(listOf("label", "bind") + mirrors, shell.mutations)
        } else {
            assertTrue(failure is RootInspectionException && failure.cause is RootCommandException)
            assertTrue(shell.mutations.isEmpty())
        }
    }

    @Test
    fun `known split and mount conflicts still reject repair`() = runBlocking {
        for (scenario in listOf("splitMismatch", "foreign")) {
            val shell = ZygoteShell(scenario)
            val failure = assertFailsWith<IllegalStateException> { RootMountNamespaces(shell).mount(bindState(false)) }
            assertFalse(failure is RootInspectionException)
            assertEquals(1, shell.status)
            assertTrue(shell.mutations.isEmpty())
        }
    }

    @Test
    fun `inspected clear and stock shadow targets can still be mirrored`() = runBlocking {
        for (shadow in listOf(false, true)) {
            val shell = ZygoteShell(if (shadow) "shadowReady" else "clear")
            RootMountNamespaces(shell).mount(bindState(shadow))
            val expected = if (shadow) {
                listOf("label", "bind", "bind", "bind", "mirror", "mirror")
            } else {
                listOf("label", "bind", "mirror")
            }
            assertEquals(expected, shell.mutations)
        }
    }

    @Test
    fun `partial post-bind Zygote discovery cannot confirm a mount`() = runBlocking {
        val shell = ZygoteShell("postBind")
        assertFailsWith<RootCommandException> {
            RootMountNamespaces(shell).mount(committedState().copy(preserveStockAcrossBoot = false))
        }
        assertEquals(listOf("label", "bind"), shell.mutations)
    }

    @Test
    fun `a rejected bind remains distinct from failed discovery`() = runBlocking {
        val shell = ZygoteShell("rejected")
        assertFailsWith<IllegalStateException> {
            RootMountNamespaces(shell).mount(committedState().copy(preserveStockAcrossBoot = false))
        }
        assertEquals(listOf("label", "bind"), shell.mutations)
    }

    @Test
    fun `running target process namespaces are verified against the patched mount`() = runBlocking {
        val shell = CapturingShell()
        RootMountNamespaces(shell).verifyProcesses(committedState(), listOf(1234, 5678))

        val command = shell.commands.single()
        assertTrue(command.contains("package_name=${shellQuote(PACKAGE)}"))
        assertTrue(command.contains("pm list packages -U --user 0"))
        assertTrue(command.contains("process_matches_package"))
        assertTrue(command.contains("/proc/${'$'}pid/status"))
        assertTrue(command.contains("[ \"${'$'}process_uid\" -ge 0 ] && [ \"${'$'}process_uid\" -lt 100000 ] || return 1"))
        assertTrue(command.indexOf("process_uid=\"") < command.indexOf("case \"${'$'}process_name\" in"))
        assertTrue(command.contains("for pid in 1234 5678; do"))
        assertTrue(command.contains("/proc/${'$'}pid/cmdline"))
        assertTrue(command.contains("[ -d \"/proc/${'$'}pid\" ] || continue"))
        assertTrue(command.contains("Could not inspect target process mount namespace"))
        assertTrue(command.contains("namespace_id=\"${'$'}(readlink \"/proc/${'$'}pid/ns/mnt\""))
        assertTrue(command.contains("verified_namespace_id=\"${'$'}(readlink \"/proc/${'$'}pid/ns/mnt\""))
        assertTrue(command.contains("Target process mount namespace changed during verification"))
        assertEquals(2, command.split("if ! process_matches_package \"${'$'}pid\"; then").size - 1)
        assertTrue(command.contains("Target process identity changed during namespace verification"))
        assertTrue(command.contains("\"${'$'}package_name\"|\"${'$'}package_name\":*)"))
        assertTrue(command.contains("namespace_matches \"${'$'}pid\" || status=${'$'}?"))
        assertTrue(command.contains("Could not verify patched APK in target process namespace"))
        assertTrue(command.indexOf("exit \"${'$'}status\"") > command.indexOf("verified_namespace_id="))
        assertEquals(listOf(60L to "target process namespace verification"), shell.boundedOperations)
    }

    @Test
    fun `process identity verification scopes package names to the requested Android user`() = runBlocking {
        val shell = CapturingShell()
        RootMountNamespaces(shell).verifyProcesses(
            committedState().copy(userId = 10),
            listOf(1234)
        )

        val command = shell.commands.single()
        assertTrue(command.contains("pm list packages -U --user 10"))
        assertTrue(
            command.contains(
                "[ \"${'$'}process_uid\" -ge 1000000 ] && " +
                    "[ \"${'$'}process_uid\" -lt 1100000 ] || return 1"
            )
        )
    }

    @Test
    fun `running target process namespaces are verified against stock during recovery`() = runBlocking {
        val shell = CapturingShell()
        RootMountNamespaces(shell).verifyStockProcesses(PACKAGE, 0, TARGET, listOf(1234))

        val command = shell.commands.single()
        assertTrue(command.contains("package_name=${shellQuote(PACKAGE)}"))
        assertTrue(command.contains("pm list packages -U --user 0"))
        assertTrue(command.contains("process_matches_package"))
        assertTrue(command.contains("/proc/${'$'}pid/status"))
        assertTrue(command.contains("[ \"${'$'}process_uid\" -ge 0 ] && [ \"${'$'}process_uid\" -lt 100000 ] || return 1"))
        assertTrue(command.indexOf("process_uid=\"") < command.indexOf("case \"${'$'}process_name\" in"))
        assertTrue(command.contains("stock_path=${shellQuote(TARGET)}"))
        assertTrue(command.contains("stock_inode=\"${'$'}(stat -c '%d:%i' \"${'$'}stock_path\")\""))
        assertTrue(command.contains("[ -d \"/proc/${'$'}pid\" ] || continue"))
        assertTrue(command.contains("Could not inspect target process mount namespace"))
        assertTrue(command.contains("namespace_id=\"${'$'}(readlink \"/proc/${'$'}pid/ns/mnt\""))
        assertTrue(command.contains("verified_namespace_id=\"${'$'}(readlink \"/proc/${'$'}pid/ns/mnt\""))
        assertTrue(command.contains("Target process mount namespace changed during stock verification"))
        assertEquals(2, command.split("if ! process_matches_package \"${'$'}pid\"; then").size - 1)
        assertTrue(command.contains("Target process identity changed during stock namespace verification"))
        assertTrue(command.contains("nsenter --mount=\"/proc/${'$'}pid/ns/mnt\" -- stat -c '%d:%i'"))
        assertTrue(command.contains("still sees a non-stock APK"))
        assertEquals(listOf(60L to "target process stock namespace verification"), shell.boundedOperations)
    }

    @Test fun `stock verification accepts matching base and split inodes`() = stockProcess("equal", "app:split.apk")
    @Test fun `stock verification rejects different base inodes`() = stockProcess("differentBase", "app:base.apk")
    @Test fun `stock verification rejects different split inodes`() = stockProcess("differentSplit", "app:split.apk")
    @Test fun `stock verification rejects matching truncated base inodes`() = stockProcess("shortBase", "root:base.apk")
    @Test fun `stock verification rejects matching empty base inodes`() = stockProcess("emptyBase", "root:base.apk")
    @Test fun `stock verification rejects matching malformed base inodes`() = stockProcess("badBase", "root:base.apk")
    @Test fun `stock verification rejects matching truncated split inodes`() = stockProcess("shortSplit", "root:split.apk")
    @Test fun `stock verification rejects matching empty split inodes`() = stockProcess("emptySplit", "root:split.apk")
    @Test fun `stock verification rejects matching malformed split inodes`() = stockProcess("badSplit", "root:split.apk")
    @Test fun `stock verification rejects failed root base stat`() = stockProcess("failRootBase", "root:base.apk")
    @Test fun `stock verification rejects failed app base stat`() = stockProcess("failAppBase", "app:base.apk")
    @Test fun `stock verification rejects failed root split stat`() = stockProcess("failRootSplit", "root:split.apk")
    @Test fun `stock verification rejects failed app split stat`() = stockProcess("failAppSplit", "app:split.apk")
    @Test fun `stock verification rejects matching empty namespace links`() = stockProcess("emptyLink", "link")
    @Test fun `stock verification rejects matching malformed namespace links`() = stockProcess("badLink", "link")
    @Test fun `stock verification rejects a changed namespace`() = stockProcess("moved", "app:split.apk")

    private fun stockProcess(scenario: String, requiredRead: String) = runBlocking {
        val split = TARGET.substringBeforeLast('/') + "/split.apk"
        val reader = object : PackageStateReader by StaticPackageReader() {
            override suspend fun read(packageName: String, userId: Int) = RootPackageState(
                packageName, userId, installed = true, basePath = TARGET, baseSha256 = STOCK_HASH,
                splitPaths = listOf(split), splitSha256 = mapOf(split to STOCK_HASH)
            )
        }
        val shell = ProcessShell(scenario, split)
        val verifier = verifier(shell, reader)
        if (scenario == "equal") {
            verifier.verifyProcessStock(PACKAGE, 0, TARGET, listOf(1234))
            assertEquals(listOf("root:base.apk", "link", "app:base.apk", "root:split.apk", "app:split.apk", "link"), shell.reads)
        } else {
            val failure = assertFailsWith<RootCommandException>(scenario) {
                verifier.verifyProcessStock(PACKAGE, 0, TARGET, listOf(1234))
            }
            assertEquals(1, failure.result.status, failure.message)
            assertTrue(requiredRead in shell.reads, "$scenario: ${shell.reads}")
        }
    }

    @Test fun `matching empty process links cannot verify a patched mount`() = patchedProcess("emptyLink")
    @Test fun `matching malformed process links cannot verify a patched mount`() = patchedProcess("badDigits")
    @Test fun `matching empty process links cannot establish drift`() = patchedProcess("emptyLink", drift = true)
    @Test fun `matching malformed process links cannot establish drift`() = patchedProcess("badDigits", drift = true)
    @Test fun `earlier process drift cannot hide an unreadable sibling`() = patchedProcess("sibling", drift = true)

    @Test fun `patched process drift requires a valid stable namespace`() {
        patchedProcess("equal")
        patchedProcess("equal", drift = true)
        patchedProcess("moved", drift = true)
        patchedProcess("badClose", drift = true)
    }

    private fun patchedProcess(scenario: String, drift: Boolean = false) = runBlocking {
        val shell = ProcessShell(scenario, drift = drift)
        val state = committedState().copy(preserveStockAcrossBoot = false)
        val pids = if (scenario == "sibling") listOf(1234, 5678) else listOf(1234)
        val failure = runCatching { RootMountNamespaces(shell).verifyProcesses(state, pids) }.exceptionOrNull()
        if (scenario == "equal") {
            if (drift) assertTrue(failure is IllegalStateException && "mount mismatch" in failure.message.orEmpty())
            else assertEquals(null, failure)
        } else {
            assertTrue(failure is RootCommandException && failure.result.status == 1,
                "Inconclusive process link expected for $scenario: $failure, reads=${shell.reads}")
        }
        val links = when (scenario) {
            "emptyLink", "badDigits" -> 1
            "sibling" -> 3
            else -> 2
        }
        assertEquals(links, shell.reads.count { it == "link" })
        assertEquals(links > 1, "table" in shell.reads)
    }

    private class ProcessShell(
        private val scenario: String,
        private val split: String = "",
        private val drift: Boolean = false
    ) : RootShellGateway {
        val reads = mutableListOf<String>()

        override suspend fun run(command: String): RootCommandResult {
            val mocks = """
                exec 3>&1
                pm() { echo 'package:$PACKAGE uid:10123'; }
                readlink() {
                  echo link >&3
                  if [ "${'$'}1" = proc/5678/ns/mnt ]; then echo 'mnt:[bad]'; return; fi
                  [ "${'$'}1" = proc/1234/ns/mnt ] || exit 99
                  case "$scenario" in
                    emptyLink) return 0 ;;
                    badLink) echo 'mnt:[]'; return ;;
                    badDigits) echo 'mnt:[bad]'; return ;;
                    badClose) [ ! -f seen ] || { echo 'mnt:[bad]'; return; }; : > seen ;;
                    moved) [ ! -f seen ] || { echo 'mnt:[456]'; return; }; : > seen ;;
                  esac
                  echo 'mnt:[123]'
                }
                stat() { inode root "${'$'}@"; }
                nsenter() {
                  [ "${'$'}1" = --mount=proc/1234/ns/mnt ] && [ "${'$'}2" = -- ] || exit 99
                  if [ "${'$'}3" = awk ]; then
                    echo table >&3
                    echo '${if (drift) "0:0" else "1:1"}'
                    return
                  fi
                  [ "${'$'}3" = stat ] || exit 99
                  shift 3
                  inode app "${'$'}@"
                }
                inode() {
                  [ "${'$'}#" = 4 ] && [ "${'$'}2" = -c ] && [ "${'$'}3" = '%d:%i' ] || exit 99
                  case "${'$'}4" in
                    '$TARGET'|'${RootPaths.moduleApk(PACKAGE)}') value=1:23 ;;
                    '$split') value=1:45 ;;
                    *) exit 99 ;;
                  esac
                  echo "${'$'}1:${'$'}{4##*/}" >&3
                  case "$scenario:${'$'}1:${'$'}{4##*/}" in
                    shortBase:*:base.apk|shortSplit:*:split.apk) echo '1:' ;;
                    emptyBase:*:base.apk|emptySplit:*:split.apk) return 0 ;;
                    badBase:*:base.apk|badSplit:*:split.apk) echo '1:2:3' ;;
                    differentBase:app:base.apk|differentSplit:app:split.apk) echo '1:99' ;;
                    failRootBase:root:base.apk|failAppBase:app:base.apk|failRootSplit:root:split.apk|failAppSplit:app:split.apk)
                      echo "${'$'}value"; return 1 ;;
                    *) echo "${'$'}value" ;;
                  esac
                }
                readonly -f pm readlink stat nsenter inode
            """.trimIndent()
            val dir = Files.createTempDirectory("stock-process-test-").toFile()
            try {
                val proc = File(dir, "proc/1234")
                File(proc, "ns").mkdirs()
                File(proc, "ns/mnt").createNewFile()
                if (scenario == "sibling") {
                    File(dir, "proc/5678/ns").mkdirs()
                    File(dir, "proc/5678/ns/mnt").createNewFile()
                }
                File(proc, "cmdline").writeText("$PACKAGE\u0000")
                File(proc, "status").writeText("Uid:\t10123\n")
                val result = runNamespaceScript(dir, mocks, command.replace("/proc/", "proc/"))
                reads += result.stdout
                return result
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `foreign only zygote mounts are left untouched during cleanup`() = runBlocking {
        val shell = CapturingShell()
        RootMountNamespaces(shell).removeOwned(PACKAGE, setOf(TARGET))

        val command = shell.commands.single()
        assertTrue(command.contains("live_zygote_pids"))
        assertFalse(command.contains("pidof zygote64 2>/dev/null || true"))
        assertFalse(command.contains("validate_zygote \"${'$'}pid\" || continue"))
        assertTrue(command.contains("namespace_layer_counts"))
        assertTrue(command.contains("visible_layer_is_owned \"${'$'}pid\" \"${'$'}target\" \"${'$'}counts\""))
        assertTrue(command.contains("Foreign ${'$'}namespace_label mount covers a UPM layer"))
        assertTrue(command.contains("Failed to unmount ${'$'}target in ${'$'}namespace_label namespace ${'$'}pid"))
        assertTrue(command.contains("nsenter --mount=\"/proc/${'$'}pid/ns/mnt\" -- umount"))
        assertFalse(command.contains("nsenter -t"))
        assertTrue(command.contains("if [ 0 = 1 ]; then"))
        assertTrue(command.contains("max_attempts=8"))
        assertEquals(listOf(60L to "Zygote namespace cleanup"), shell.boundedOperations)
    }

    @Test
    fun `cleanup also removes owned mounts inherited by the Manager process`() = runBlocking {
        val shell = CapturingShell()
        RootMountNamespaces(shell, managerPid = 4242).removeOwned(PACKAGE, setOf(TARGET))

        val command = shell.commands.single()
        assertTrue(command.contains("if [ -r /proc/4242/ns/mnt ]; then cleanup_namespace 4242 Manager ${shellQuote(TARGET)}; fi"))
        assertTrue(command.contains("cleanup_namespace \"${'$'}pid\" Zygote"))
    }

    @Test
    fun `explicit recovery permits lazy detach in Zygote namespaces`() = runBlocking {
        val shell = CapturingShell()

        RootMountNamespaces(shell).removeOwned(PACKAGE, setOf(TARGET), allowLazyRecovery = true)

        val command = shell.commands.single()
        assertTrue(command.contains("if [ 1 = 1 ]; then"))
        assertTrue(command.contains("max_attempts=16"))
        assertTrue(command.contains("visible_layer_is_owned \"${'$'}pid\" \"${'$'}target\" \"${'$'}counts\" \"${'$'}@\" ||"))
        assertTrue(command.contains("${'$'}namespace_label mount ownership changed before lazy unmount"))
        assertTrue(command.contains("nsenter --mount=\"/proc/${'$'}pid/ns/mnt\" -- umount -l"))
        assertTrue(command.contains("URV_LAZY_UNMOUNT:%s"))
    }

    @Test fun `cleanup rejects diagnostic output on a missing ABI`() = rejectedCleanup("diagnostic")
    @Test fun `cleanup rejects malformed shared namespace links`() = rejectedCleanup("badShared")
    @Test fun `cleanup rejects an incomplete lazy recheck`() = rejectedCleanup("lazyBadTable", "detach:101")
    @Test fun `cleanup rejects a failed sibling ABI query`() = rejectedCleanup("failed")
    @Test fun `cleanup rejects partial pidof output`() = rejectedCleanup("partial")
    @Test fun `cleanup rejects successful empty pidof`() = rejectedCleanup("empty")
    @Test fun `cleanup rejects successful blank pidof`() = rejectedCleanup("blank")
    @Test fun `cleanup requires a live Zygote`() = rejectedCleanup("absent")
    @Test fun `cleanup rejects malformed PID lists`() = rejectedCleanup("malformed")
    @Test fun `cleanup rejects an unreadable identity`() = rejectedCleanup("unreadable")
    @Test fun `cleanup rejects a non Zygote identity`() = rejectedCleanup("notZygote")
    @Test fun `cleanup rejects a failed closing query`() = rejectedCleanup("closingFailure")
    @Test fun `cleanup rejects PID churn`() = rejectedCleanup("unstable")
    @Test fun `cleanup rejects a failed namespace link`() = rejectedCleanup("failedLink")
    @Test fun `cleanup rejects an empty namespace link`() = rejectedCleanup("emptyLink")
    @Test fun `cleanup rejects an empty root link`() = rejectedCleanup("emptyRoot")
    @Test fun `cleanup rejects a namespace change before detach`() = rejectedCleanup("moved")
    @Test fun `cleanup rejects an identity change before detach`() = rejectedCleanup("reused")
    @Test fun `cleanup rejects a failed mount table read`() = rejectedCleanup("readFailure")
    @Test fun `cleanup rejects a partial mount table read`() = rejectedCleanup("partialRead")
    @Test fun `cleanup rejects an empty mount table`() = rejectedCleanup("emptyTable")
    @Test fun `cleanup rejects a malformed mount table`() = rejectedCleanup("badTable")
    @Test fun `cleanup rejects a rootless mount table`() = rejectedCleanup("rootless")
    @Test fun `cleanup rejects duplicate mount IDs`() = rejectedCleanup("duplicate")
    @Test fun `cleanup rejects empty ownership output`() = rejectedCleanup("emptyCounts")
    @Test fun `cleanup rejects impossible ownership counts`() = rejectedCleanup("badCounts")
    @Test fun `cleanup rejects an unreadable final snapshot`() = rejectedCleanup("finalFailure", "detach:101", "detach:202")
    @Test fun `cleanup rechecks previously cleared targets`() = rejectedCleanup("returned", "detach:101", "detach:202")
    @Test fun `cleanup refuses lazy detach after namespace change`() = rejectedCleanup("lazyMove", "detach:101")
    @Test fun `cleanup refuses lazy detach after foreign replacement`() = rejectedCleanup("lazyForeign", "detach:101")
    @Test fun `cleanup refuses a foreign layer covering a UPM bind`() = rejectedCleanup("mixed")

    private fun rejectedCleanup(scenario: String, vararg attempts: String) = runBlocking {
        val shell = ZygoteShell(scenario)
        val failure = assertFailsWith<RootCommandException> {
            RootMountNamespaces(shell).removeOwned(PACKAGE, setOf(TARGET), allowLazyRecovery = true)
        }
        assertEquals(1, failure.result.status, failure.message)
        assertEquals(attempts.toList(), shell.mutations, scenario)
    }

    @Test
    fun `cleanup retries with a new complete snapshot`() = runBlocking {
        val shell = ZygoteShell("failed")
        val namespaces = RootMountNamespaces(shell)
        assertFailsWith<RootCommandException> { namespaces.removeOwned(PACKAGE, setOf(TARGET)) }
        assertTrue(shell.mutations.isEmpty())
        shell.scenario = "dual"
        assertEquals(emptyList(), namespaces.removeOwned(PACKAGE, setOf(TARGET)))
        assertEquals(listOf("detach:101", "detach:202"), shell.mutations)
    }

    @Test
    fun `cleanup peels owned binds once per private namespace and leaves foreign layers alone`() = runBlocking {
        for ((scenario, detached) in mapOf(
            "single64" to listOf(101), "single32" to listOf(202), "shared" to listOf(101),
            "sharedRoot" to listOf(202), "foreign" to listOf(202), "deleted" to listOf(101, 202)
        )) {
            val shell = ZygoteShell(scenario)
            assertEquals(emptyList(), RootMountNamespaces(shell).removeOwned(PACKAGE, setOf(TARGET)), scenario)
            assertEquals(detached.map { "detach:$it" }, shell.mutations, scenario)
            if (scenario == "sharedRoot") assertFalse(101 in shell.inspected)
        }
    }

    @Test
    fun `cleanup matches escaped targets in mountinfo`() = runBlocking {
        val shell = ZygoteShell("escaped")
        RootMountNamespaces(shell).removeOwned(PACKAGE, setOf("/data/app/example app/base.apk"))
        assertEquals(listOf("detach:101", "detach:202"), shell.mutations)
    }

    @Test
    fun `cleanup reports a verified lazy detach`() = runBlocking {
        val shell = ZygoteShell("lazy")
        val detached = RootMountNamespaces(shell).removeOwned(PACKAGE, setOf(TARGET), allowLazyRecovery = true)
        assertEquals(listOf(TARGET), detached)
        assertEquals(listOf("detach:101", "lazy:101", "detach:202"), shell.mutations)
    }

    private fun committedState() = RootCommittedState(
        transactionId = "tx",
        packageName = PACKAGE,
        userId = 0,
        versionName = "1",
        versionCode = 1,
        signerSha256 = "signer",
        stockPath = TARGET,
        stockSha256 = STOCK_HASH,
        patchedPath = RootPaths.moduleApk(PACKAGE),
        patchedSha256 = PATCHED_HASH,
        stockShadowPath = RootPaths.moduleStockApk(PACKAGE),
        stockShadowSha256 = STOCK_HASH,
        preserveStockAcrossBoot = true,
        topology = "SINGLE",
        committedAtEpochMs = 1
    )

    private fun verifier(
        shell: RootShellGateway,
        packageReader: PackageStateReader = StaticPackageReader()
    ) = RootMountVerifier(
        shell,
        MountTableReader(shell),
        packageReader,
        RootMountNamespaces(shell)
    )

    private class NoMountShell(
        val shadow: RootCommandResult = RootCommandResult(0, listOf(STOCK_HASH), emptyList()),
        val listing: RootCommandResult = RootCommandResult(1, emptyList(), emptyList())
    ) : RootShellGateway {
        var listings = 0
        override suspend fun run(command: String): RootCommandResult = when {
            command.contains("find ${shellQuote(RootPaths.module(PACKAGE))}") -> {
                listings++
                listing
            }
            command == "cat /proc/self/mountinfo" ->
                RootCommandResult(0, listOf(ROOT_ROW), emptyList())
            command.startsWith("for nm in") ->
                RootCommandResult(
                    0,
                    listOf("/data/adb/modules/nomount/bin/nm 22 (605)"),
                    emptyList()
                )
            command.endsWith(" rule list") ->
                RootCommandResult(
                    0,
                    listOf("$TARGET -> ${RootPaths.moduleApk(PACKAGE)} [UID: 0-4294967295 excl 1000]"),
                    emptyList()
                )
            command.startsWith("sha256sum") -> shadow
            else -> RootCommandResult(0, emptyList(), emptyList())
        }
    }

    private class MountShell(
        private val target: String,
        private val source: String = RootPaths.moduleApk(PACKAGE),
        private val failNormalUnmount: Boolean = false,
        private val mountLayers: Int = 1,
        private val includeForeignLayer: Boolean = false,
        private val exposeSourcePath: Boolean = true,
        private val opaqueSource: Boolean = false,
        private val foreignLayerOnMountTableRead: Int? = null,
        private val dropUrvMountOnFailedNormalUnmount: Boolean = false,
        mountLayerSources: List<String>? = null
    ) : RootShellGateway {
        val commands = mutableListOf<String>()
        private val remainingUrvSources =
            (mountLayerSources ?: List(mountLayers) { source }).toMutableList()
        private var foreignLayerMounted = includeForeignLayer
        private var mountTableReads = 0
        val mounted: Boolean get() = remainingUrvSources.isNotEmpty() || foreignLayerMounted

        private fun inodeFor(path: String): String = when (path) {
            RootPaths.moduleStockApk(PACKAGE) -> "6:6"
            RootPaths.moduleApk(PACKAGE),
            "${RootPaths.LEGACY}/$PACKAGE/$PACKAGE.apk",
            "${RootPaths.rollbackModule(PACKAGE)}/$PACKAGE.apk",
            "${RootPaths.rollbackModule(PACKAGE)}/$PACKAGE-stock.apk",
            "${RootPaths.backup(PACKAGE)}/module/$PACKAGE.apk",
            "${RootPaths.backup(PACKAGE)}/module/$PACKAGE-stock.apk" -> "7:7"
            else -> "8:8"
        }

        override suspend fun run(command: String): RootCommandResult {
            commands += command
            return when {
                command == "cat /proc/self/mountinfo" -> {
                    mountTableReads++
                    if (mountTableReads == foreignLayerOnMountTableRead) foreignLayerMounted = true
                    val lines = if (mounted) {
                        val urv = remainingUrvSources.mapIndexed { index, layerSource ->
                            val root = if (opaqueSource || exposeSourcePath) {
                                "/"
                            } else {
                                layerSource.removePrefix("/data")
                            }
                            val mountedSource = if (exposeSourcePath && !opaqueSource) layerSource else "/dev/block/dm-3"
                            "${42 + index} 1 0:1 $root $target rw - ext4 $mountedSource rw"
                        }
                        if (foreignLayerMounted) {
                            urv + "99 1 0:2 / $target rw - none /data/adb/modules/other/payload.apk rw"
                        } else {
                            urv
                        }
                    } else {
                        emptyList()
                    }
                    RootCommandResult(0, listOf(ROOT_ROW) + lines, emptyList())
                }
                command.startsWith("stat -c") -> {
                    when {
                        command.contains(shellQuote(target)) && foreignLayerMounted ->
                            RootCommandResult(0, listOf("8:8"), emptyList())
                        command.contains(shellQuote(target)) && remainingUrvSources.isNotEmpty() ->
                            RootCommandResult(0, listOf(inodeFor(remainingUrvSources.last())), emptyList())
                        else -> {
                            val existing = remainingUrvSources + RootPaths.moduleApk(PACKAGE) +
                                RootPaths.moduleStockApk(PACKAGE)
                            val requested = Regex("'([^']*)'").findAll(command)
                                .map { it.groupValues[1] }.filter { it.startsWith('/') }.toList()
                            RootCommandResult(
                                if (requested.all { it in existing }) 0 else 1,
                                requested.filter { it in existing }.map(::inodeFor),
                                emptyList()
                            )
                        }
                    }
                }
                command.startsWith("sha256sum") &&
                    command.contains(shellQuote(RootPaths.moduleStockApk(PACKAGE))) ->
                    RootCommandResult(0, listOf(STOCK_HASH), emptyList())
                command.startsWith("umount -l") -> {
                    if (foreignLayerMounted) {
                        foreignLayerMounted = false
                    } else if (remainingUrvSources.isNotEmpty()) {
                        remainingUrvSources.removeAt(remainingUrvSources.lastIndex)
                    }
                    RootCommandResult(0, emptyList(), emptyList())
                }
                command.startsWith("umount ") && failNormalUnmount -> {
                    if (dropUrvMountOnFailedNormalUnmount && remainingUrvSources.isNotEmpty()) {
                        remainingUrvSources.removeAt(remainingUrvSources.lastIndex)
                    }
                    RootCommandResult(1, emptyList(), listOf("busy"))
                }
                command.startsWith("umount ") -> {
                    if (foreignLayerMounted) {
                        foreignLayerMounted = false
                    } else if (remainingUrvSources.isNotEmpty()) {
                        remainingUrvSources.removeAt(remainingUrvSources.lastIndex)
                    }
                    RootCommandResult(0, emptyList(), emptyList())
                }
                else -> RootCommandResult(0, emptyList(), emptyList())
            }
        }
    }

    // Run the generated script, including discovery and identity validation. Only the device commands are fakes.
    private class ZygoteShell(var scenario: String) : RootShellGateway {
        val inspected = mutableListOf<Int>()
        val mutations = mutableListOf<String>()
        var status = -1

        override suspend fun run(command: String): RootCommandResult {
            val mocks = """
                exec 3>&1
                pidof() {
                  [ "$scenario" != absent ] || return 1
                  [ "$scenario" != finalFailure ] || [ ! -f removed-202 ] || return 2
                  if [ "${'$'}1" = zygote64 ]; then
                    [ "$scenario" != single32 ] || return 1
                    echo 101
                    return
                  fi
                  # Command substitutions run in subshells. Keep the snapshot number across calls.
                  n=0
                  [ ! -f count ] || read -r n < count
                  n=${'$'}((n + 1))
                  echo "${'$'}n" > count
                  case "$scenario:${'$'}n" in
                    diagnostic:*) echo 'permission denied' >&2; return 1 ;;
                    single64:*) return 1 ;;
                    postBind:1|postBind:2) echo 202 ;;
                    failed:*) return 42 ;;
                    closingFailure:2|postBind:*) return 2 ;;
                    partial:*) echo 202; return 1 ;;
                    empty:*) return 0 ;;
                    blank:*) echo '   ' ;;
                    malformed:*) echo '202 invalid' ;;
                    churn:1) echo 202 ;;
                    churn:*) echo 303 ;;
                    unstable:*) if [ "${'$'}((n % 2))" = 1 ]; then echo 202; else echo 303; fi ;;
                    *) echo 202 ;;
                  esac
                }
                readlink() {
                  case "$scenario:${'$'}1" in
                    badShared:*) echo 'mnt:[]' ;;
                    failedLink:/proc/202/*) return 1 ;;
                    emptyLink:/proc/202/*|emptyRoot:/proc/self/*) return 0 ;;
                    sharedRoot:/proc/101/*|*:/proc/self/*) echo 'mnt:[1]' ;;
                    shared:/proc/202/*) echo 'mnt:[101]' ;;
                    moved:/proc/101/*|lazyMove:/proc/101/*)
                      if [ -f changed ]; then echo 'mnt:[999]'; else echo 'mnt:[101]'; fi ;;
                    *) link="${'$'}{1#/proc/}"; echo "mnt:[${'$'}{link%%/*}]" ;;
                  esac
                }
                cat() {
                  case "$scenario:${'$'}1" in
                    reused:/proc/101/*) [ ! -f changed ] || { echo unrelated; return; } ;;
                    notZygote:/proc/202/*) echo unrelated; return ;;
                  esac
                  case "${'$'}1" in
                    /proc/101/cmdline) echo zygote64 ;;
                    /proc/202/cmdline) [ "$scenario" != unreadable ] || return 1; echo zygote ;;
                    /proc/303/cmdline) echo zygote ;;
                    *) return 1 ;;
                  esac
                }
                stat() { echo 9:9; }
                chcon() { echo label >&3; }
                mount() { echo bind >&3; [ "$scenario" != rejected ]; }
                umount() { exit 99; }
                sleep() { :; }
                sha256sum() { echo "$STOCK_HASH  shadow.apk"; [ "$scenario" != shadowHash ]; }
                table() {
                  [ "$scenario:${'$'}ns" != emptyTable:101 ] || return 0
                  [ "$scenario" != lazyBadTable ] || [ ! -f changed ] || return 0
                  [ "$scenario:${'$'}ns" = rootless:101 ] || echo '$ROOT_ROW'
                  [ "${'$'}ns" != root ] || return 0
                  if [ -f "removed-${'$'}ns" ]; then
                    [ "$scenario:${'$'}ns" = returned:101 ] && [ -f removed-202 ] || return 0
                  fi
                  case "$scenario:${'$'}ns" in
                    escaped:*) printf '%s\n' '19 1 8:1 / /data/app/example\040app/base.apk rw - ext4 ${RootPaths.moduleApk(PACKAGE)} rw'; return ;;
                    duplicate:101) echo '$ROOT_ROW' ;;
                    deleted:*) echo '19 1 8:1 ${RootPaths.moduleApk(PACKAGE).removePrefix("/data")}\040(deleted) $TARGET rw - ext4 /dev/dm-1 rw'; return ;;
                    mixed:101) echo '19 1 8:1 / $TARGET rw - ext4 /foreign rw' ;;
                    lazyForeign:101) if [ -f changed ]; then echo '19 1 8:1 / $TARGET rw - ext4 /foreign rw'; return; fi ;;
                    badTable:101) echo '19 1 8:1 / $TARGET rw - ext4'; return ;;
                    foreign:101|conflictThenError:101) echo '19 1 8:1 / $TARGET rw - ext4 /foreign rw'; return ;;
                    drift:202|closingFailure:202|churn:202|unstable:202|mixedFailure:101) return 0 ;;
                    clear:101|finalStat:101) [ -f mirrored ] || return 0 ;;
                    shadow*:*)
                      echo '19 1 8:1 / $TARGET rw - ext4 shadow.apk rw'
                      if [ "${'$'}ns" = 101 ] && [ ! -f mirrored ]; then return 0; fi ;;
                  esac
                  echo '20 1 8:1 / $TARGET rw shared:7 - ext4 ${RootPaths.moduleApk(PACKAGE)} rw'
                }
                nsenter() {
                  ns="${'$'}{1#--mount=/proc/}"
                  ns="${'$'}{ns%%/*}"
                  [ "${'$'}ns" != "${'$'}${'$'}" ] || ns=root
                  [ "$scenario:${'$'}ns" != shared:202 ] || ns=101
                  read -r snapshot < count
                  case "${'$'}3" in
                    umount)
                      if [ "${'$'}4" = -l ]; then
                        [ "${'$'}5" = '$TARGET' ] || exit 99
                        echo "lazy:${'$'}ns" >&3
                      else
                        expected='$TARGET'
                        [ "$scenario" != escaped ] || expected='/data/app/example app/base.apk'
                        [ "${'$'}4" = "${'$'}expected" ] || exit 99
                        echo "detach:${'$'}ns" >&3
                        case "$scenario:${'$'}ns" in lazy*:101) : > changed; return 1 ;; esac
                      fi
                      : > "removed-${'$'}ns" ;;
                    stat)
                      case "$scenario:${'$'}ns:${'$'}snapshot:${'$'}6" in
                        splitRead:101:*:*/split.apk|rootSplit:root:*:*/split.apk|lateSplit:101:3:*/split.apk) return 1 ;;
                        splitInvalid:101:*:*/split.apk) echo invalid; return ;;
                        splitMismatch:101:*:*/split.apk) echo 8:8; return ;;
                        inodeRead:101:*:$TARGET|shadowRead:101:*:$TARGET|finalStat:101:3:$TARGET) return 1 ;;
                      esac
                      echo 9:9 ;;
                    awk)
                      [ "${'$'}ns" = root ] || echo "${'$'}1" >&3
                      case "$scenario:${'$'}ns:${'$'}snapshot" in
                        moved:101:2|reused:101:2) : > changed ;;
                        emptyCounts:101:*) [ -f removed-101 ] || return 0 ;;
                        badCounts:101:*) echo 0:1; return ;;
                        readFailure:202:*|mixedFailure:202:*|firstRead:101:*|rootRead:root:*|lateRead:101:3) return 1 ;;
                        partialRead:202:*|conflictThenError:202:*) echo 0:0; return 1 ;;
                      esac
                      # Run the generated awk against the fixture, never the host mount table.
                      shift 2
                      for last do :; done
                      [ "${'$'}last" = /proc/self/mountinfo ] || exit 99
                      table | command "${'$'}{@:1:${'$'}#-1}" ;;
                    mount) echo mirror >&3; : > mirrored ;;
                    *) exit 99 ;;
                  esac
                }
                readonly -f pidof readlink cat stat chcon mount umount sleep sha256sum table nsenter
            """.trimIndent()
            val dir = Files.createTempDirectory("zygote-test-").toFile()
            try {
                File(dir, "shadow.apk").createNewFile()
                val result = runNamespaceScript(dir, mocks, command)
                val lines = result.stdout
                status = result.status
                inspected += lines.filter { it.startsWith("--mount=/proc/") }.map { it.split('/')[2].toInt() }
                mutations += lines.filter {
                    it == "label" || it == "bind" || it == "mirror" || it.startsWith("detach:") || it.startsWith("lazy:")
                }
                return result
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private class CapturingShell : RootShellGateway {
        val commands = mutableListOf<String>()
        val boundedOperations = mutableListOf<Pair<Long, String>>()

        override suspend fun run(command: String): RootCommandResult {
            commands += command
            return RootCommandResult(0, emptyList(), emptyList())
        }

        override suspend fun runBounded(
            command: String,
            timeoutSeconds: Long,
            operation: String
        ): RootCommandResult {
            boundedOperations += timeoutSeconds to operation
            return run(command)
        }
    }

    private class MatchingPackageReader(
        private val expected: RootCommittedState
    ) : PackageStateReader {
        override suspend fun installedUserIds(packageName: String): Set<Int> = setOf(expected.userId)

        override suspend fun read(packageName: String, userId: Int) = RootPackageState(
            packageName = expected.packageName,
            userId = expected.userId,
            installed = true,
            versionName = expected.versionName,
            versionCode = expected.versionCode,
            signerSha256 = expected.signerSha256,
            basePath = expected.stockPath,
            baseSha256 = expected.patchedSha256,
            enabled = expected.enabled,
            launcherResolvable = expected.launcherResolvable
        )

        override fun inspect(file: File): RootArtifactState = error("not used")
        override suspend fun waitForStable(expected: RootPackageState, consecutiveReads: Int) = expected
        override suspend fun runningPids(packageName: String): List<Int> = emptyList()
        override suspend fun waitUntilStopped(packageName: String, timeoutMs: Long): Boolean = true
    }

    private class StaticPackageReader : PackageStateReader {
        override suspend fun installedUserIds(packageName: String): Set<Int> = setOf(0)
        override suspend fun read(packageName: String, userId: Int) = RootPackageState(packageName, userId, false)
        override fun inspect(file: File): RootArtifactState = error("not used")
        override suspend fun waitForStable(expected: RootPackageState, consecutiveReads: Int) = expected
        override suspend fun runningPids(packageName: String): List<Int> = emptyList()
        override suspend fun waitUntilStopped(packageName: String, timeoutMs: Long): Boolean = true
    }

    private companion object {
        fun runNamespaceScript(dir: File, mocks: String, command: String): RootCommandResult {
            val bash = System.getenv("URV_TEST_SHELL")
                ?: File("C:/Program Files/Git/bin/bash.exe").takeIf { it.isFile }?.path ?: "bash"
            val process = ProcessBuilder(bash, "--posix", "-s").directory(dir).redirectErrorStream(true).start()
            process.outputStream.bufferedWriter().use { it.write("$mocks\n$command\n") }
            val lines = process.inputStream.bufferedReader().readLines()
            return RootCommandResult(process.waitFor(), lines, emptyList())
        }

        const val ROOT_ROW = "1 0 0:1 / / rw,relatime shared:1 - rootfs rootfs rw"
        const val PACKAGE = "com.example.app"
        const val TARGET = "/data/app/com.example.app/base.apk"
        const val STOCK_HASH =
            "1111111111111111111111111111111111111111111111111111111111111111"
        const val PATCHED_HASH =
            "2222222222222222222222222222222222222222222222222222222222222222"
    }
}
