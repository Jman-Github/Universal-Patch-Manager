package app.universal.patch.manager.domain.installer.root

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MountTableReaderTest {
    private val reader = MountTableReader()

    @Test
    fun `parses escaped paths and optional fields`() {
        val entry = reader.parseLine(
            "36 25 0:32 /source\\040apk /data/app/pkg\\040name/base.apk rw,nosuid shared:7 - ext4 /dev/block/dm-3 rw,seclabel"
        )
        requireNotNull(entry)
        assertEquals("/source apk", entry.root)
        assertEquals("/data/app/pkg name/base.apk", entry.mountPoint)
        assertEquals("/dev/block/dm-3", entry.source)
        assertEquals(setOf("rw", "nosuid"), entry.options)
    }

    @Test
    fun `rejects truncated mountinfo`() {
        assertNull(reader.parseLine("1 2 3"))
    }

    @Test
    fun `empty mount table does not prove a clear target`() = runBlocking {
        for (lines in listOf(emptyList(), listOf(""), listOf("  "))) {
            assertFailsWith<RootInspectionException> { snapshot(lines).mountsAt(setOf("/data/app/base.apk")) }
        }
    }

    @Test
    fun `mount snapshot must include the namespace root`(): Unit = runBlocking {
        assertFailsWith<RootInspectionException> { snapshot(listOf(BIND)).read() }
    }

    @Test
    fun `one malformed row invalidates the entire snapshot`() = runBlocking {
        for (bad in listOf(
            "", "unexpected", "36 25 0:32 / /data/app/base.apk rw - ext4 /dev/dm-3",
            BIND.replace("36 25", "bad 25"), BIND.replace("0:32", "unknown"),
            BIND.replace("/source", "source"), BIND.replace("/data", "data"),
            BIND.replace(" - ", " "), BIND.replace(" ext4 ", "  "), "$BIND extra"
        )) {
            assertFailsWith<RootInspectionException>(bad) { snapshot(listOf(ROOT, bad, BIND)).read() }
        }
    }

    @Test
    fun `failed or noisy mount reads do not authorize cleanup`() = runBlocking {
        for ((status, errors) in listOf(1 to emptyList(), 0 to listOf("read failed"))) {
            assertFailsWith<RootInspectionException> { snapshot(listOf(ROOT), status, errors).read() }
        }
    }

    @Test
    fun `root alone is clear and a complete escaped snapshot preserves its layers`() = runBlocking {
        val path = "/data/app/pkg name/base.apk"
        assertEquals(emptyList(), snapshot(listOf(ROOT)).mountsAt(setOf(path)))
        val layer = snapshot(listOf(ROOT, BIND)).mountsAt(setOf(path)).single()
        assertEquals("/source apk (deleted)", layer.root)
        assertEquals("/dev/block/dm-3", layer.source)
        assertEquals(listOf(layer), reader.parse(listOf("unexpected", BIND)))
    }

    private fun snapshot(lines: List<String>, status: Int = 0, errors: List<String> = emptyList()) =
        MountTableReader(object : RootShellGateway {
            override suspend fun run(command: String) = RootCommandResult(status, lines, errors)
        })

    private companion object {
        const val ROOT = "25 0 253:0 / / ro,relatime shared:1 - erofs /dev/block/dm-0 ro,seclabel"
        const val BIND = "36 25 0:32 /source\\040apk\\040(deleted) /data/app/pkg\\040name/base.apk " +
            "rw,nosuid shared:7 master:1 propagate_from:4 - ext4 /dev/block/dm-3 rw,seclabel"
    }
}
