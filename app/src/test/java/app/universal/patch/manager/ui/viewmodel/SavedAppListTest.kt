package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.withSavedAppMutation
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking

class SavedAppListTest {
    private val installed = InstalledApp("example.app", "example.app", "2", InstallType.MOUNT, 0)
    private val saved = installed.copy(
        currentPackageName = "example.app__bundle_a",
        installType = InstallType.SAVED
    )

    @Test
    fun `bulk delete counts only entries that remove a root module`() {
        val rows = listOf(
            saved.copy(useMount = true),
            installed.copy(currentPackageName = "other.app", installType = InstallType.DEFAULT),
            installed.copy(currentPackageName = "store.app", installType = InstallType.ROOT_PLAY_STORE)
        ).associateByTo(mutableMapOf()) { it.currentPackageName }
        assertEquals(0, SavedAppDeleteSelection(rows).rootMountCount)
        rows[installed.currentPackageName] = installed
        val mixed = SavedAppDeleteSelection(rows)
        assertEquals(4, mixed.entries.size)
        assertEquals(1, mixed.rootMountCount)
        rows["other.app"] = installed.copy(currentPackageName = "other.app")
        assertEquals(2, SavedAppDeleteSelection(rows).rootMountCount)
        assertEquals(InstallType.DEFAULT, mixed.entries.getValue("other.app").installType)
        assertEquals(1, SavedAppDeleteSelection(mapOf(installed.currentPackageName to installed)).rootMountCount)
    }

    @Test
    fun `bundle remap keeps the mounted row actionable and preserves installer attribution`() {
        val selected = installed.copy(customInstallerPackageName = "com.android.vending")
        val current = selected.copy(sortOrder = 3, versionCode = 42L)
        val payload = PatchProfilePayload(emptyList(), patchedAt = 7L)
        val updated = selected.remappedActionRow(current, payload, 42L)
        assertEquals(current.copy(selectionPayload = payload), updated)
        assertTrue(current.copy(selectionPayload = payload).matchesActionRow(updated, 42L))
    }

    @Test
    fun `bundle remap cannot recreate a deleted entry or replace a newer mount`() {
        val payload = PatchProfilePayload(emptyList(), patchedAt = 7L)
        val selected = installed.copy(installType = InstallType.SAVED)
        for (row in listOf(null, installed, selected.copy(selectionPayload = payload.copy(patchedAt = 8L)))) {
            assertEquals(null, selected.remappedActionRow(row, payload, null))
        }
    }

    @Test
    fun `delete and replacement keep the same package locked through file cleanup`() = runBlocking {
        val key = installed.currentPackageName
        for (deleteFirst in listOf(true, false)) {
            val first = if (deleteFirst) key else saved.currentPackageName
            val second = if (deleteFirst) saved.currentPackageName else key
            val events = mutableListOf<String>()
            val pending = withSavedAppMutation(first) {
                events += "checked"
                val next = async(start = CoroutineStart.UNDISPATCHED) {
                    withSavedAppMutation(second) { events += "next" }
                }
                withSavedAppMutation("other.app") { events += "other" }
                events += "cleanup"
                next
            }
            pending.await()
            assertEquals(listOf("checked", "other", "cleanup", "next"), events)
        }
    }

    @Test
    fun `cancelled saved action releases its claim without running on a replacement`() = runBlocking {
        val key = installed.currentPackageName
        var called = false
        withSavedAppMutation(key) {
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                withSavedAppMutation("archive.app", key) { called = true }
            }
            queued.cancelAndJoin()
        }
        withSavedAppMutation(key, "archive.app") { assertFalse(called) }
    }

    @Test
    fun `delete expires when the selected row disappears or another build takes its key`() = runBlocking {
        val selected = installed.copy(installType = InstallType.SAVED)
        for (row in listOf(installed, selected.copy(useMount = true), selected.copy(createdAt = 0L), null)) {
            assertFalse(selected.isCurrentForDelete({ key ->
                assertEquals(selected.currentPackageName, key)
                row
            }) { null })
        }
        assertFalse(installed.isCurrentForDelete({ installed.copy(useMount = false) }) { null })
    }

    @Test
    fun `delete accepts sorting and only a confirmed version code backfill`() = runBlocking {
        val reordered = saved.copy(sortOrder = 9)
        val enriched = reordered.copy(versionCode = 42L)
        assertTrue(saved.isCurrentForDelete({ reordered }) { null })
        assertFalse(saved.isCurrentForDelete({ enriched }) { null })
        assertFalse(saved.isCurrentForDelete({ enriched }) { 43L })
        var code: Long? = null
        assertTrue(saved.isCurrentForDelete({ key ->
            assertEquals(saved.currentPackageName, key)
            code = 42L
            enriched
        }) { code })
        assertFalse(enriched.isCurrentForDelete({ enriched.copy(versionCode = 43L) }) { 43L })
    }

    @Test
    fun `failed Repatch transfer leaves the saved source accessible`() = runBlocking {
        val dir = createTempDirectory().toFile()
        try {
            val input = dir.resolve("input.apk").apply { writeText("original") }
            val source = saved.copy(repatchSourcePath = input.path)
            for (type in listOf(InstallType.MOUNT, InstallType.DEFAULT)) {
                for (targetPath in listOf(null, dir.resolve("missing.apk").path)) {
                    val target = installed.copy(installType = type, repatchSourcePath = targetPath)
                    val entries = listOf(source, target)
                    assertEquals(entries, visibleAppEntries(entries, true, false) { _, _ -> true })
                    assertEquals("original", input.readText())
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `history hidden during replacement returns when the new variant commits`() = runBlocking {
        val before = mutableListOf(installed, saved)
        assertEquals(listOf(installed), visibleAppEntries(before, true, false) { _, _ -> true })
        assertEquals(listOf(installed, saved), before)
        val replacement = installed.copy(useMount = false)
        val after = listOf(replacement, saved)
        assertEquals(after, visibleAppEntries(after, true, false) { history, active ->
            history.useMount == active.useMount
        })
    }

    @Test
    fun `the list collapses only confirmed duplicates and respects saved app settings`() = runBlocking {
        val other = saved.copy(currentPackageName = "other.app__bundle_b")
        val entries = listOf(other, saved, installed)
        assertEquals(listOf(other, installed), visibleAppEntries(entries, true, false) { source, target ->
            assertEquals(saved, source)
            assertEquals(installed, target)
            true
        })
        assertEquals(entries, visibleAppEntries(entries, true, false) { _, _ -> false })
        assertEquals(entries, visibleAppEntries(entries, true, true) { _, _ -> error("protected") })
        assertEquals(listOf(installed), visibleAppEntries(entries, false, true) { _, _ -> error("disabled") })
    }
}
