package app.universal.patch.manager.domain.installer.root

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RootTransactionStoreTest {
    @Test
    fun `journal state is synchronized before atomic rename`() = runBlocking {
        val shell = RecordingStoreShell()
        val store = RootTransactionStore(shell)

        store.writeActive(journal())

        val command = shell.commands.single()
        val write = command.indexOf("active.json.tmp")
        val syncFile = command.indexOf("sync -f", write)
        val rename = command.indexOf("mv -f", syncFile)
        val syncParent = command.indexOf("sync -f", rename)
        assertTrue(write >= 0)
        assertTrue(syncFile > write)
        assertTrue(rename > syncFile)
        assertTrue(syncParent > rename)
    }

    @Test
    fun `truncated active journal remains detectable for conservative recovery`() = runBlocking {
        val shell = RecordingStoreShell(truncatedActive = true)
        val store = RootTransactionStore(shell)

        assertTrue(store.activeExists(PACKAGE))
        assertNull(store.readActive(PACKAGE))
    }

    @Test
    fun `missing journal still reads as absent`() = runBlocking {
        val store = RootTransactionStore(RecordingStoreShell())

        assertNull(store.readActive(PACKAGE))
    }

    @Test
    fun `existence check failure is not treated as file absence`(): Unit = runBlocking {
        val shell = RecordingStoreShell(failExistenceCheck = true)
        val store = RootTransactionStore(shell)

        assertFailsWith<RootCommandException> {
            store.committedExists(PACKAGE)
        }
    }

    @Test
    fun `journal read failure is not treated as missing or corrupt state`(): Unit = runBlocking {
        val shell = RecordingStoreShell(failRead = true)
        val store = RootTransactionStore(shell)

        assertFailsWith<RootCommandException> {
            store.readActive(PACKAGE)
        }
    }

    @Test
    fun `transaction listing failure is not treated as an empty store`(): Unit = runBlocking {
        val shell = RecordingStoreShell(failList = true)
        val store = RootTransactionStore(shell)

        assertFailsWith<RootCommandException> {
            store.listIncompletePackages()
        }
    }

    @Test
    fun `completed journal remains until snapshot cleanup is confirmed`() = runBlocking {
        val shell = RecordingStoreShell()
        val store = RootTransactionStore(shell)

        store.complete(journal(), null)

        assertTrue(shell.commands.none { it.startsWith("set -eu; rm -f") && it.contains("active.json") })
    }

    @Test
    fun `only an unfinished service checkpoint for this boot and transaction needs a stop`() = runBlocking {
        val checkpoint = serviceCheckpoint(CURRENT_BOOT)
        var status = checkpoint
        val shell = object : RootShellGateway {
            override suspend fun run(command: String): RootCommandResult {
                assertTrue("/proc/sys/kernel/random/boot_id" in command && "/boot-status" in command)
                return RootCommandResult(0, listOf("boot_id=$CURRENT_BOOT") + status.lines(), emptyList())
            }
        }
        val store = RootTransactionStore(shell)
        assertTrue(store.pendingBootStop(PACKAGE, "tx") == checkpoint)
        assertNull(store.pendingBootStop(PACKAGE, "other"))
        status = serviceCheckpoint(PREVIOUS_BOOT)
        assertNull(store.pendingBootStop(PACKAGE, "tx"))
        status = checkpoint.replace("REPAIR_REQUIRED", "VERIFIED")
        assertNull(store.pendingBootStop(PACKAGE, "tx"))
        status = checkpoint.replace("REPAIR_REQUIRED", "DEFERRED")
        assertTrue(store.pendingBootStop(PACKAGE, "tx") == status)
        status = serviceCheckpoint("")
        assertTrue(store.pendingBootStop(PACKAGE, "tx") == status)
    }

    @Test
    fun `a malformed current boot ID cannot dismiss a pending service stop`() = runBlocking {
        for (boot in malformedBootIds) assertPendingStop(currentBoot = boot, recordedBoot = CURRENT_BOOT)
    }

    @Test
    fun `a malformed checkpoint boot ID cannot dismiss a pending service stop`() = runBlocking {
        for (boot in malformedBootIds) assertPendingStop(currentBoot = CURRENT_BOOT, recordedBoot = boot)
    }

    private suspend fun assertPendingStop(currentBoot: String, recordedBoot: String) {
        val checkpoint = serviceCheckpoint(recordedBoot)
        val store = RootTransactionStore(object : RootShellGateway {
            override suspend fun run(command: String) =
                RootCommandResult(0, listOf("boot_id=$currentBoot") + checkpoint.lines(), emptyList())
        })
        assertEquals(checkpoint, store.pendingBootStop(PACKAGE, "tx"))
        assertNull(store.pendingBootStop(PACKAGE, "other"))
    }

    @Test
    fun `only an exact checkpoint acknowledgement waives a pending service stop`(): Unit = runBlocking {
        val dir = Files.createTempDirectory("boot-stop-").toFile()
        try {
            val bash = System.getenv("URV_TEST_SHELL")
                ?: File("C:/Program Files/Git/bin/bash.exe").takeIf { it.isFile }?.path ?: "bash"
            var failComparison = false
            val store = RootTransactionStore(object : RootShellGateway {
                override suspend fun run(command: String): RootCommandResult {
                    val local = command.replace(RootPaths.transaction(PACKAGE), ".")
                        .replace("/proc/sys/kernel/random/boot_id", "boot-id")
                    check("/data/" !in local && "/proc/" !in local && "./boot-status" in local)
                    val process = ProcessBuilder(bash, "--posix", "-s").directory(dir).redirectErrorStream(true).start()
                    process.outputStream.bufferedWriter().use {
                        if (failComparison) it.write("cmp() { return 2; }\n")
                        it.write("$local\n")
                    }
                    val lines = process.inputStream.bufferedReader().readLines()
                    return RootCommandResult(process.waitFor(), lines, emptyList())
                }
            })
            val checkpoint = serviceCheckpoint(CURRENT_BOOT)
            dir.resolve("boot-id").writeText("$CURRENT_BOOT\n")
            dir.resolve("boot-status").writeText("$checkpoint\n")
            val ack = dir.resolve("nomount-stop-ack")
            ack.writeText("$checkpoint\n")
            assertNull(store.pendingBootStop(PACKAGE, "tx"))
            val damagedBoot = checkpoint.replace(CURRENT_BOOT, "$CURRENT_BOOT\u0000")
            for (invalid in listOf(checkpoint, "$checkpoint\n\n", "$damagedBoot\n")) {
                ack.writeText(invalid)
                assertEquals(checkpoint, store.pendingBootStop(PACKAGE, "tx"))
            }
            failComparison = true
            assertFailsWith<RootCommandException> { store.pendingBootStop(PACKAGE, "tx") }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `incomplete service checkpoints cannot waive a pending process check`() = runBlocking {
        val complete = listOf(
            "DEFERRED", "boot_id=$CURRENT_BOOT", "source=service", "transaction_id=tx", "updated_epoch_seconds=42"
        )
        var lines = complete
        val store = RootTransactionStore(object : RootShellGateway {
            override suspend fun run(command: String) =
                RootCommandResult(0, listOf("boot_id=$CURRENT_BOOT") + lines, emptyList())
        })
        for (invalid in listOf(
            complete.take(3), complete.take(3) + "transaction_id=", complete.take(3) + "transaction_id=t",
            complete + "transaction_id=other", complete + "boot_id=$PREVIOUS_BOOT", complete + "source=service",
            complete - "source=service", complete - "boot_id=$CURRENT_BOOT", listOf("VERIFIED"),
            listOf("DEFERRED", "boot_id=$PREVIOUS_BOOT", "source=service"), listOf("")
        )) {
            lines = invalid
            assertFailsWith<IllegalStateException>(invalid.toString()) { store.pendingBootStop(PACKAGE, "tx") }
        }
        lines = complete
        assertTrue(store.pendingBootStop(PACKAGE, "tx") == complete.joinToString("\n"))
        assertNull(store.pendingBootStop(PACKAGE, "other"))
    }

    @Test
    fun `redirect activation is atomic and scoped to one boot and transaction`() = runBlocking {
        val writes = mutableListOf<String>()
        var boot = RootCommandResult(0, listOf(CURRENT_BOOT), emptyList())
        val store = RootTransactionStore(object : RootShellGateway {
            override suspend fun run(command: String): RootCommandResult {
                if ("/proc/sys/kernel/random/boot_id" in command) return boot
                writes += command
                return RootCommandResult(0, emptyList(), emptyList())
            }
        })

        store.recordNoMountActivation(PACKAGE, "tx")

        val write = writes.single()
        val content = "boot_id=$CURRENT_BOOT\ntransaction_id=tx\n"
        val encoded = java.util.Base64.getEncoder().encodeToString(content.toByteArray())
        assertTrue(encoded in write)
        assertTrue("${RootPaths.transaction(PACKAGE)}/nomount-activation.tmp" in write)
        assertTrue(write.substringAfter("mv -f ", "").contains("/nomount-activation'"))
        val invalidBoots = malformedBootIds.map { RootCommandResult(0, listOf(it), emptyList()) } + listOf(
            RootCommandResult(0, listOf(PREVIOUS_BOOT, CURRENT_BOOT), emptyList()),
            RootCommandResult(1, listOf(CURRENT_BOOT), emptyList())
        )
        for (invalid in invalidBoots) {
            boot = invalid
            assertFailsWith<Exception> { store.recordNoMountActivation(PACKAGE, "tx") }
        }
        assertTrue(writes.size == 1)
    }

    @Test
    fun `missing boot checkpoint is distinct from a failed read`(): Unit = runBlocking {
        var exitCode = 45
        val store = RootTransactionStore(object : RootShellGateway {
            override suspend fun run(command: String) = RootCommandResult(exitCode, emptyList(), emptyList())
        })
        assertNull(store.pendingBootStop(PACKAGE, "tx"))
        assertNull(store.readActive(PACKAGE))
        assertNull(store.readCommitted(PACKAGE))
        for (failure in listOf(1, NAMESPACE_PREFLIGHT_FAILED)) {
            exitCode = failure
            assertFailsWith<RootCommandException> { store.pendingBootStop(PACKAGE, "tx") }
            assertFailsWith<RootCommandException> { store.readActive(PACKAGE) }
            assertFailsWith<RootCommandException> { store.readCommitted(PACKAGE) }
        }
    }

    @Test
    fun `diagnostics export uses readable named sections`() = runBlocking {
        val shell = RecordingStoreShell()
        val store = RootTransactionStore(shell)

        store.exportDiagnostics(PACKAGE)

        val command = shell.commands.single()
        assertTrue(command.contains("Information:"))
        assertTrue(command.contains("Committed Mount State"))
        assertTrue(command.contains("Recent Diagnostic Events"))
        assertTrue(command.contains("Root Module State"))
        assertTrue(command.contains("Active Mount Layers:"))
        assertTrue(command.contains("gsub(/ Caused by: /"))
        assertTrue(command.contains("gsub(/\\t/"))
        assertTrue(command.contains("Not present."))
    }

    private class RecordingStoreShell(
        private val truncatedActive: Boolean = false,
        private val failExistenceCheck: Boolean = false,
        private val failRead: Boolean = false,
        private val failList: Boolean = false
    ) : RootShellGateway {
        val commands = mutableListOf<String>()

        override suspend fun run(command: String): RootCommandResult {
            commands += command
            return when {
                command.startsWith("set -eu; if [ -f") && failRead ->
                    RootCommandResult(-1, emptyList(), emptyList())
                command.startsWith("set -eu; if [ -f") && truncatedActive ->
                    success("{\"transactionId\":")
                command.startsWith("set -eu; if [ -f") ->
                    RootCommandResult(45, emptyList(), emptyList())
                command.startsWith("if [ -f") && failExistenceCheck ->
                    RootCommandResult(1, emptyList(), listOf("existence check failed"))
                command.startsWith("if [ -f") && truncatedActive -> success("1")
                command.startsWith("if [ -f") -> success("0")
                command.startsWith("set -eu; for f in ") && failList ->
                    RootCommandResult(-1, emptyList(), emptyList())
                else -> success()
            }
        }

        private fun success(vararg output: String) = RootCommandResult(0, output.toList(), emptyList())
    }

    private companion object {
        const val PACKAGE = "com.example.app"
        const val CURRENT_BOOT = "43a8d5ea-3c4f-4936-938b-d6c44a7c343e"
        const val PREVIOUS_BOOT = "01cc702d-6b20-437f-9577-71c209d704c5"
        val malformedBootIds = listOf(CURRENT_BOOT.dropLast(1), CURRENT_BOOT.uppercase(), "not-a-uuid", "")

        fun serviceCheckpoint(boot: String) =
            "REPAIR_REQUIRED\nboot_id=$boot\nsource=service\ntransaction_id=tx\nupdated_epoch_seconds=42"

        fun journal() = RootMountJournal(
            transactionId = "tx",
            packageName = PACKAGE,
            userId = 0,
            operation = RootMountOperation.SWITCH_PATCHED_BUILD,
            phase = RootMountPhase.PREPARING,
            startedAtEpochMs = 1
        )
    }
}
