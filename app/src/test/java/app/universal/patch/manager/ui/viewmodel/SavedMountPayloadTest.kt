package app.universal.patch.manager.ui.viewmodel

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class SavedMountPayloadTest {
    @Test
    fun `same version replacement publishes the selected APK before its metadata`() = withFiles { saved, target ->
        PendingPatchedAppReplacement.persistSavedInstall(saved, target) {
            assertEquals("variant B", target.readText())
        }
        assertEquals("variant B", target.readText())
        assertEquals("variant B", saved.readText())
    }

    @Test
    fun `failed saved install restores the previous APK without consuming the selection`() = withFiles { saved, target ->
        assertFailsWith<IllegalStateException> {
            PendingPatchedAppReplacement.persistSavedInstall(saved, target) {
                assertEquals("variant B", target.readText())
                error("metadata write failed")
            }
        }
        assertEquals("variant A", target.readText())
        assertEquals("variant B", saved.readText())
    }

    @Test
    fun `cancelled saved install removes only the newly created target`() = withFiles { saved, target ->
        assertTrue(target.delete())
        assertFailsWith<CancellationException> {
            PendingPatchedAppReplacement.persistSavedInstall(saved, target) {
                assertEquals("variant B", target.readText())
                throw CancellationException("cancelled")
            }
        }
        assertFalse(target.exists())
        assertEquals("variant B", saved.readText())
    }

    @Test
    fun `cancellation during post-commit pruning keeps the published APK and propagates`() = withFiles { saved, target ->
        coroutineScope {
            val committed = CompletableDeferred<String>()
            val resumePruning = CompletableDeferred<Unit>()
            var pruned = false
            var propagated = false
            val save = launch {
                try {
                    PendingPatchedAppReplacement.persistSavedInstall(saved, target) {
                        committed.complete(target.readText())
                        resumePruning.await()
                        pruned = true
                    }
                } catch (cancelled: CancellationException) {
                    propagated = true
                    throw cancelled
                }
            }
            assertEquals("variant B", committed.await())
            save.cancel()
            resumePruning.complete(Unit)
            save.join()
            assertEquals("variant B", target.readText(), "committed APK rolled back")
            assertEquals("variant B", saved.readText())
            assertTrue(pruned)
            assertTrue(propagated)
        }
    }

    @Test
    fun `cancellation before replacement skips the metadata write`() = withFiles { saved, target ->
        var wrote = false
        coroutineScope {
            launch {
                cancel()
                PendingPatchedAppReplacement.persistSavedInstall(saved, target) { wrote = true }
            }.join()
        }
        assertFalse(wrote, "cancelled write started")
        assertEquals("variant A", target.readText())
        assertEquals("variant B", saved.readText())
    }

    @Test
    fun `real package selection does not rewrite its own APK`() = withFiles { _, target ->
        PendingPatchedAppReplacement.persistSavedInstall(target, target) {
            assertEquals(setOf("example.app_2.apk", "example.app__bundle_b_2.apk"), target.parentFile!!.list()!!.toSet())
        }
        assertEquals("variant A", target.readText())
    }

    @Test
    fun `lost saved APK cannot publish replacement metadata`() = withFiles { saved, target ->
        assertTrue(saved.delete())
        assertFailsWith<IllegalStateException> {
            PendingPatchedAppReplacement.persistSavedInstall(saved, target) {
                throw AssertionError("published missing APK")
            }
        }
        assertEquals("variant A", target.readText())
    }

    private fun withFiles(test: suspend (File, File) -> Unit) = runBlocking {
        val directory = createTempDirectory().toFile()
        try {
            val saved = directory.resolve("example.app__bundle_b_2.apk").apply { writeText("variant B") }
            val target = directory.resolve("example.app_2.apk").apply { writeText("variant A") }
            test(saved, target)
            assertTrue(directory.listFiles()!!.all { it == saved || it == target })
        } finally {
            directory.deleteRecursively()
        }
    }
}
