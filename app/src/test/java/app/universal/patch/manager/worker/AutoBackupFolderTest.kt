package app.universal.patch.manager.worker

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Backups written to a folder chosen in the custom file picker, which takes a plain path. */
class AutoBackupFolderTest {
    private val directory: File = Files.createTempDirectory("upm-auto-backup").toFile()
    private val folder = PathBackupFolder(directory)
    private val start = 1_800_000_000_000L

    @AfterTest fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun copies(item: AutoBackupItem) = AutoBackupPolicy.copiesOf(item, folder.names())

    @Test fun aCopyIsWrittenOnlyWhenItsContentChanged() {
        folder.writeCopy(AutoBackupItem.MANAGER_SETTINGS, """{"a":1}""", start)
        folder.writeCopy(AutoBackupItem.MANAGER_SETTINGS, """{"a":1}""", start + 1)
        assertEquals(1, copies(AutoBackupItem.MANAGER_SETTINGS).size)

        folder.writeCopy(AutoBackupItem.MANAGER_SETTINGS, """{"a":2}""", start + 2)
        val written = copies(AutoBackupItem.MANAGER_SETTINGS)
        assertEquals(2, written.size)
        assertEquals("""{"a":2}""", directory.resolve(written.first()).readText())
    }

    @Test fun onlyTheNewestCopiesOfEachKindAreKept() {
        repeat(AutoBackupPolicy.KEEP_COPIES + 3) { index ->
            folder.writeCopy(AutoBackupItem.PATCH_PROFILES, """{"run":$index}""", start + index)
        }
        folder.writeCopy(AutoBackupItem.PATCH_BUNDLES, """{"bundles":[]}""", start)

        val profiles = copies(AutoBackupItem.PATCH_PROFILES)
        assertEquals(AutoBackupPolicy.KEEP_COPIES, profiles.size)
        assertEquals("""{"run":${AutoBackupPolicy.KEEP_COPIES + 2}}""", directory.resolve(profiles.first()).readText())
        // Pruning one kind leaves the others alone
        assertEquals(1, copies(AutoBackupItem.PATCH_BUNDLES).size)
    }

    @Test fun nothingHalfWrittenIsLeftBehind() {
        folder.writeCopy(AutoBackupItem.EVERYTHING, """{"everything":true}""", start)
        assertTrue(folder.names().none { it.endsWith(".partial") })
    }

    @Test fun appEntryZipsAreDeduplicatedAndPrunedIndependently() = runBlocking {
        val archive = Files.createTempFile("upm-app-entries-", ".zip").toFile()
        try {
            val item = AutoBackupItem.APP_ENTRIES
            repeat(AutoBackupPolicy.KEEP_COPIES + 2) { index ->
                archive.writeText("ZIP contents $index")
                folder.writeAppEntriesCopy(archive, start + index)
            }
            folder.writeAppEntriesCopy(archive, start + 100)
            val copies = copies(item)
            assertEquals(AutoBackupPolicy.KEEP_COPIES, copies.size)
            assertTrue(copies.all { it.endsWith(".zip") })
            assertContentEquals(archive.readBytes(), directory.resolve(copies.first()).readBytes())
            val newest = directory.resolve(copies.first())
            newest.writeText("truncated")
            folder.writeAppEntriesCopy(archive, start + AutoBackupPolicy.KEEP_COPIES + 1)
            assertEquals(AutoBackupPolicy.KEEP_COPIES, copies(item).size)
            assertTrue(!newest.exists())
        } finally {
            archive.delete()
        }
    }

    @Test fun everyDistinctKeystoreIsKeptOnce() {
        val first = byteArrayOf(1, 2, 3, 4)
        val second = byteArrayOf(5, 6, 7, 8)
        folder.writeKeystore(first)
        folder.writeKeystore(first)
        folder.writeKeystore(second)

        val keystores = folder.names().filter { it.endsWith(".keystore") }
        assertEquals(2, keystores.size)
        assertContentEquals(first, directory.resolve(AutoBackupPolicy.keystoreName(sha256Hex(first))).readBytes())
    }

    @Test fun aKeystoreCopyCutShortIsReplaced() {
        val key = byteArrayOf(9, 8, 7, 6, 5)
        val name = AutoBackupPolicy.keystoreName(sha256Hex(key))
        directory.resolve(name).writeBytes(key.copyOf(2))

        folder.writeKeystore(key)
        assertContentEquals(key, directory.resolve(name).readBytes())
    }
}
