package app.universal.patch.manager.domain.installer

import android.app.Application
import android.os.SystemClock
import app.universal.patch.manager.util.PM
import app.universal.patch.manager.domain.installer.root.LibsuRootShellGateway
import app.universal.patch.manager.domain.installer.root.NAMESPACE_PREFLIGHT_FAILED
import app.universal.patch.manager.domain.installer.root.RootNoMount
import app.universal.patch.manager.domain.installer.root.RootPaths
import app.universal.patch.manager.domain.installer.root.RootShellGateway
import app.universal.patch.manager.domain.installer.root.mountInfoAwkValue
import app.universal.patch.manager.domain.installer.root.rootInstallWriteCommand
import app.universal.patch.manager.domain.installer.root.shellQuote
import app.universal.patch.manager.util.PLAY_STORE_INSTALLER_PACKAGE
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Low-level root shell and PackageInstaller-session primitives.
 * Root-mount workflows belong exclusively to RootMountTransactionCoordinator.
 */
class RootInstaller(
    private val app: Application,
    private val pm: PM
) {
    @Volatile private var cachedHasRoot: Boolean? = null
    @Volatile private var lastRootCheck = 0L
    @Volatile private var boundedShell: Shell? = null
    private val boundedShellGuard = Any()
    private val boundedShellMutex = Mutex()
    // Code adapted from Morphe, see third-party/NOTICE for more information.
    // https://github.com/MorpheApp/morphe-manager/pull/1271
    private val appProbe by lazy { RootAppProbe(LibsuRootShellGateway(this)) }

    private suspend fun getShell(): Shell {
        Shell.getCachedShell()?.takeIf(Shell::isAlive)?.let { return it }
        return with(CompletableDeferred<Shell>()) {
            Shell.getShell(::complete)
            await()
        }
    }

    suspend fun execute(command: String): Shell.Result = withContext(Dispatchers.IO) {
        boundedShellMutex.withLock {
            var shell = getOrCreateBoundedShell()
            try {
                val first = execute(shell, command)
                if (first.code != SHELL_JOB_NOT_EXECUTED) return@withLock first

                discardBoundedShell(shell)
                shell = getOrCreateBoundedShell()
                execute(shell, command)
            } catch (failure: Throwable) {
                if (!shell.isAlive) discardBoundedShell(shell)
                throw failure
            }
        }
    }

    suspend fun executeSharedBounded(
        command: String,
        timeoutSeconds: Long,
        operation: String
    ): Shell.Result = withContext(Dispatchers.IO) {
        require(timeoutSeconds > 0) { "Root command timeout must be positive" }
        val shell = getShell()
        val first = executeWithTimeout(shell, command, timeoutSeconds, operation)
        if (first.code != SHELL_JOB_NOT_EXECUTED) return@withContext first

        runCatching { shell.close() }
        executeWithTimeout(getShell(), command, timeoutSeconds, "$operation retry")
    }

    suspend fun executeBounded(
        command: String,
        timeoutSeconds: Long,
        operation: String
    ): Shell.Result = withContext(Dispatchers.IO) {
        require(timeoutSeconds > 0) { "Root command timeout must be positive" }
        boundedShellMutex.withLock {
            var shell = getOrCreateBoundedShell()
            try {
                val first = runInterruptible { executeWithTimeout(shell, command, timeoutSeconds, operation) }
                if (first.code != SHELL_JOB_NOT_EXECUTED) return@withLock first

                discardBoundedShell(shell)
                shell = getOrCreateBoundedShell()
                runInterruptible { executeWithTimeout(shell, command, timeoutSeconds, "$operation retry") }
            } catch (failure: Throwable) {
                if (!shell.isAlive) discardBoundedShell(shell)
                throw failure
            }
        }
    }

    private fun getOrCreateBoundedShell(): Shell = synchronized(boundedShellGuard) {
        boundedShell?.takeIf(Shell::isAlive)?.let { return@synchronized it }
        boundedShell?.let { runCatching { it.close() } }
        Shell.Builder.create()
            .setFlags(Shell.FLAG_MOUNT_MASTER)
            .build()
            .also { boundedShell = it }
    }

    private fun discardBoundedShell(shell: Shell) {
        synchronized(boundedShellGuard) {
            if (boundedShell === shell) boundedShell = null
        }
        runCatching { shell.close() }
    }

    private fun execute(shell: Shell, command: String): Shell.Result {
        val stdout = ArrayList<String>()
        val stderr = ArrayList<String>()
        return shell.newJob().add(isolateShellJob(command)).to(stdout, stderr).exec()
    }

    fun hasRootAccess(forceRefresh: Boolean = false): Boolean {
        Shell.isAppGrantedRoot()?.let { granted ->
            if (granted || !forceRefresh) return rememberRoot(granted)
        }
        liveRootShellAvailable()?.let { return rememberRoot(it) }
        if (!forceRefresh) {
            cachedHasRoot?.let { cached ->
                if (cached || SystemClock.elapsedRealtime() - lastRootCheck < ROOT_CHECK_INTERVAL_MS) return cached
            }
        }
        synchronized(this) {
            Shell.isAppGrantedRoot()?.let { granted ->
                if (granted || !forceRefresh) return rememberRoot(granted)
            }
            liveRootShellAvailable()?.let { return rememberRoot(it) }
            if (!forceRefresh) {
                cachedHasRoot?.let { cached ->
                    if (cached || SystemClock.elapsedRealtime() - lastRootCheck < ROOT_CHECK_INTERVAL_MS) return cached
                }
            }
            if (forceRefresh) {
                boundedShell?.takeIf(Shell::isAlive)?.let { shell ->
                    if (!shell.isRoot) discardBoundedShell(shell)
                }
            }
            val shell = runCatching { getOrCreateBoundedShell() }.getOrNull()
            return rememberRoot(shell?.isRoot == true)
        }
    }

    private fun liveRootShellAvailable(): Boolean? {
        boundedShell?.takeIf(Shell::isAlive)?.let { if (it.isRoot) return true }
        Shell.getCachedShell()?.takeIf(Shell::isAlive)?.let { if (it.isRoot) return true }
        return null
    }

    private fun rememberRoot(granted: Boolean): Boolean {
        cachedHasRoot = granted
        lastRootCheck = SystemClock.elapsedRealtime()
        return granted
    }

    fun peekRootAccess(): Boolean? = Shell.isAppGrantedRoot() ?: cachedHasRoot
    fun currentRootGrant(): Boolean? = Shell.isAppGrantedRoot()

    fun isDeviceRooted() = System.getenv("PATH")?.split(":")?.any { path ->
        File(path, "su").canExecute()
    } ?: false

    suspend fun isAppInstalled(packageName: String): Boolean = withContext(Dispatchers.IO) {
        appProbe.isInstalled(packageName)
    }

    suspend fun isNoMountAvailable(): Boolean = withContext(Dispatchers.IO) {
        hasRootAccess() && appProbe.noMount.isAvailable()
    }

    suspend fun isAppMounted(packageName: String): Boolean = withContext(Dispatchers.IO) {
        val installed = pm.getPackageInfo(packageName) ?: return@withContext false
        val target = checkNotNull(installed.applicationInfo?.sourceDir?.takeIf(String::isNotBlank)) {
            "Could not determine the installed APK path for $packageName"
        }
        appProbe.isMounted(packageName, target)
    }

    suspend fun isPackageResolvableForMount(packageName: String): Boolean =
        resolveStockApkPathForMount(packageName) != null

    suspend fun installSinglePackageFile(
        apkFile: File,
        userId: Int = 0,
        allowDowngrade: Boolean = false,
        onLog: (String) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        require(apkFile.isFile) { "Stock APK file is missing" }
        require(userId >= 0) { "Invalid Android user" }

        // Reuse the coordinator's mount-master shell. Opening a second libsu shell for
        // PackageInstaller makes some root managers show another grant toast and adds
        // avoidable startup latency to every stock transition.
        val rootProbe = executeBounded(
            "id",
            ROOT_PROBE_TIMEOUT_SECONDS,
            "root shell probe"
        )
        onLog("Root shell probe: ${rootProbe.render()}")
        if (!rootProbe.hasRootUid()) throw RootServiceException()

        val downgradeFlag = if (allowDowngrade) " -d" else ""
        val installerPackage = shellQuote(app.packageName)
        val apkPath = shellQuote(apkFile.absolutePath)
        val commandPrefixes = listOf(
            "pm install -r$downgradeFlag --user $userId --install-location 0 -i $installerPackage",
            "pm install -r$downgradeFlag --user $userId -i $installerPackage",
            "cmd package install -r$downgradeFlag --user $userId --install-location 0 -i $installerPackage",
            "cmd package install -r$downgradeFlag --user $userId -i $installerPackage",
            "pm install -r$downgradeFlag --user $userId",
            "cmd package install -r$downgradeFlag --user $userId"
        )
        // The stock APK is about to be replaced by a bind-mounted patched payload.
        // Avoid producing install-time dexopt artifacts for bytes that will not be launched.
        // Older Android releases can reject this option, so retain the existing commands as fallback.
        val commands = commandPrefixes.map {
            "$it --dexopt-compiler-filter skip $apkPath"
        } + commandPrefixes.map { "$it $apkPath" }
        var failure = "Failed to install stock app"
        commands.forEachIndexed { index, command ->
            kotlin.coroutines.coroutineContext.ensureActive()
            val result = executeBounded(
                command,
                installTimeoutSeconds(apkFile.length()),
                "stock APK install"
            )
            val output = result.combinedOutput()
            onLog("Root direct install attempt ${index + 1}: ${result.render()}")
            if (result.isSuccess && !output.contains("Failure", ignoreCase = true)) {
                return@withContext
            }
            if (output.isNotBlank()) failure = output
        }
        throw Exception(failure)
    }

    // Code adapted from Morphe, see third-party/NOTICE for more information
    // https://github.com/MorpheApp/morphe-manager/commit/7e24461c1454b712da4df21440db6f417c94ce58
    suspend fun installAsPlayStore(apkFile: File, userId: Int) = withInstallApkFiles(apkFile, app.cacheDir) { apkFiles ->
        val profile = withContext(Dispatchers.IO) { installProfileOf(apkFiles.first()) }
        if (apkFiles.size > 1 || profile != null) {
            installPackageFiles(
                apkFiles,
                userId = userId,
                installerPackageNameOverride = PLAY_STORE_INSTALLER_PACKAGE,
                profile = profile
            )
            return@withInstallApkFiles
        }
        val sourceFile = apkFiles.single()
        require(sourceFile.isFile) { "APK file is missing" }
        val rootProbe = executeBounded(
            command = "id",
            timeoutSeconds = ROOT_PROBE_TIMEOUT_SECONDS,
            operation = "root shell probe"
        )
        if (!rootProbe.hasRootUid()) throw RootServiceException()
        val command =
            "pm install --user $userId -t -i ${shellQuote(PLAY_STORE_INSTALLER_PACKAGE)} -r " +
                shellQuote(sourceFile.absolutePath)
        val result = executeBounded(
            command = command,
            timeoutSeconds = installTimeoutSeconds(sourceFile.length()),
            operation = "Play Store source install"
        )
        val output = result.combinedOutput()
        if (!result.isSuccess || output.contains("Failure", ignoreCase = true)) {
            throw Exception(output.ifBlank { "Failed to install APK as Play Store" })
        }
    }

    internal suspend fun stageInstalledBaseApk(packageName: String): File =
        withContext(Dispatchers.IO) {
            require(packageName.isNotBlank()) { "Package name is missing" }
            val sourcePath = resolveStockApkPathForMount(packageName)
                ?: throw IllegalStateException("Installed stock APK is unavailable")
            val source = File(sourcePath).takeIf(File::isFile)
                ?: throw IllegalStateException("Installed stock APK is missing")
            val stagingDirectory = File(app.cacheDir, PLAY_STORE_STAGING_DIRECTORY)
            check(stagingDirectory.isDirectory || stagingDirectory.mkdirs()) {
                "Failed to create Play Store staging directory"
            }
            val staged = File.createTempFile("stock-", ".apk", stagingDirectory)
            try {
                source.inputStream().use { input ->
                    staged.outputStream().use { output -> input.copyTo(output) }
                }
                check(staged.isFile && staged.length() == source.length()) {
                    "Failed to stage the installed stock APK"
                }
                staged
            } catch (error: Throwable) {
                staged.delete()
                throw error
            }
        }

    suspend fun installPackageFiles(
        apkFiles: List<File>,
        userId: Int = 0,
        allowDowngrade: Boolean = false,
        onLog: (String) -> Unit = {},
        installerPackageNameOverride: String? = null,
        registerCancelCleanup: ((() -> Unit) -> Unit)? = null,
        profile: ByteArray? = null
    ) = withContext(Dispatchers.IO) {
        val sidecar = profile?.let { bytes ->
            File.createTempFile("upm-install-", ".dm", app.cacheDir).also { file ->
                try { file.writeBytes(bytes) } catch (error: Throwable) { file.delete(); throw error }
            }
        }
        try {
            try {
                writePackageSession(apkFiles, userId, allowDowngrade, onLog, installerPackageNameOverride, registerCancelCleanup, sidecar)
            } catch (failure: Exception) {
                if (sidecar == null || !isDexMetadataRejection(failure.message)) throw failure
                writePackageSession(apkFiles, userId, allowDowngrade, onLog, installerPackageNameOverride, registerCancelCleanup, null)
            }
        } finally {
            sidecar?.delete()
        }
    }

    private suspend fun writePackageSession(
        apkFiles: List<File>, userId: Int, allowDowngrade: Boolean,
        onLog: (String) -> Unit, installerPackageNameOverride: String?,
        registerCancelCleanup: ((() -> Unit) -> Unit)?, profile: File?
    ) = withContext(Dispatchers.IO) {
        require(apkFiles.isNotEmpty()) { "No stock APK files were provided" }
        require(apkFiles.all(File::exists)) { "A stock APK file is missing" }
        require(userId >= 0) { "Invalid Android user" }

        val installShell = Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER).build()
        val closeInstallShell = { runCatching { installShell.close() }; Unit }
        registerCancelCleanup?.invoke(closeInstallShell)
        try {
            val rootProbe = runInterruptible {
                executeWithTimeout(
                    installShell,
                    "id",
                    ROOT_PROBE_TIMEOUT_SECONDS,
                    "root shell probe"
                )
            }
            onLog("Root shell probe: ${rootProbe.render()}")
            if (!rootProbe.hasRootUid()) throw RootServiceException()

            val installerPackage = shellQuote(installerPackageNameOverride ?: app.packageName)
            val downgradeFlag = if (allowDowngrade) " -d" else ""
            val testFlag = if (installerPackageNameOverride != null) " -t" else ""
            val createCommands = listOf(
                "pm" to "pm install-create -r$downgradeFlag$testFlag --user $userId --install-location 0 -i $installerPackage",
                "pm" to "pm install-create -r$downgradeFlag$testFlag --user $userId -i $installerPackage",
                "cmd package" to "cmd package install-create -r$downgradeFlag$testFlag --user $userId --install-location 0 -i $installerPackage",
                "cmd package" to "cmd package install-create -r$downgradeFlag$testFlag --user $userId -i $installerPackage"
            ) + if (installerPackageNameOverride == null) {
                // Stock recovery may omit attribution on older systems. An explicitly
                // selected installer must keep its attribution through every fallback.
                listOf(
                    "pm" to "pm install-create -r$downgradeFlag --user $userId",
                    "cmd package" to "cmd package install-create -r$downgradeFlag --user $userId"
                )
            } else emptyList()
            var session: InstallerSession? = null
            var createFailure = "Failed to create root install session"
            createCommands.forEachIndexed { index, (backend, command) ->
                if (session != null) return@forEachIndexed
                kotlin.coroutines.coroutineContext.ensureActive()
                val result = runInterruptible {
                    executeWithTimeout(
                        installShell,
                        command,
                        SESSION_CONTROL_TIMEOUT_SECONDS,
                        "root install session creation"
                    )
                }
                val output = result.combinedOutput()
                val parsed = parseSessionId(output)
                onLog("Root install-create attempt ${index + 1}: ${result.render()}, session=${parsed ?: "n/a"}")
                if (result.isSuccess && parsed != null) session = InstallerSession(backend, parsed)
                else if (output.isNotBlank()) createFailure = output
            }
            val created = session ?: throw Exception(createFailure)
            val abandon = {
                // Cancellation cleanup may close installShell before this callback runs.
                var cleanupShell: Shell? = null
                try {
                    val shell = Shell.Builder.create()
                        .setFlags(Shell.FLAG_MOUNT_MASTER)
                        .build()
                    cleanupShell = shell
                    val result = executeWithTimeout(
                        shell,
                        "${created.backend} install-abandon ${created.id}",
                        SESSION_CONTROL_TIMEOUT_SECONDS,
                        "root install session abandon"
                    )
                    runCatching { onLog("Root install-abandon: ${result.render()}") }
                } catch (failure: Throwable) {
                    runCatching {
                        onLog(
                            "Root install-abandon failed: " +
                                (failure.message ?: failure.javaClass.simpleName)
                        )
                    }
                } finally {
                    runCatching { cleanupShell?.close() }
                }
                Unit
            }
            registerCancelCleanup?.invoke(abandon)

            var committed = false
            try {
                val files = apkFiles.mapIndexed { index, file -> "$index.apk" to file } +
                    listOfNotNull(profile?.let { "0.dm" to it })
                files.forEach { (splitName, file) ->
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val command = rootInstallWriteCommand(
                        created.backend, created.id, splitName, file.absolutePath, file.length()
                    )
                    val result = runInterruptible {
                        executeWithTimeout(
                            installShell,
                            command,
                            installTimeoutSeconds(file.length()),
                            "root install session write"
                        )
                    }
                    val output = result.combinedOutput()
                    onLog("Root install-write: ${result.render()}")
                    if (!result.isSuccess || output.contains("Failure", ignoreCase = true)) {
                        throw Exception(output.ifBlank { "Failed to write stock APK ${file.name}" })
                    }
                }

                kotlin.coroutines.coroutineContext.ensureActive()
                val totalSize = apkFiles.sumOf { it.length().coerceAtLeast(0L) }
                val commit = runInterruptible {
                    executeWithTimeout(
                        installShell,
                        "${created.backend} install-commit ${created.id}",
                        installTimeoutSeconds(totalSize),
                        "root install session commit"
                    )
                }
                val commitOutput = commit.combinedOutput()
                onLog("Root install-commit: ${commit.render()}")
                if (!commit.isSuccess || commitOutput.contains("Failure", ignoreCase = true)) {
                    throw Exception(commitOutput.ifBlank { "Failed to install stock app" })
                }
                committed = true
            } finally {
                if (!committed) abandon()
            }
        } finally {
            closeInstallShell()
        }
    }

    private fun parseSessionId(output: String): String? {
        val normalized = output.trim()
        if (normalized.matches(Regex("""^\d+$"""))) return normalized
        Regex("""\[(\d+)]""").find(normalized)?.groupValues?.getOrNull(1)?.let { return it }
        return Regex("""session(?:\s+id)?\s*[:=]?\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(normalized)?.groupValues?.getOrNull(1)
    }

    private data class InstallerSession(val backend: String, val id: String)

    private fun executeWithTimeout(
        shell: Shell,
        command: String,
        timeoutSeconds: Long,
        operation: String
    ): Shell.Result {
        val stdout = ArrayList<String>()
        val stderr = ArrayList<String>()
        val future = shell.newJob()
            .add(isolateShellJob(command))
            .to(stdout, stderr)
            .enqueue()
        return try {
            future.get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (timeout: TimeoutException) {
            future.cancel(true)
            runCatching { shell.close() }
            throw IllegalStateException(
                "Root operation timed out during $operation after $timeoutSeconds seconds",
                timeout
            )
        } catch (interrupted: InterruptedException) {
            // Cancel the pending job and close its shell before rollback can start.
            future.cancel(true)
            runCatching { shell.close() }
            throw interrupted
        }
    }

    private fun installTimeoutSeconds(fileSize: Long): Long =
        (DIRECT_INSTALL_BASE_TIMEOUT_SECONDS +
            fileSize.coerceAtLeast(0L) / BYTES_PER_TIMEOUT_SECOND)
            .coerceAtMost(DIRECT_INSTALL_MAX_TIMEOUT_SECONDS)

    // Keep the command in a child shell so a local exit cannot terminate libsu's shell.
    private fun isolateShellJob(command: String): String = "(\n${inRootMountNamespace(command)}\n)"

    private suspend fun resolveStockApkPathForMount(packageName: String): String? = withContext(Dispatchers.IO) {
        val sourceDir = pm.getPackageInfo(packageName)?.applicationInfo?.sourceDir ?: return@withContext null
        val result = execute(
            "pm path ${shellQuote(packageName)} 2>/dev/null | sed -n 's/^package://p' | " +
                "grep -Fx ${shellQuote(sourceDir)}"
        )
        sourceDir.takeIf { result.isSuccess }
    }

    companion object {
        const val modulesPath = "/data/adb/modules"
        private const val SHELL_JOB_NOT_EXECUTED = -1
        private const val ROOT_CHECK_INTERVAL_MS = 1_000L
        private const val ROOT_PROBE_TIMEOUT_SECONDS = 15L
        private const val SESSION_CONTROL_TIMEOUT_SECONDS = 30L
        private const val DIRECT_INSTALL_BASE_TIMEOUT_SECONDS = 60L
        private const val DIRECT_INSTALL_MAX_TIMEOUT_SECONDS = 240L
        private const val BYTES_PER_TIMEOUT_SECOND = 4L * 1024L * 1024L
        private const val PLAY_STORE_STAGING_DIRECTORY = "root-play-store-stock"
    }
}

class RootServiceException : Exception("Root not available")

private fun Shell.Result.combinedOutput(): String = (out + err).joinToString("\n").trim()
private fun Shell.Result.render(): String =
    "success=$isSuccess, code=$code, output=${combinedOutput().ifBlank { "n/a" }}"
private fun Shell.Result.hasRootUid() = isSuccess && out.any { it.contains("uid=0") }

// Magisk normally honors FLAG_MOUNT_MASTER, while KernelSU can accept it without
// leaving the caller's mount namespace. Avoid an unnecessary nsenter on Magisk and
// explicitly enter init's namespace only when the shell is still isolated. The long
// mount option is accepted by Android Toybox and the root-manager BusyBox applets.
internal fun inRootMountNamespace(command: String): String = """
    current_mount_ns="${'$'}(readlink /proc/self/ns/mnt)" || exit $NAMESPACE_PREFLIGHT_FAILED
    init_mount_ns="${'$'}(readlink /proc/1/ns/mnt)" || exit $NAMESPACE_PREFLIGHT_FAILED
    for ns in "${'$'}current_mount_ns" "${'$'}init_mount_ns"; do
      ns_id="${'$'}{ns#mnt:\[}"
      ns_id="${'$'}{ns_id%\]}"
      case "${'$'}ns_id" in ''|*[!0-9]*) exit $NAMESPACE_PREFLIGHT_FAILED ;; esac
      [ "${'$'}ns" = "mnt:[${'$'}ns_id]" ] || exit $NAMESPACE_PREFLIGHT_FAILED
    done
    if [ "${'$'}current_mount_ns" = "${'$'}init_mount_ns" ]; then
      /system/bin/sh -c ${shellQuote(command)}
    else
      nsenter --mount=/proc/1/ns/mnt -- /system/bin/sh -c ${shellQuote(command)}
    fi
""".trimIndent()

internal class RootAppProbe(private val shell: RootShellGateway) {
    val noMount = RootNoMount(shell)

    suspend fun isInstalled(packageName: String): Boolean {
        val legacy = shellQuote("${RootPaths.legacyPackage(packageName)}/$packageName.apk")
        val module = shellQuote(RootPaths.module(packageName))
        return observe(
            """
            if [ -f $legacy ] || [ -d $module ]; then
              echo yes
            elif confirmed_absent $module && confirmed_absent $legacy; then
              echo no
            else
              exit 1
            fi
            """.trimIndent()
        )
    }

    suspend fun isMounted(packageName: String, target: String): Boolean {
        val payload = RootPaths.moduleApk(packageName)
        when (noMount.ruleState(target, payload)) {
            RootNoMount.RuleState.OWNED -> return true
            RootNoMount.RuleState.CONFLICT -> return false
            RootNoMount.RuleState.CLEAR -> Unit
        }
        val sources = listOf(
            payload,
            "${RootPaths.legacyPackage(packageName)}/$packageName.apk",
            "${RootPaths.rollbackModule(packageName)}/$packageName.apk",
            "${RootPaths.backup(packageName)}/module/$packageName.apk"
        )
        val aliases = sources + sources.map { it.removePrefix("/data") }
        return observe(
            $$"""
            read_inode() {
              inode="$(stat -c '%d:%i' "$1")" || return 1
              case "$inode" in
                *[!0-9:]*|:*|*:|*:*:*) return 1 ;;
                *:*) return 0 ;;
                *) return 1 ;;
              esac
            }
            read_inode $${shellQuote(target)} || exit 1
            target_inode="$inode"
            for source in $${sources.joinToString(" ", transform = ::shellQuote)}; do
              if [ -f "$source" ]; then
                read_inode "$source" || exit 1
                if [ "$inode" = "$target_inode" ]; then echo yes; exit 0; fi
              else
                confirmed_absent "$source" || exit 1
              fi
            done
            awk -v target=$${mountInfoAwkValue(target)} -v sources=$${shellQuote(aliases.joinToString(" "))} '
              BEGIN { n=split(sources, paths); for (i=1; i<=n; i++) owned[paths[i]]=1 }
              function matches(path) {
                sub(/\\040\(deleted\)$/, "", path)
                return path in owned
              }
              {
                for (i=7; i<=NF && $i!="-"; i++) {}
                if (i+3!=NF || $1 !~ /^[0-9]+$/ || $2 !~ /^[0-9]+$/ || $3 !~ /^[0-9]+:[0-9]+$/) invalid=1
                if (seen[$1]++) invalid=1
                if ($5=="/") root_seen=1
                if ($5==target) {
                  parent[$1]=$2
                  covered[$2]=1
                  if (matches($4) || matches($(i+2))) payload[$1]=1
                  layers++
                }
              }
              END {
                if (!root_seen || invalid) exit 1
                # A stacked bind covers its parent. Neither row order nor the largest ID identifies the top.
                for (id in parent) if (!(id in covered)) top=id
                # Only a single chain can establish which layer is visible.
                for (id=top; id in parent; id=parent[id]) if (--layers < 0) exit 1
                if (layers) exit 1
                print ((top in payload) ? "yes" : "no")
              }
            ' /proc/self/mountinfo
            """.trimIndent()
        )
    }

    // The namespace wrapper can also exit 1. Only a completed probe can report a negative.
    private suspend fun observe(command: String): Boolean {
        val result = shell.run("$absenceCheck\n$command")
        check(result.isSuccess && result.stderr.isEmpty()) { "Could not inspect root mount state" }
        return when (result.stdout.singleOrNull()) {
            "yes" -> true
            "no" -> false
            else -> error("Incomplete root mount observation")
        }
    }

    // A failed file test can mean access was denied. List the nearest existing parent
    // and require find to report that directory itself, but not the missing child.
    private val absenceCheck = $$"""
        confirmed_absent() {
          path="$1"
          while [ "$path" != /data/adb ]; do
            dir="${path%/*}"
            if [ -d "$dir" ]; then
              [ ! -L "$dir" ] && [ -r "$dir" ] && [ -x "$dir" ] || return 1
              listing="$(find "$dir" -maxdepth 1 \( -path "$dir" -o -path "$path" \) -print)" || return 1
              [ "$listing" = "$dir" ] && [ ! -e "$path" ] && [ ! -L "$path" ]
              return
            fi
            path="$dir"
          done
          return 1
        }
    """.trimIndent()
}
