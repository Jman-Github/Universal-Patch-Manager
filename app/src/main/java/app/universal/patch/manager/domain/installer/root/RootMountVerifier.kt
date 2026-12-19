package app.universal.patch.manager.domain.installer.root

class RootMountVerifier(
    private val shell: RootShellGateway,
    private val mountTableReader: MountTableReader,
    private val packageStateReader: PackageStateReader,
    private val namespaces: RootMountNamespaces,
    private val noMount: RootNoMount = RootNoMount(shell)
) : RootMountVerification {
    override suspend fun checkRedirectOwnership(packageName: String, targets: Set<String>) {
        require(targets.all(::isSafeApkPath)) { "Unsafe APK mount target" }
        // Both an empty target and our own redirect are safe to prepare for cleanup.
        for (target in targets) noMount.verifiedRedirect(target, RootPaths.moduleApk(packageName))
    }

    override suspend fun mountEverywhere(expected: RootCommittedState) {
        // NoMount redirects in the kernel and leaves the mount table clean. Fall back
        // to UPM's bind-mount path when the driver or its scoped-rule protocol is absent.
        if (expected.preferNoMount && noMount.redirect(expected.stockPath, expected.patchedPath)) return
        if (!expected.preferNoMount) check(!inspectRootState { noMount.anyRule(setOf(expected.stockPath)) }) {
            "Cannot bind mount over an existing NoMount redirect"
        }
        namespaces.mount(expected)
    }
    override suspend fun verifyTargetsClear(targets: Set<String>) {
        require(targets.all(::isSafeApkPath)) { "Unsafe APK mount target" }
        check(!noMount.anyRule(targets)) { "APK mount target still has a NoMount redirect" }
        val occupied = mountTableReader.mountsAt(targets)
        check(occupied.isEmpty()) {
            "APK mount target is occupied by another mount: " +
                occupied.joinToString { entry ->
                    "${entry.mountPoint} (mountId=${entry.mountId}, " +
                        "root=${entry.root}, source=${entry.source})"
                }
        }
    }

    override suspend fun findUrvMounts(
        packageName: String,
        extraTargets: Set<String>
    ): List<MountInfoEntry> {
        require(extraTargets.all(::isSafeApkPath)) { "Unsafe mount target in transaction state" }
        return findUrvMounts(packageName, mountTableReader.read())
    }

    private suspend fun findUrvMounts(
        packageName: String,
        mountTable: List<MountInfoEntry>,
        includeCompeting: Boolean = false
    ): List<MountInfoEntry> {
        val sources = urvSources(packageName, includeCompeting)
        var sourceInodes: Set<String>? = null
        val owned = linkedSetOf<MountInfoEntry>()
        mountTable.filter { isSafeApkPath(it.mountPoint) }
            .groupBy(MountInfoEntry::mountPoint)
            .forEach { (target, layers) ->
                val directlyOwned = layers.filter { entry ->
                    normalizedMountPath(entry.root) in sources ||
                        normalizedMountPath(entry.source) in sources
                }
                owned += directlyOwned

                // Current UPM mounts expose their module path directly in mountinfo. Only
                // pay for inode probes when the visible layer cannot be identified by path,
                // which keeps ordinary mount/remount cleanup from issuing many redundant
                // stat calls across every APK mount on the device.
                val visibleLayer = layers.maxByOrNull(MountInfoEntry::mountId)
                if (visibleLayer != null && visibleLayer !in directlyOwned) {
                    val inodes = sourceInodes ?: knownSourceInodes(packageName, includeCompeting)
                        .also { sourceInodes = it }
                    if (inode(target) in inodes) {
                        owned += visibleLayer
                    }
                }
            }
        return mountTable.filter { it in owned }
    }

    private fun urvSources(packageName: String, includeCompeting: Boolean): Set<String> = buildSet {
        listOf(
            RootPaths.moduleApk(packageName),
            RootPaths.moduleStockApk(packageName),
            "${RootPaths.legacyPackage(packageName)}/$packageName.apk",
            "${RootPaths.rollbackModule(packageName)}/$packageName.apk",
            "${RootPaths.rollbackModule(packageName)}/$packageName-stock.apk",
            "${RootPaths.backup(packageName)}/module/$packageName.apk",
            "${RootPaths.backup(packageName)}/module/$packageName-stock.apk"
        ).let { sources ->
            if (includeCompeting) sources + RootPaths.competingPayloads(packageName) else sources
        }.forEach { source ->
            add(source)
            // mountinfo records the root inside the /data filesystem, not the
            // absolute Android path, for bind mounts backed by /data.
            if (source.startsWith("/data/")) add(source.removePrefix("/data"))
        }
    }

    private suspend fun visibleTargetIsUrv(target: String, sourceInodes: Set<String>): Boolean {
        val targetInode = inode(target) ?: return false
        return targetInode in sourceInodes
    }

    private suspend fun knownSourceInodes(packageName: String, includeCompeting: Boolean): Set<String> {
        // Only the set of identities matters here, not which path produced each one.
        // Probe all candidates in one bounded job, including legacy and mountinfo aliases.
        // Missing candidates are expected: stat still prints identities for existing files
        // even when another operand fails. Never retain these across discovery calls.
        val paths = urvSources(packageName, includeCompeting).joinToString(" ", transform = ::shellQuote)
        val result = shell.runIsolatedBounded(
            "stat -c '%d:%i' $paths 2>/dev/null",
            METADATA_TIMEOUT_SECONDS,
            "root mount source inode checks"
        )
        return result.stdout.map(String::trim).filter { it.matches(INODE_PATTERN) }.toSet()
    }

    override suspend fun removeAllUrvMounts(
        packageName: String,
        extraTargets: Set<String>,
        allowLazyRecovery: Boolean,
        includeCompeting: Boolean
    ): List<String> {
        require(extraTargets.all(::isSafeApkPath)) { "Unsafe mount target in transaction state" }
        // A redirect must be lifted before the bind layers, or the stock APK stays
        // patched for every UID while PackageManager is being reconciled.
        noMount.removeRules(extraTargets, RootPaths.moduleApk(packageName))
        check(!noMount.anyRule(extraTargets)) {
            "NoMount redirect remained after cleanup: ${extraTargets.joinToString()}"
        }
        val lazyUnmounts = mutableListOf<String>()
        val inodesByScope = mutableMapOf<Boolean, Set<String>>()
        fun includesCompetitor(target: String) = includeCompeting && target in extraTargets
        suspend fun visibleLayerIsOwned(target: String): Boolean {
            val scope = includesCompetitor(target)
            val inodes = inodesByScope.getOrPut(scope) { knownSourceInodes(packageName, scope) }
            return visibleTargetIsUrv(target, inodes)
        }
        suspend fun revalidateOwnedMountRemains(target: String): Boolean {
            val latestMountTable = mountTableReader.read()
            val allAtTarget = latestMountTable.filter { it.mountPoint == target }
            val urvAtTarget = findUrvMounts(packageName, allAtTarget, includesCompetitor(target))
            if (urvAtTarget.isEmpty()) return false
            if (allAtTarget.size != urvAtTarget.size) {
                check(visibleLayerIsOwned(target)) {
                    "Foreign mount layer shares UPM target $target; refusing to lazily unmount another owner's layer"
                }
            }
            return true
        }
        suspend fun findCleanupMounts(): List<MountInfoEntry> {
            val table = mountTableReader.read()
            if (!includeCompeting) return findUrvMounts(packageName, table)
            val (currentTargets, otherTargets) = table.partition { it.mountPoint in extraTargets }
            return findUrvMounts(packageName, currentTargets, includeCompeting = true) +
                findUrvMounts(packageName, otherTargets)
        }
        val targets = findCleanupMounts()
            .map { it.mountPoint }
            .distinct()
            .sortedByDescending(String::length)
        lazyUnmounts += namespaces.removeOwned(
            packageName,
            extraTargets + targets,
            allowLazyRecovery,
            competingTargets = if (includeCompeting) extraTargets else emptySet()
        )
        for (target in targets) {
            var unmountAttempts = 0
            var lazyAttempts = 0
            while (true) {
                val mountTable = mountTableReader.read()
                val allAtTarget = mountTable.filter { it.mountPoint == target }
                val urvAtTarget = findUrvMounts(packageName, allAtTarget, includesCompetitor(target))
                if (urvAtTarget.isEmpty()) break
                if (allAtTarget.size != urvAtTarget.size) {
                    check(visibleLayerIsOwned(target)) {
                        "Foreign mount layer shares UPM target $target; refusing to unmount another owner's layer"
                    }
                }
                check(unmountAttempts < MAX_UNMOUNT_ATTEMPTS) {
                    "Too many mount layers remained at $target"
                }
                val normal = shell.runIsolatedBounded(
                    "umount ${shellQuote(target)}",
                    UNMOUNT_TIMEOUT_SECONDS,
                    "root mount unmount"
                )
                if (!normal.isSuccess) {
                    // A failed umount can race with namespace teardown. Re-read the mount
                    // table before treating the failure as fatal or using lazy detach.
                    // If the owned layer already disappeared, the requested cleanup won.
                    if (!revalidateOwnedMountRemains(target)) break
                    if (!allowLazyRecovery) normal.requireSuccess("Unmount $target")

                    // Ownership is still revalidated before lazy detach so a newly exposed
                    // foreign layer is never detached because the previous layer was UPM's.
                    check(lazyAttempts < MAX_LAZY_UNMOUNTS) { "Too many mount layers remained at $target" }
                    shell.runIsolatedBounded(
                        "umount -l ${shellQuote(target)}",
                        UNMOUNT_TIMEOUT_SECONDS,
                        "root mount lazy unmount"
                    ).requireSuccess("Lazy unmount $target")
                    if (target !in lazyUnmounts) lazyUnmounts += target
                    lazyAttempts++
                }
                unmountAttempts++
            }
        }
        val remaining = findCleanupMounts()
        check(remaining.isEmpty()) { "UPM mount remained after unmount: ${remaining.joinToString { it.mountPoint }}" }
        check(!noMount.anyRule(extraTargets)) {
            "NoMount redirect remained after unmount: ${extraTargets.joinToString()}"
        }
        return lazyUnmounts.distinct()
    }

    override suspend fun verifyRootMounted(expected: RootCommittedState): VerifiedRootMount {
        val redirected = noMount.verifiedRedirect(expected.stockPath, expected.patchedPath)
        val packageState = verifyMountedState(expected, verifyShadowHash = true, redirected = redirected)
        return VerifiedRootMount(packageState, redirected)
    }

    override suspend fun verifyMounted(expected: RootCommittedState): VerifiedRootMount {
        val redirected = noMount.verifiedRedirect(expected.stockPath, expected.patchedPath)
        val packageState = verifyMountedState(expected, verifyShadowHash = false, redirected = redirected)
        if (!redirected) namespaces.verify(expected)
        if (expected.preserveStockAcrossBoot) verifyStockShadow(expected)
        return VerifiedRootMount(packageState, redirected)
    }

    override suspend fun verifyProcessMounted(expected: RootCommittedState, pids: List<Int>) {
        if (pids.isEmpty()) return
        // A root-visible rule cannot attest to the mappings of a process that
        // survived force-stop (or to its UID not being excluded by NoMount).
        check(!noMount.verifiedRedirect(expected.stockPath, expected.patchedPath)) {
            "Cannot verify a NoMount redirect while the target app is still running"
        }
        namespaces.verifyProcesses(expected, pids)
    }

    override suspend fun verifyProcessStock(
        packageName: String,
        userId: Int,
        stockPath: String,
        pids: List<Int>
    ) {
        if (pids.isEmpty()) return
        val stock = packageStateReader.read(packageName, userId)
        check(stock.installed && stock.basePath == stockPath) { "Stock package moved during process verification" }
        stock.verifiedSplits()
        namespaces.verifyStockProcesses(packageName, userId, stockPath, pids, stock.splitPaths)
    }

    private suspend fun verifyMountedState(
        expected: RootCommittedState,
        verifyShadowHash: Boolean,
        redirected: Boolean
    ): RootPackageState {
        val allAtTarget = mountTableReader.mountsAt(setOf(expected.stockPath))
        check(expected.preferNoMount || !redirected) {
            "NoMount redirect is active for a bind-only install"
        }
        if (redirected) {
            // NoMount keeps the target out of the mount table, so a bind layer here
            // would defeat the redirect and must not be reported as healthy.
            check(allAtTarget.isEmpty()) {
                "NoMount redirect is active while a bind mount still covers ${expected.stockPath}"
            }
            if (verifyShadowHash && expected.preserveStockAcrossBoot) verifyStockShadow(expected)
        } else {
            val mounts = findUrvMounts(expected.packageName, allAtTarget)
            val requiredLayers = if (expected.preserveStockAcrossBoot) 2 else 1
            check(allAtTarget.size == mounts.size) {
                "A foreign mount layer shares the rooted APK target"
            }
            check(allAtTarget.size in requiredLayers..MAX_URV_MOUNT_LAYERS) {
                "Expected at least $requiredLayers bounded UPM mount layers at ${expected.stockPath}, " +
                    "found ${allAtTarget.size}"
            }
            check(mounts.any { it.referencesMountSource(expected.patchedPath) }) {
                "Patched payload mount layer is missing"
            }
            if (expected.preserveStockAcrossBoot) {
                val stockShadowPath = requireNotNull(expected.stockShadowPath)
                check(mounts.any { it.referencesMountSource(stockShadowPath) }) {
                    "Stock shadow mount layer is missing"
                }
            }
            val sourceInode = inspectRootState {
                val result = stat(expected.patchedPath)
                if (result.mayBeMissing() && patchedPayloadMissing(expected, mounts)) return@inspectRootState null
                checkNotNull(result.inodeOrNull())
            }
            checkNotNull(sourceInode) { "Patched payload is missing" }
            if (verifyShadowHash && expected.preserveStockAcrossBoot) verifyStockShadow(expected)
            val targetInode = inspectRootState { checkNotNull(inode(expected.stockPath)) }
            check(sourceInode == targetInode) {
                "Bind mount source does not match active payload"
            }
        }
        val packageState = inspectRootState {
            val state = packageStateReader.read(expected.packageName, expected.userId)
            // The root shell can see the package while Manager cannot read its metadata.
            if (state.installed) {
                check(state.versionCode != null && !state.signerSha256.isNullOrBlank()) {
                    "PackageManager identity unavailable"
                }
            }
            state
        }
        check(packageState.baseSha256 == expected.patchedSha256) { "Mounted APK hash mismatch" }
        check(packageState.userId == expected.userId) { "PackageManager Android user changed during mount" }
        check(packageState.installed && packageState.versionCode == expected.versionCode) {
            "PackageManager version changed during mount"
        }
        check(packageState.versionName == expected.versionName) { "PackageManager version name changed during mount" }
        check(packageState.basePath == expected.stockPath) { "PackageManager base path changed during mount" }
        // Only a complete split identity can establish a change that warrants repair.
        val splits = inspectRootState { packageState.verifiedSplits() }
        check(packageState.topology == expected.topology) { "Package topology changed during mount" }
        check(splits == expected.stockSplits) { "Installed split APKs changed during mount" }
        check(packageState.enabled == expected.enabled) { "Package enabled state changed during mount" }
        val identity = if (redirected) packageState else {
            packageStateReader.resolveMountSigner(packageState, expected, mounted = true)
        }
        check(identity.signerSha256 == expected.signerSha256) { "PackageManager signer changed during mount" }
        return packageState
    }

    suspend fun verifyUnmounted(packageName: String, targets: Set<String>) {
        check(findUrvMounts(packageName, targets).isEmpty()) { "UPM mount is still active" }
        check(!noMount.anyRule(targets)) { "NoMount redirect is still active" }
    }

    private suspend fun inode(path: String): String? = stat(path).inodeOrNull()

    private suspend fun stat(path: String) = shell.runIsolatedBounded(
        "stat -c '%d:%i' ${shellQuote(path)} 2>/dev/null",
        METADATA_TIMEOUT_SECONDS,
        "root mount inode check"
    )

    private fun RootCommandResult.inodeOrNull(): String? {
        if (!isSuccess) return null
        return stdout.singleOrNull()?.trim()?.takeIf { it.matches(INODE_PATTERN) }
    }

    private fun RootCommandResult.mayBeMissing() = status == 1 && stdout.isEmpty() && stderr.isEmpty()

    private suspend fun patchedPayloadMissing(expected: RootCommittedState, mounts: List<MountInfoEntry>): Boolean {
        val path = RootPaths.moduleApk(expected.packageName)
        if (expected.patchedPath != path || mounts.none { it.referencesMountSource(path, deletedOnly = true) }) {
            return false
        }
        val shadow = RootPaths.moduleStockApk(expected.packageName)
        val sibling = shadow.takeIf {
            expected.preserveStockAcrossBoot && mounts.none { it.referencesMountSource(shadow, deletedOnly = true) }
        }
        return moduleApkMissing(expected.packageName, path, sibling)
    }

    private suspend fun verifyStockShadow(expected: RootCommittedState) {
        val path = requireNotNull(expected.stockShadowPath)
        val hash = inspectRootState {
            val result = shell.runIsolatedBounded(
                "sha256sum ${shellQuote(path)} 2>/dev/null",
                HASH_TIMEOUT_SECONDS,
                "root mount hash verification"
            )
            if (result.mayBeMissing() && path == RootPaths.moduleStockApk(expected.packageName) &&
                moduleApkMissing(expected.packageName, path, RootPaths.moduleApk(expected.packageName))
            ) return@inspectRootState null
            result.requireSuccess("Hash stock shadow")
            val line = result.stdout.single()
            val digest = line.substringBefore(' ')
            val source = line.substringAfter(' ').trimStart(' ').removePrefix("*")
            check(result.stderr.isEmpty() && digest.matches(Regex("[0-9a-f]{64}")) &&
                (line == digest || source == path)
            ) { "Unreadable stock shadow hash" }
            digest
        }
        checkNotNull(hash) { "Stock shadow is missing" }
        check(hash == expected.stockShadowSha256) { "Stock shadow hash mismatch" }
    }

    private suspend fun moduleApkMissing(packageName: String, path: String, sibling: String?): Boolean {
        // A failed lookup can mean access was denied. Require a complete scan with the
        // surviving APK, or state.env when no APK should remain. Never trust an empty scan.
        val module = shellQuote(RootPaths.module(packageName))
        val missing = shellQuote(path)
        val witness = sibling ?: "${RootPaths.module(packageName)}/state.env"
        val filter = if (sibling == null) "\\( -name '*.apk' -o -name state.env \\)" else "-name '*.apk'"
        val listing = shell.runIsolatedBounded(
            "[ -d $module ] && [ ! -L $module ] && [ -r $module ] && [ -x $module ] && " +
                "[ -f ${shellQuote(witness)} ] && [ ! -L ${shellQuote(witness)} ] && " +
                "find $module -maxdepth 1 $filter -print && " +
                "[ ! -e $missing ] && [ ! -L $missing ] && echo complete",
            METADATA_TIMEOUT_SECONDS,
            "module APK directory check"
        )
        return listing.isSuccess && listing.stderr.isEmpty() && listing.stdout == listOf(witness, "complete")
    }

    private fun MountInfoEntry.referencesMountSource(path: String, deletedOnly: Boolean = false): Boolean {
        fun matches(value: String): Boolean {
            val normalized = normalizedMountPath(value)
            if (deletedOnly && normalized == value) return false
            return normalized == path || (path.startsWith("/data/") && normalized == path.removePrefix("/data"))
        }
        return matches(root) || matches(source)
    }

    private companion object {
        const val MAX_UNMOUNT_ATTEMPTS = 16
        const val MAX_LAZY_UNMOUNTS = 16
        const val MAX_URV_MOUNT_LAYERS = 8
        const val UNMOUNT_TIMEOUT_SECONDS = 15L
        const val METADATA_TIMEOUT_SECONDS = 15L
        const val HASH_TIMEOUT_SECONDS = 60L
        val INODE_PATTERN = Regex("[0-9]+:[0-9]+")

        fun isSafeApkPath(path: String): Boolean =
            path.startsWith('/') &&
                path.endsWith(".apk") &&
                path != "/.apk" &&
                !path.contains("/../") &&
                !path.contains("/./")

        fun normalizedMountPath(path: String): String = path.removeSuffix(" (deleted)")
    }
}
