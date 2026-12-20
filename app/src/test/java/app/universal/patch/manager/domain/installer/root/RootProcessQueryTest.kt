package app.universal.patch.manager.domain.installer.root

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class RootProcessQueryTest {
    private fun query(ps: String, uid: Int = 10123): Pair<Int, String> =
        shell("ps() { $ps; }\n${rootPackageProcessQuery("com.example.app", uid)}")

    private fun shell(command: String): Pair<Int, String> {
        val bash = System.getenv("URV_TEST_SHELL")
            ?: File("C:/Program Files/Git/bin/bash.exe").takeIf { it.isFile }?.path ?: "bash"
        val process = ProcessBuilder(bash, "-s").redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write("$command\n") }
        val output = process.inputStream.bufferedReader().readText().trim().replace("\r\n", "\n")
        return process.waitFor() to output
    }

    private fun owners(user: String, listing: String) = shell(
        """
            pm() {
              case "${'$'}*" in
                'list users') echo Users:; echo 'UserInfo{0:Owner:1}'; echo 'UserInfo{$user:Work:2}' ;;
                'list packages --user 0 com.example.app') echo package:com.example.app2 ;;
                'list packages --user 10 com.example.app') $listing ;;
                *) return 1 ;;
              esac
            }
        """.trimIndent() + "\n" + rootPackageUsersQuery("com.example.app")
    )

    @Test fun `owner query rejects a truncated package result`() {
        assertNotEquals(0, owners("10", "echo package:com.example.ap").first, "truncated result")
    }

    @Test fun `owner query requires a literal package filter even after an exact match`() {
        val listing = "echo package:com.example.app; echo package:comXexampleYapp"
        assertNotEquals(0, owners("10", listing).first, "unrelated result")
    }

    @Test fun `owner query rejects invalid package segments`() {
        for (value in listOf("com.example.app.", "com.example.app..x", "com.example.app.1bad", "")) {
            assertNotEquals(0, owners("10", "echo package:$value").first, "invalid segment: $value")
        }
    }

    @Test fun `valid package substrings do not establish ownership`() {
        val other = "echo package:org.com.example.app_beta; echo package:com.example.app2"
        assertEquals(0 to "", owners("10", other))
        assertEquals(0 to "10", owners("10", "$other; echo package:com.example.app"))
    }

    @Test
    fun `incomplete owner discovery cannot establish a full uninstall`() {
        assertEquals(0 to "10", owners("10", "echo package:com.example.app"))
        assertEquals(0 to "", owners("10", ":"))
        assertNotEquals(0, owners("?", ":").first)
        assertNotEquals(0, owners("10", "echo Error").first)
        assertNotEquals(0, owners("10", "echo package:com.example.app; return 1").first)
    }

    @Test
    fun `remaining owner uid finds custom processes across users after local uninstall`() = runBlocking {
        val uid = remainingPackageUid("com.example.app", setOf(10, 11)) { command ->
            val ownerUid = when (command) {
                "pm list packages --user 10 -U 'com.example.app' 2>/dev/null" -> 1010123
                "pm list packages --user 11 -U 'com.example.app' 2>/dev/null" -> 1110123
                else -> error("Unexpected command: $command")
            }
            RootCommandResult(
                0,
                listOf("package:com.example.app2 uid:1010000", "package:com.example.app uid:$ownerUid"),
                emptyList()
            )
        }
        val rows = "echo '1 0 init'; echo '3 1010123 custom'; echo '4 1110123 worker'; " +
            "echo '5 99000 com.example.app:isolated'; echo '6 1010000 com.example.app2'"
        assertEquals(0 to "3\n4\n5", query(rows, uid))
        assertEquals(0 to "", query("echo '1 0 init'", uid))
        val uninstalled = remainingPackageUid("com.example.app", emptySet()) { error("No owners") }
        assertEquals(0 to "5", query(rows, uninstalled))
    }

    @Test fun `owner query rejects a duplicate exact package`() {
        val twice = "echo package:com.example.app; echo package:com.example.app"
        assertNotEquals(0, owners("10", twice).first, "duplicate exact package")
    }

    @Test fun `owner UID query rejects malformed siblings`() = rejectUidSibling("com.example.app..x")

    @Test fun `owner UID query rejects unrelated siblings`() = rejectUidSibling("org.example.other")

    private fun rejectUidSibling(sibling: String) = runBlocking {
        val rows = listOf("package:com.example.app uid:1010123", "package:$sibling uid:1010124")
        assertFailsWith<IllegalStateException>("invalid UID sibling: $sibling") {
            remainingPackageUid("com.example.app", setOf(10)) { RootCommandResult(0, rows, emptyList()) }
        }
        Unit
    }

    @Test
    fun `remaining owner uid requires successful unambiguous package listings`() = runBlocking {
        val valid = "package:com.example.app uid:1010123"
        assertFailsWith<RootCommandException> {
            remainingPackageUid("com.example.app", setOf(10)) {
                RootCommandResult(1, listOf(valid), emptyList())
            }
        }
        for (rows in listOf(
            emptyList(), listOf("package:com.example.app2 uid:1010123"),
            listOf("package:com.example.app"), listOf("package:com.example.app uid:unknown"),
            listOf("package:com.example.app uid:10123"), listOf("package:com.example.app uid:1000000"),
            listOf("package:com.example.app uid:9999999999"), listOf("$valid uid:1010124"),
            listOf(valid, valid), listOf(valid, "Error: incomplete")
        )) {
            assertFailsWith<IllegalStateException>(rows.toString()) {
                remainingPackageUid("com.example.app", setOf(10)) { RootCommandResult(0, rows, emptyList()) }
            }
        }
        assertFailsWith<IllegalStateException> {
            remainingPackageUid("com.example.app", setOf(10, 11)) { command ->
                val row = if ("--user 10 " in command) valid else "package:com.example.app uid:1110124"
                RootCommandResult(0, listOf(row), emptyList())
            }
        }
        Unit
    }

    @Test fun `failed process listing cannot confirm an app stop`() {
        assertNotEquals(0, query("return 1").first)
        assertNotEquals(0, query("echo '1 0 init'; return 1").first)
    }

    @Test fun `empty or header only process listing cannot confirm an app stop`() {
        assertNotEquals(0, query(":").first)
        assertNotEquals(0, query("echo 'PID UID NAME'").first)
    }

    @Test
    fun `a name only snapshot cannot rule out a surviving custom process`() {
        val fallback = "[ \"\$3\" = PID,NAME ] || return 1; echo '1 init'; echo '7 org.example.worker'"
        assertNotEquals(0, query(fallback).first)
        assertNotEquals(0, query("echo '1 0 init'; echo '7 unknown org.example.worker'").first)
    }

    @Test fun `malformed process rows cannot hide a surviving app`() {
        for (row in listOf(
            "? 10123 custom", "2147483648 10123 custom", "0 10123 custom", "12 4294967296 custom",
            "PID UID NAME", "incomplete", "7 10123", "? 0 unrelated"
        )) {
            assertNotEquals(0, query("echo '1 0 init'; echo '$row'").first, row)
        }
        assertEquals(0 to "", query("echo 'PID UID ARGS'; echo '1 0 init'"))
        assertEquals(0 to "7", query("echo 'PID UID NAME'; echo '1 0 init'; echo '7 10123 custom'"))
    }

    @Test fun `process query retains uid child process and name only matches`() {
        val rows = "echo 'PID UID NAME'; echo '1 0 init'; echo '3 110123 custom'; " +
            "echo '5 90231 com.example.app:isolated'; echo '6 12345 com.example.app2'"
        assertEquals(0 to "3\n5", query(rows))
        assertEquals(0 to "5", query(rows, uid = -1))
        assertEquals(0 to "", query("echo '1 0 init'"))
        val fallback = "[ \"\$3\" = PID,UID,ARGS ] || return 1; echo '1 0 init'; " +
            "echo '7 99000 com.example.app'; echo '9 10123 org.example.worker --play'"
        assertEquals(0 to "7\n9", query(fallback))
    }
}
