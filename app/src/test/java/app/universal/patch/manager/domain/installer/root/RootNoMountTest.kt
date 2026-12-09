package app.universal.patch.manager.domain.installer.root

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

    private class FakeShell(private val probe: String, private var rule: String = "", private val applyRule: Boolean = true, private val loseAck: Boolean = false) : RootShellGateway {
        val commands = mutableListOf<String>()
        override suspend fun run(command: String): RootCommandResult {
            commands += command
            val output = when {
                command.startsWith("for nm in") -> listOf(probe)
                command.endsWith(" rule list") -> listOf(rule)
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
