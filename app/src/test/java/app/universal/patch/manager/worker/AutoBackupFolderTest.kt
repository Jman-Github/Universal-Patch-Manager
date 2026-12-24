package app.universal.patch.manager.worker

import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Backups written to a folder chosen in the custom file picker, which takes a plain path. */
class AutoBackupFolderTest {
    private val directory: File = Files.createTempDirectory("upm-auto-backup").toFile()
    private val folder = PathBackupFolder(directory)
    private val journalDirectory = directory.resolve("write-journals")
    private val journaledFolder = object : BackupFolder by folder {
        override fun writeJournal(item: AutoBackupItem) = BackupWriteJournal(journalDirectory, item)
    }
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

    @Test fun aLowerLimitIsAppliedEvenWhenTheLatestBackupIsUnchanged() {
        val item = AutoBackupItem.MANAGER_SETTINGS
        repeat(4) { folder.writeCopy(item, """{"run":$it}""", start + it) }
        val newest = copies(item).first()

        folder.writeCopy(item, """{"run":3}""", start + 5, copyLimit = 2)
        assertEquals(2, copies(item).size)
        assertEquals(newest, copies(item).first())

        val replace = AutoBackupRetention(replaceExisting = true, copiesToKeep = 2)
        folder.writeCopy(item, """{"run":4}""", start - 1, copyLimit = replace.copyLimit)
        assertEquals(1, copies(item).size)
        assertEquals("""{"run":4}""", directory.resolve(copies(item).single()).readText())
    }

    @Test fun pruningReplacesAnUnchangedBackupWithSameSizeDamage() {
        val item = AutoBackupItem.MANAGER_SETTINGS
        val current = """{"run":2}"""
        folder.writeCopy(item, """{"run":1}""", start)
        folder.writeCopy(item, current, start + 1)
        val damaged = directory.resolve(copies(item).first())
        damaged.writeText("x".repeat(current.length))

        folder.writeCopy(item, current, start + 2, copyLimit = 1)

        assertTrue(!damaged.exists())
        assertEquals(current, directory.resolve(copies(item).single()).readText())
    }

    @Test fun aFailedReplacementLeavesExistingBackupsIntact() {
        val item = AutoBackupItem.PATCH_PROFILES
        folder.writeCopy(item, """{"run":1}""", start)
        val previous = folder.names()
        val unwritable = object : BackupFolder by folder {
            override fun write(name: String, mime: String, writeContents: (OutputStream) -> Unit) {
                throw IOException("Storage full")
            }
        }

        assertFailsWith<IOException> {
            unwritable.writeCopy(item, """{"run":2}""", start + 1, copyLimit = 1)
        }
        assertEquals(previous, folder.names())
    }

    @Test fun pruningLeavesOldCopiesWhenTheNewFileCannotBeVerified() {
        val item = AutoBackupItem.PATCH_PROFILES
        val original = """{"run":1}"""
        folder.writeCopy(item, original, start)
        val previous = copies(item).single()
        val renamed = object : BackupFolder by folder {
            override fun write(name: String, mime: String, writeContents: (OutputStream) -> Unit) =
                folder.write("$name.renamed", mime, writeContents)
        }

        assertFailsWith<IOException> {
            renamed.writeCopy(item, """{"run":2}""", start + 1, copyLimit = 1)
        }
        assertEquals(original, directory.resolve(previous).readText())
    }

    @Test fun pruningLeavesOldCopiesWhenTheNewFileIsCorruptButTheRightSize() {
        val item = AutoBackupItem.PATCH_PROFILES
        val original = """{"run":1}"""
        val current = """{"run":2}"""
        folder.writeCopy(item, original, start)
        val previous = copies(item).single()
        val journalFile = journalDirectory.resolve(item.key)
        val corrupting = object : BackupFolder by journaledFolder {
            override fun write(name: String, mime: String, writeContents: (OutputStream) -> Unit) =
                folder.write(name, mime) { it.write("x".repeat(current.length).toByteArray()) }
        }

        assertFailsWith<IOException> {
            corrupting.writeCopy(item, current, start + 1, copyLimit = 1)
        }
        assertEquals(original, directory.resolve(previous).readText())
        assertTrue(journalFile.isFile)

        journaledFolder.writeCopy(item, current, start + 2, copyLimit = 2)

        assertTrue(!journalFile.exists())
        assertEquals(listOf(current, original), copies(item).map { directory.resolve(it).readText() })
    }

    @Test fun backupsCanBeVerifiedWhenTheFolderDoesNotReportTheirSize() {
        val item = AutoBackupItem.PATCH_PROFILES
        val unknownLength = object : BackupFolder by folder {
            override fun length(name: String): Long? = null
        }

        unknownLength.writeCopy(item, """{"run":1}""", start)
        val current = """{"run":2}"""
        unknownLength.writeCopy(item, current, start + 1, copyLimit = 1)

        assertEquals(current, directory.resolve(copies(item).single()).readText())
    }

    @Test fun aFolderWithoutFileSizesKeepsAnUnchangedBackupWithoutRewritingIt() {
        val item = AutoBackupItem.PATCH_PROFILES
        val current = """{"run":2}"""
        folder.writeCopy(item, """{"run":1}""", start)
        folder.writeCopy(item, current, start + 1)
        val previous = copies(item)
        val unknownLength = object : BackupFolder by folder {
            override fun length(name: String): Long? = null
        }

        unknownLength.writeCopy(item, current, start + 2)
        assertEquals(previous, copies(item))

        unknownLength.writeCopy(item, current, start + 3, copyLimit = 1)
        assertEquals(listOf(previous.first()), copies(item))
    }

    @Test fun interruptedProviderWritesDoNotCountTowardRetentionAfterRestart() {
        val item = AutoBackupItem.PATCH_PROFILES
        val original = """{"run":1}"""
        folder.writeCopy(item, original, start)
        val journalFile = journalDirectory.resolve(item.key)
        val interrupted = AutoBackupPolicy.copyName(item, start + 1, sha256Hex("""{"run":2}""".toByteArray()))
        assertFailsWith<IOException> {
            journaledFolder.writeJournal(item).write(interrupted) {
                directory.resolve(interrupted).writeText("{")
                throw IOException("Interrupted")
            }
        }

        val current = """{"run":3}"""
        journaledFolder.writeCopy(item, current, start + 2, copyLimit = 2)
        assertTrue(!directory.resolve(interrupted).exists())
        assertTrue(!journalFile.exists())
        assertEquals(listOf(current, original), copies(item).map { directory.resolve(it).readText() })
    }

    @Test fun completedProviderWritesSurviveRecoveryWithAMarkerStillPresent() {
        val item = AutoBackupItem.PATCH_PROFILES
        val complete = """{"run":2}"""
        folder.writeCopy(item, """{"run":1}""", start)
        val journalFile = journalDirectory.resolve(item.key)
        val completedName = AutoBackupPolicy.copyName(item, start + 1, sha256Hex(complete.toByteArray()))
        assertFailsWith<IOException> {
            journaledFolder.writeJournal(item).write(completedName) {
                directory.resolve(completedName).writeText(complete)
                throw IOException("Stopped before clearing the marker")
            }
        }

        val current = """{"run":3}"""
        journaledFolder.writeCopy(item, current, start + 2, copyLimit = 2)

        assertTrue(!journalFile.exists())
        assertEquals(listOf(current, complete), copies(item).map { directory.resolve(it).readText() })
    }

    @Test fun anUnreadableInterruptedWriteDoesNotBlockOtherBackupTypes() {
        val interruptedItem = AutoBackupItem.PATCH_PROFILES
        val interruptedName = AutoBackupPolicy.copyName(interruptedItem, start, sha256Hex("complete".toByteArray()))
        assertFailsWith<IOException> {
            journaledFolder.writeJournal(interruptedItem).write(interruptedName) {
                directory.resolve(interruptedName).writeText("partial")
                throw IOException("Interrupted")
            }
        }
        val flakyProvider = object : BackupFolder by journaledFolder {
            override fun openInput(name: String): InputStream? {
                if (name == interruptedName) throw IOException("Backup is temporarily unreadable")
                return journaledFolder.openInput(name)
            }
        }

        assertFailsWith<IOException> {
            flakyProvider.writeCopy(interruptedItem, "complete", start + 1)
        }
        val healthyItem = AutoBackupItem.MANAGER_SETTINGS
        flakyProvider.writeCopy(healthyItem, """{"settings":true}""", start + 1)

        assertEquals("""{"settings":true}""", directory.resolve(copies(healthyItem).single()).readText())
        assertTrue(journalDirectory.resolve(interruptedItem.key).isFile)
        assertTrue(!journalDirectory.resolve(healthyItem.key).exists())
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
            folder.writeAppEntriesCopy(archive, start + 101, copyLimit = 2)
            assertEquals(2, copies(item).size)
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
