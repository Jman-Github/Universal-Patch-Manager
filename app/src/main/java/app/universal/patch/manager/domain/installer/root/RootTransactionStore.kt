package app.universal.patch.manager.domain.installer.root

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Base64
import java.util.UUID

class RootTransactionStore(private val shell: RootShellGateway) : RootTransactionStorage {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    override suspend fun initialize() {
        runStoreCommand(
            "set -eu; " +
                "[ \"$(id -u)\" = 0 ] || { echo 'Root transaction storage requires uid 0' >&2; exit 1; }; " +
                "mkdir -p ${RootPaths.ROOT}/locks ${RootPaths.ROOT}/transactions || " +
                "{ echo 'Failed to create root transaction directories' >&2; exit 1; }; " +
                "chmod 700 ${RootPaths.ROOT} ${RootPaths.ROOT}/locks ${RootPaths.ROOT}/transactions || " +
                "{ echo 'Failed to secure root transaction directories' >&2; exit 1; }"
        ).requireSuccess("Initialize root transaction storage")
    }

    override suspend fun writeActive(journal: RootMountJournal) =
        atomicWrite(RootPaths.active(journal.packageName), json.encodeToString(journal))

    override suspend fun readActive(packageName: String): RootMountJournal? =
        readJson(RootPaths.active(packageName))

    override suspend fun activeExists(packageName: String): Boolean =
        fileExists(
            RootPaths.active(packageName),
            "Inspect root transaction journal"
        )

    override suspend fun clearActive(packageName: String) {
        runStoreCommand(
            "set -eu; rm -f ${shellQuote(RootPaths.active(packageName))}; " +
                "sync -f ${shellQuote(RootPaths.transaction(packageName))} 2>/dev/null || sync"
        )
            .requireSuccess("Clear root transaction journal")
    }

    override suspend fun clearCommitted(packageName: String) {
        runStoreCommand(
            "set -eu; rm -f ${shellQuote(RootPaths.committed(packageName))}; " +
                "sync -f ${shellQuote(RootPaths.transaction(packageName))} 2>/dev/null || sync"
        ).requireSuccess("Clear root mount committed state")
    }

    override suspend fun writeCommitted(state: RootCommittedState) =
        atomicWrite(RootPaths.committed(state.packageName), json.encodeToString(state))

    override suspend fun readCommitted(packageName: String): RootCommittedState? =
        readJson(RootPaths.committed(packageName))

    override suspend fun committedExists(packageName: String): Boolean =
        fileExists(
            RootPaths.committed(packageName),
            "Inspect root mount committed state"
        )

    private fun isBootId(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    override suspend fun pendingBootStop(packageName: String, transactionId: String): String? {
        val dir = RootPaths.transaction(packageName)
        val status = shellQuote("$dir/boot-status")
        val ack = shellQuote("$dir/nomount-stop-ack")
        // A retry can replace REPAIR_REQUIRED with an intermediate checkpoint. Only
        // VERIFIED proves that the service finished its post-redirect process check.
        val result = runStoreCommand(
            "set -eu; [ -f $status ] || exit $NO_RECORD_STATUS; " +
                // Compare the files directly. Command substitution drops trailing newlines.
                "if [ -f $ack ]; then " +
                "if cmp $status $ack >/dev/null 2>&1; then exit $NO_RECORD_STATUS; " +
                "elif [ \"\$?\" != 1 ]; then exit 1; fi; fi; " +
                "boot=\$(cat /proc/sys/kernel/random/boot_id 2>/dev/null) || boot=''; " +
                "printf 'boot_id=%s\\n' \"\$boot\"; cat $status"
        )
        if (result.status == NO_RECORD_STATUS) return null
        result.requireSuccess("Read NoMount boot checkpoint")
        val currentBoot = result.stdout.firstOrNull()?.takeIf { it.startsWith("boot_id=") }?.substringAfter('=')
        val checkpoint = result.stdout.drop(1)
        // The service writes its timestamp after the transaction ID. A truncated ID
        // must not look like proof that the checkpoint belongs to another mount.
        val recordedBoot = checkpoint.singleOrNull { it.startsWith("boot_id=") }?.substringAfter('=')
        val transaction = checkpoint.singleOrNull { it.startsWith("transaction_id=") }
        val updated = checkpoint.singleOrNull { it.startsWith("updated_epoch_seconds=") }
        check(
            currentBoot != null && recordedBoot != null &&
                checkpoint.first().matches(Regex("[A-Z_]+")) &&
                checkpoint.singleOrNull { it.startsWith("source=") } == "source=service" &&
                transaction != null && transaction.substringAfter('=').isNotBlank() &&
                updated?.substringAfter('=')?.toLongOrNull() != null &&
                checkpoint.indexOf(updated) > checkpoint.indexOf(transaction)
        ) { "Incomplete NoMount boot checkpoint" }
        if (checkpoint.first() == "VERIFIED" || transaction != "transaction_id=$transactionId") return null
        // A partial boot ID cannot prove the survivor belonged to an earlier boot.
        if (recordedBoot != currentBoot && isBootId(recordedBoot) && isBootId(currentBoot)) return null
        return checkpoint.joinToString("\n")
    }

    // Keep the service's diagnostics intact. A later retry must not inherit this acknowledgement.
    override suspend fun acknowledgeBootStop(packageName: String, checkpoint: String) =
        atomicWrite("${RootPaths.transaction(packageName)}/nomount-stop-ack", "$checkpoint\n")

    override suspend fun recordNoMountActivation(packageName: String, transactionId: String) {
        require(transactionId.isNotBlank() && transactionId.none { it.isISOControl() })
        val boot = runStoreCommand("cat /proc/sys/kernel/random/boot_id")
            .requireSuccess("Read boot ID for NoMount activation").stdout.singleOrNull()
        check(boot != null && isBootId(boot)) { "Invalid boot ID" }
        atomicWrite(
            "${RootPaths.transaction(packageName)}/nomount-activation",
            "boot_id=$boot\ntransaction_id=$transactionId\n"
        )
    }

    override suspend fun complete(journal: RootMountJournal, committed: RootCommittedState?) {
        writeActive(
            journal.copy(
                phase = RootMountPhase.COMPLETED,
                completionStateRecorded = true,
                completionCommittedState = committed
            )
        )
        if (committed != null) writeCommitted(committed)
        // Keep the durable COMPLETED marker until the coordinator has also removed the
        // transient module snapshot. Startup recovery can then retry either cleanup step
        // after process death without rolling back the recorded result.
    }

    override suspend fun appendDiagnostic(packageName: String, diagnosticId: String, message: String) {
        val safe = "${System.currentTimeMillis()} [$diagnosticId] ${message.replace('\n', ' ')}\n"
        val encoded = Base64.getEncoder().encodeToString(safe.toByteArray())
        val path = RootPaths.diagnostics(packageName)
        runStoreCommand(
            "set -eu; mkdir -p ${shellQuote(RootPaths.transaction(packageName))}; " +
                "printf %s ${shellQuote(encoded)} | base64 -d >> ${shellQuote(path)}; " +
                "chmod 600 ${shellQuote(path)}; " +
                "sync -f ${shellQuote(path)} 2>/dev/null || sync"
        ).requireSuccess("Write root mount diagnostic")
    }

    override suspend fun markRepatchRequired(packageName: String, reason: String): RootCommittedState? {
        val existing = readCommitted(packageName) ?: return null
        val updated = existing.copy(active = false, status = "REPATCH_REQUIRED")
        writeCommitted(updated)
        appendDiagnostic(packageName, "repatch-${System.currentTimeMillis()}", reason)
        return updated
    }

    override suspend fun listIncompletePackages(): List<String> {
        return listPackagesWith("active.json")
    }

    override suspend fun listCommittedPackages(): List<String> {
        return listPackagesWith("committed.json")
    }

    private suspend fun listPackagesWith(fileName: String): List<String> {
        val result = runStoreCommand(
            "set -eu; for f in ${RootPaths.ROOT}/transactions/*/${shellQuote(fileName)}; do " +
                "[ -f \"${'$'}f\" ] || continue; " +
                "basename \"${'$'}(dirname \"${'$'}f\")\"; done"
        )
        result.requireSuccess("List root transaction state")
        return result.stdout.map(String::trim).filter(String::isNotEmpty)
    }

    override suspend fun exportDiagnostics(packageName: String): String {
        val activePath = RootPaths.active(packageName)
        val committedPath = RootPaths.committed(packageName)
        val diagnosticsPath = RootPaths.diagnostics(packageName)
        val bootStatusPath = "${RootPaths.transaction(packageName)}/boot-status"
        val moduleStatePath = "${RootPaths.module(packageName)}/state.env"
        val moduleLogPath = "${RootPaths.module(packageName)}/log.txt"

        val command = buildString {
            append("echo '------------'; echo 'Information:'; echo '------------'; ")
            append("printf 'Package: %s\\n' ${shellQuote(packageName)}; ")
            append("printf 'Generated (UTC): '; ")
            append("date -u '+%Y-%m-%d %H:%M:%S UTC' 2>/dev/null || date; ")
            append("echo 'Diagnostic event timestamps use Unix epoch milliseconds; boot service timestamps use seconds.'; ")
            append("echo 'Each source is limited to its newest 32 KiB.'; ")

            appendFileSection("Committed Mount State", committedPath)
            appendFileSection("Active Transaction", activePath)
            appendFileSection("Recent Diagnostic Events", diagnosticsPath, indentTabs = true)
            appendBootStatusSection(bootStatusPath)
            appendFileSection("Root Module State", moduleStatePath)
            appendFileSection("Root Module Service Log", moduleLogPath)

            append("echo; echo '------------'; echo 'Active Mount Layers:'; echo '------------'; ")
            append("echo 'Source: /proc/self/mountinfo'; ")
            append("grep -F ${shellQuote(packageName)} /proc/self/mountinfo 2>/dev/null || ")
            append("echo 'No active mount layers found.'; ")
        }

        val result = runStoreCommand(command)
        result.requireSuccess("Read root mount diagnostics")
        return result.output.trimEnd() + "\n"
    }

    private fun StringBuilder.appendBootStatusSection(path: String) {
        appendFileSection("Boot Status", path)
        append("current_boot_id=\$(cat /proc/sys/kernel/random/boot_id 2>/dev/null); ")
        append("printf 'Current boot ID: %s\\n' \"\$current_boot_id\"; ")
        append("if [ -f ${shellQuote(path)} ]; then ")
        append("recorded_boot_id=\$(sed -n 's/^boot_id=//p' ${shellQuote(path)}); ")
        append("if [ -z \"\$recorded_boot_id\" ] || [ -z \"\$current_boot_id\" ]; then ")
        append("echo 'Boot status age is unknown: this record has no verifiable boot identity.'; ")
        append("elif [ \"\$recorded_boot_id\" != \"\$current_boot_id\" ]; then ")
        append("echo 'Boot status is from an earlier boot; it does not describe this boot.'; ")
        append("else echo 'Boot status belongs to the current boot.'; fi; ")
        append("echo 'This is the last boot-service checkpoint; Manager recovery may have changed the mount since then.'; ")
        append("fi; ")
    }

    private fun StringBuilder.appendFileSection(
        title: String,
        path: String,
        indentTabs: Boolean = false
    ) {
        append("echo; echo '------------'; printf '%s:\\n' ${shellQuote(title)}; echo '------------'; ")
        append("printf 'Source: %s\\n' ${shellQuote(path)}; ")
        append("if [ -f ${shellQuote(path)} ]; then ")
        if (indentTabs) {
            append("tail -c 32768 ${shellQuote(path)} | ")
            append("awk '{ gsub(/ Caused by: /, \"\\nCaused by: \"); ")
            append("gsub(/ Suppressed: /, \"\\nSuppressed: \"); ")
            append("gsub(/\\t/, \"\\n    \"); print; print \"\" }'; ")
        } else {
            append("tail -c 32768 ${shellQuote(path)}; echo; ")
        }
        append("else echo 'Not present.'; fi; ")
    }

    private suspend fun runStoreCommand(command: String): RootCommandResult =
        shell.runIsolatedBounded(
            command,
            STORE_TIMEOUT_SECONDS,
            "root transaction storage"
        )

    private suspend inline fun <reified T> readJson(path: String): T? {
        val result = runStoreCommand(
            "set -eu; if [ -f ${shellQuote(path)} ]; then cat ${shellQuote(path)}; " +
                "else exit $NO_RECORD_STATUS; fi"
        )
        if (result.status == NO_RECORD_STATUS) return null
        result.requireSuccess("Read ${path.substringAfterLast('/')}")
        if (result.stdout.isEmpty()) return null
        return runCatching { json.decodeFromString<T>(result.stdout.joinToString("\n")) }.getOrNull()
    }

    private suspend fun fileExists(path: String, operation: String): Boolean {
        val result = runStoreCommand(
            "if [ -f ${shellQuote(path)} ]; then printf '1\\n'; else printf '0\\n'; fi"
        )
        result.requireSuccess(operation)
        return when (result.stdout.singleOrNull()?.trim()) {
            "1" -> true
            "0" -> false
            else -> error("$operation returned an invalid result")
        }
    }

    private suspend fun atomicWrite(path: String, content: String) {
        val encoded = Base64.getEncoder().encodeToString(content.toByteArray())
        val temp = "$path.tmp"
        val parent = path.substringBeforeLast('/')
        runStoreCommand(
            "set -eu; mkdir -p ${shellQuote(parent)}; chmod 700 ${shellQuote(parent)}; " +
                "printf %s ${shellQuote(encoded)} | base64 -d > ${shellQuote(temp)}; " +
                "chmod 600 ${shellQuote(temp)}; " +
                "sync -f ${shellQuote(temp)} 2>/dev/null || sync; " +
                "mv -f ${shellQuote(temp)} ${shellQuote(path)}; " +
                "sync -f ${shellQuote(parent)} 2>/dev/null || sync"
        ).requireSuccess("Atomically write ${path.substringAfterLast('/')}")
    }

    private companion object {
        // The namespace wrapper can fail before the store command runs. Reserve a distinct exit code for absence.
        const val NO_RECORD_STATUS = 45
        const val STORE_TIMEOUT_SECONDS = 30L
    }
}
