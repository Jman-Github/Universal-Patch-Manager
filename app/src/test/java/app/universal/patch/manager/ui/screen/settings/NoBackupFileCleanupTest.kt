package app.universal.patch.manager.ui.screen.settings

import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class NoBackupFileCleanupTest {
    @Test
    fun countsAndClearsOnlyFilesOutsideTheGitLabStoreAndInstallerShare() {
        val root = createTempDirectory("no-backup-cleanup").toFile()
        try {
            val share = root.resolve("installer_share").apply { mkdir() }
            val cleanup = NoBackupFileCleanup(root, share)
            val store = "gitlab-bundles.preferences_pb"
            val protectedFiles = listOf(
                root.resolve(store),
                root.resolve("$store.tmp"),
                root.resolve("$store.lock"),
                root.resolve("$store.version"),
                share.resolve("pending.apk")
            )
            protectedFiles.forEach { it.writeText(it.name) }
            assertEquals(0L, cleanup.clearableBytes())

            val unrelated = root.resolve("$store.old").apply { writeText("disposable") }
            val scratch = root.resolve("scratch").apply { mkdir() }
            val nested = scratch.resolve("payload").apply { writeText("temporary") }
            val expected = unrelated.length() + nested.length()
            assertEquals(expected, cleanup.clearableBytes())
            assertEquals(expected, cleanup.clear())
            assertEquals(0L, cleanup.clearableBytes())
            assertFalse(unrelated.exists())
            assertFalse(scratch.exists())
            protectedFiles.forEach { assertEquals(it.name, it.readText()) }
        } finally {
            root.deleteRecursively()
        }
    }
}
