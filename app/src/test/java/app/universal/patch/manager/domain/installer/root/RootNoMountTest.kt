package app.universal.patch.manager.domain.installer.root

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RootNoMountTest {
    @Test
    fun `available accepts a known binary on protocol 22`() = runBlocking {
        val noMount = RootNoMount(FakeShell("$BINARY 22 (605)"))

        val binary = noMount.available()

        assertEquals(BINARY, binary?.path)
        assertEquals(22, binary?.protocol)
    }

    @Test
    fun `available rejects an old protocol and an unknown path`() = runBlocking {
        assertFalse(RootNoMount(FakeShell("$BINARY 21 (410)")).isAvailable())
        assertFalse(RootNoMount(FakeShell("/usr/bin/nm 22 (605)")).isAvailable())
    }

    @Test
    fun `a broken version probe is not cached as an empty rule table`() = runBlocking {
        val bash = System.getenv("URV_TEST_SHELL")
            ?: File("C:/Program Files/Git/bin/bash.exe").takeIf { it.isFile }?.path ?: "bash"
        // Run the actual probe with a failing executable, then one returning no version.
        for (binary in listOf("/bin/false", "/bin/true")) {
            var probes = 0
            val nm = RootNoMount(object : RootShellGateway {
                override suspend fun run(command: String): RootCommandResult {
                    if (command.endsWith(" rule list")) {
                        return RootCommandResult(0, listOf("$TARGET -> $PATCHED [UID: 0-4294967295 excl 1000]"), emptyList())
                    }
                    check(command.startsWith("for nm in"))
                    if (++probes > 1) return RootCommandResult(0, listOf("$BINARY 22 (605)"), emptyList())
                    val script = command.replaceBefore("; do", "for nm in $binary")
                    val process = ProcessBuilder(bash, "-s").redirectErrorStream(true).start()
                    process.outputStream.bufferedWriter().use { it.write("[ -x $binary ] || exit 99\n$script\n") }
                    val lines = process.inputStream.bufferedReader().readLines()
                    val status = process.waitFor()
                    check(status != 99)
                    return RootCommandResult(status, lines, emptyList())
                }
            })
            kotlin.test.assertFailsWith<RootCommandException> { nm.ruleState(TARGET, PATCHED) }
            assertEquals(RootNoMount.RuleState.OWNED, nm.ruleState(TARGET, PATCHED))
            assertEquals(2, probes)
        }
    }

    @Test
    fun `redirect adds a scoped rule without deleting unrelated rules`() = runBlocking {
        val shell = FakeShell("$BINARY 22 (605)")
        assertTrue(RootNoMount(shell).redirect(TARGET, PATCHED))
        assertTrue(shell.commands.any { it.contains("rule add $SCOPE") })
        assertFalse(shell.commands.any { it.contains("rule del") })
    }

    @Test
    fun `foreign rules are neither accepted nor deleted`() = runBlocking {
        val shell = FakeShell("$BINARY 22 (605)", "$TARGET -> /foreign.apk")
        val nm = RootNoMount(shell)
        kotlin.test.assertFailsWith<IllegalStateException> { nm.verifiedRedirect(TARGET, PATCHED) }
        kotlin.test.assertFailsWith<IllegalStateException> { nm.removeRules(setOf(TARGET), PATCHED) }
        assertFalse(shell.commands.any { it.contains("rule del") })
    }

    @Test
    fun `a later conflicting target prevents every rule deletion`() = runBlocking {
        val stale = "/data/app/old/base.apk"
        val shell = FakeShell("$BINARY 22 (605)", "$TARGET -> $PATCHED [UID: 0-4294967295 excl 1000]\n$stale -> /other.apk")
        kotlin.test.assertFailsWith<IllegalStateException> {
            RootNoMount(shell).removeRules(linkedSetOf(TARGET, stale), PATCHED)
        }
        assertFalse(shell.commands.any { "rule del" in it })
    }

    @Test
    fun `conflicts explain how to release the redirect without changing it`() = runBlocking {
        val shell = FakeShell("$BINARY 22 (605)", "$TARGET -> /other.apk [UID: 0-4294967295 excl 1000]")
        val nm = RootNoMount(shell)
        val failures = listOf(
            kotlin.test.assertFailsWith<IllegalStateException> { nm.verifiedRedirect(TARGET, PATCHED) },
            kotlin.test.assertFailsWith<IllegalStateException> { nm.redirect(TARGET, PATCHED) },
            kotlin.test.assertFailsWith<IllegalStateException> { nm.removeRules(setOf(TARGET), PATCHED) }
        )
        assertFalse(shell.commands.any { it.contains("rule add") || it.contains("rule del") })
        failures.forEach { failure ->
            val message = failure.message.orEmpty()
            assertTrue(message.contains("NoMount") && message.contains(TARGET), message)
            assertTrue(message.contains("unmount", ignoreCase = true) && message.contains("manager"), message)
        }
    }

    @Test
    fun `target appearing only as a destination is not a conflict`() = runBlocking {
        val nm = RootNoMount(FakeShell("$BINARY 22 (605)", "/other.apk -> $TARGET"))
        assertFalse(nm.anyRule(setOf(TARGET)))
    }

    @Test
    fun `success without an installed rule fails verification`() = runBlocking {
        val nm = RootNoMount(FakeShell("$BINARY 22 (605)", applyRule = false))
        kotlin.test.assertFailsWith<IllegalStateException> { nm.redirect(TARGET, PATCHED) }
        Unit
    }

    @Test
    fun `lost acknowledgements reconcile against the live rule table`() = runBlocking {
        val nm = RootNoMount(FakeShell("$BINARY 22 (605)", loseAck = true))
        assertTrue(nm.redirect(TARGET, PATCHED))
        nm.removeRules(setOf(TARGET), PATCHED)
        assertFalse(nm.anyRule(setOf(TARGET)))
    }

    @Test
    fun `a partial row naming only the target rejects the rule listing`() = runBlocking {
        val owned = "$TARGET -> $PATCHED [UID: 0-4294967295 excl 1000]"
        for (rule in listOf(TARGET, "$owned\n$TARGET")) {
            val shell = FakeShell("$BINARY 22 (605)", rule)
            val nm = RootNoMount(shell)
            kotlin.test.assertFailsWith<RootInspectionException> { nm.verifiedRedirect(TARGET, PATCHED) }
            kotlin.test.assertFailsWith<RootInspectionException> { nm.anyRule(setOf(TARGET)) }
            kotlin.test.assertFailsWith<RootInspectionException> { nm.removeRules(setOf(TARGET), PATCHED) }
            kotlin.test.assertFailsWith<RootInspectionException> { nm.redirect(TARGET, PATCHED) }
            assertFalse(shell.commands.any { it.contains("rule add") || it.contains("rule del") })
        }
    }

    private class FakeShell(private val probe: String, private var rule: String = "", private val applyRule: Boolean = true, private val loseAck: Boolean = false) : RootShellGateway {
        val commands = mutableListOf<String>()
        override suspend fun run(command: String): RootCommandResult {
            commands += command
            val output = when {
                command.startsWith("for nm in") -> listOf(probe)
                command.endsWith(" rule list") -> rule.lines()
                command.contains("rule add") -> {
                    if (applyRule) rule = "$TARGET -> $PATCHED [UID: 0-4294967295 excl 1000]"
                    emptyList()
                }
                command.contains("rule del") -> {
                    rule = ""
                    emptyList()
                }
                else -> emptyList()
            }
            if (loseAck && ("rule add" in command || "rule del" in command)) {
                throw IllegalStateException("timeout", java.util.concurrent.TimeoutException())
            }
            return RootCommandResult(0, output, emptyList())
        }
    }

    private companion object {
        const val BINARY = "/data/adb/modules/nomount/bin/nm"
        const val TARGET = "/data/app/com.example.app/base.apk"
        const val PATCHED = "/data/adb/modules/com.example.app-revanced/com.example.app.apk"
        const val SCOPE = "--uid-range all --uid-excluded 1000-1000"
    }
}
