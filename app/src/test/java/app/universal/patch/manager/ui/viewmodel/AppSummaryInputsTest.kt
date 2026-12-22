package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.repository.repairSavedBundle
import app.universal.patch.manager.domain.repository.resolveSavedSelection
import app.universal.patch.manager.ui.screen.ObservedBuild
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppSummaryInputsTest {
    private val first = InstalledApp("first", "first", "1", InstallType.SAVED, 0, versionCode = 100L)
    private val second = first.copy(currentPackageName = "second")

    private fun emptySelections(clear: (String) -> Unit) =
        AppSummaryInputs(clear).apply { updateSelections(emptyMap()) }

    @Test
    fun overlappingSourceRepairRefreshesOnlyTheRetainedCard() = checkRepair(inFlight = false)

    @Test
    fun overlappingSourceRepairRejectsTheOldRead() = checkRepair(inFlight = true)

    private fun checkRepair(inFlight: Boolean) = runBlocking {
        val dir = Files.createTempDirectory("summary-repair").toFile()
        try {
            fun source(uid: Int) = JsonPatchBundle("Source$uid", uid, null, null, null, null, null,
                dir, "https://example.test/$uid", false, true, null, true)
            val target = source(9)
            val sources = listOf(source(7), target)
            val payload = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(
                9, listOf("X"), emptyMap(), sourceEndpoint = target.endpoint, version = "1"
            )))
            val app = first.copy(selectionPayload = payload)
            val stored = mapOf(7 to setOf("X"), 9 to setOf("X"))
            val cards = mutableMapOf<String, List<InstalledAppsViewModel.AppBundleSummary>>()
            val inputs = AppSummaryInputs { cards.remove(it) }
            inputs.update("second", ObservedBuild(second, 100L), null)
            inputs.update("first", ObservedBuild(app, 100L), null)
            val resume = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val done = CompletableDeferred<Unit>()
            val published = mutableListOf<Pair<String, Int>>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                inputs.collect(listOf(app, second), load = { row, _, applied ->
                    val result = installedAppBundleSummaries(row, applied, sources, emptyMap(), "Missing")
                    if (row == app && !started.isCompleted) {
                        assertEquals(2, result.size)
                        started.complete(Unit)
                        if (inFlight) resume.await()
                    }
                    result
                }) { key, result ->
                    cards[key] = result
                    published.add(key to result.size)
                    if (key == "first" && result.size == 1) done.complete(Unit)
                }
            }
            assertTrue(published.isEmpty())
            inputs.updateSelections(mapOf("first" to stored))
            withTimeout(5000) { started.await() }
            if (!inFlight) assertEquals(2, cards.getValue("first").size)
            val (resolved, selection) = payload.resolveSavedSelection(stored, sources, emptyMap())
            val (repaired, updated) = requireNotNull(resolved.repairSavedBundle(
                selection, 7, target, sources, emptyMap(), null, allowIncompatible = true
            ))
            assertEquals(payload, repaired)
            assertEquals(mapOf(9 to setOf("X")), updated)
            inputs.updateSelections(mapOf("first" to updated))
            assertFalse("first" in cards)
            resume.complete(Unit)
            withTimeout(5000) { done.await() }
            collector.cancelAndJoin()
            val expected = if (inFlight) listOf("second" to 0) else listOf("second" to 0, "first" to 2)
            assertEquals(expected + ("first" to 1), published)
            assertEquals(9, cards.getValue("first").single().sourceUid)
            assertEquals(installedAppBundleSummaries(app, updated, sources, emptyMap(), "Missing"), cards["first"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun roomCorrectionBeforeLookupPublicationShowsRecoveredCard() = checkCorrection(roomFirst = true)

    @Test
    fun roomCorrectionAfterLookupPublicationKeepsRecoveredCard() = checkCorrection(roomFirst = false)

    private fun checkCorrection(roomFirst: Boolean) = runBlocking {
        val cards = mutableMapOf<String, List<InstalledAppsViewModel.AppBundleSummary>>()
        val inputs = emptySelections { cards.remove(it) }
        val corrected = first.copy(versionCode = 200L)
        fun collect(row: InstalledApp) = launch(start = CoroutineStart.UNDISPATCHED) {
            inputs.collect(listOf(row, second), load = { app, label, _ ->
                val patch = app.versionCode == 200L && label == "Real"
                listOf(InstalledAppsViewModel.AppBundleSummary("Bundle", "1", hasUpdate = true, hasAppPatchUpdate = patch))
            }) { key, card ->
                cards[key] = card
            }
        }
        val resume = CompletableDeferred<Unit>()
        var collector = collect(if (roomFirst) corrected else first)
        val scan = launch(start = CoroutineStart.UNDISPATCHED) {
            inputs.update("first", ObservedBuild(first, 200L), "Real")
            resume.await()
            inputs.update("second", ObservedBuild(second, 300L), null)
        }
        yield()
        if (!roomFirst) {
            assertTrue(cards.getValue("first").single().hasAppPatchUpdate)
            collector.cancelAndJoin()
            collector = collect(corrected)
        }
        assertTrue(scan.isActive)
        val rows = cards["first"].orEmpty()
        assertEquals(1, rows.count { it.hasAppPatchUpdate }, "corrected row while second lookup is suspended")
        assertEquals(0, rows.count { it.hasUpdate && !it.hasAppPatchUpdate })
        assertEquals(1, cards.size)
        inputs.retain(mapOf("first" to corrected, "second" to second))
        assertTrue(cards.getValue("first").single().hasAppPatchUpdate)
        resume.complete(Unit)
        scan.join()
        yield()
        assertEquals(2, cards.size)
        collector.cancelAndJoin()
        val replacements = listOf(
            corrected.copy(createdAt = corrected.createdAt + 1),
            corrected.copy(versionCode = 300L),
            corrected.copy(version = "2"),
            first, // Once confirmed, even a change back to the original code needs another lookup.
        )
        for (other in replacements) {
            collect(corrected).cancelAndJoin()
            assertTrue("first" in cards)
            collect(other).cancelAndJoin()
            assertFalse("first" in cards)
        }
    }

    @Test
    fun suspendedSecondLookupDoesNotBlockFirstCardOrRepeatItsReads() = runBlocking {
        val cards = mutableMapOf<String, Pair<Long?, String?>>()
        val inputs = emptySelections { cards.remove(it) }
        val published = Channel<String>(Channel.UNLIMITED)
        val reads = mutableListOf<String>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            inputs.collect(listOf(first, second), load = { app, label, _ ->
                reads.add(app.currentPackageName)
                app.versionCode to label
            }) { key, result ->
                cards[key] = result
                published.trySend(key)
            }
        }
        val resume = CompletableDeferred<Unit>()
        val scan = launch(start = CoroutineStart.UNDISPATCHED) {
            inputs.update("first", ObservedBuild(first, 200L), "Real")
            resume.await()
            inputs.update("second", ObservedBuild(second, null), null)
        }
        withTimeout(5000) {
            assertEquals("first", published.receive())
            assertTrue(scan.isActive)
            assertEquals(200L to "Real", cards.getValue("first"))
            assertFalse("second" in cards)
            resume.complete(Unit)
            assertEquals("second", published.receive())
            inputs.update("second", ObservedBuild(second, null), null)
            inputs.update("first", ObservedBuild(first, 300L), null)
            assertFalse("first" in cards)
            assertEquals("first", published.receive())
            assertEquals(300L to null, cards.getValue("first"))
            assertEquals(listOf("first", "second", "first"), reads)
        }
        collector.cancelAndJoin()
    }

    @Test
    fun refreshDuringSummaryReadDiscardsOldBuildAndLabel() = runBlocking {
        val inputs = emptySelections {}
        val resume = CompletableDeferred<Unit>()
        val published = mutableListOf<Pair<Long?, String?>>()
        val done = CompletableDeferred<Unit>()
        inputs.update("first", ObservedBuild(first, 200L), "Old")
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            inputs.collect(listOf(first), load = { app, label, _ ->
                resume.await()
                app.versionCode to label
            }) { _, result ->
                published.add(result)
                done.complete(Unit)
            }
        }
        inputs.update("first", ObservedBuild(first, 300L), null)
        resume.complete(Unit)
        withTimeout(5000) { done.await() }
        collector.cancelAndJoin()
        assertEquals(300L to null, published.single())
    }

    @Test
    fun reorderKeepsLoadedCardThroughRetainAndPackageRefresh() = runBlocking {
        val moved = first.copy(sortOrder = 1)
        val cards = mutableMapOf<String, Long?>()
        val inputs = emptySelections { cards.remove(it) }
        val reads = mutableListOf<String>()
        val done = CompletableDeferred<Unit>()
        inputs.update("first", ObservedBuild(first, 200L), "Real")
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            inputs.collect(listOf(first, second), load = { app, _, _ ->
                reads.add(app.currentPackageName)
                app.versionCode
            }) { key, code ->
                cards[key] = code
                if (key == "second") done.complete(Unit)
            }
        }
        inputs.retain(listOf(second, moved).associateBy(InstalledApp::currentPackageName))
        assertEquals(200L, cards["first"], "retaining the reordered rows cleared the card")
        inputs.update("first", ObservedBuild(moved, 200L), "Real")
        assertEquals(200L, cards["first"], "refreshing the moved row cleared the card")
        inputs.update("second", ObservedBuild(second, 300L), null)
        withTimeout(5000) { done.await() }
        assertEquals(listOf("first", "second"), reads)
        collector.cancelAndJoin()
    }

    @Test
    fun reorderDuringLookupUsesRecoveredCodeButNotForAnotherInstall() {
        val moved = first.copy(sortOrder = 3)
        val observed = ObservedBuild(first, 200L)
        assertEquals(moved.copy(versionCode = 200L), moved.summaryApp(observed))
        for (other in listOf(
            moved.copy(createdAt = moved.createdAt + 1), moved.copy(versionCode = 101L),
            moved.copy(version = "2"), moved.copy(originalPackageName = "other"),
            moved.copy(repatchSourcePath = "other.apk"), moved.copy(useMount = true), second
        )) assertFalse(observed.matches(other))
    }

    @Test
    fun reorderAndReinstallDuringReadCannotPublishOldCard() = runBlocking {
        val inputs = emptySelections {}
        val resume = CompletableDeferred<Unit>()
        val published = mutableListOf<Long?>()
        val done = CompletableDeferred<Unit>()
        inputs.update("first", ObservedBuild(first, 200L), null)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            inputs.collect(listOf(first, second), load = { app, _, _ ->
                resume.await()
                app.versionCode
            }) { key, code ->
                published.add(code)
                if (key == "second") done.complete(Unit)
            }
        }
        val replacement = first.copy(sortOrder = 1, createdAt = first.createdAt + 1)
        inputs.retain(mapOf("first" to replacement))
        inputs.update("first", ObservedBuild(replacement, 300L), null)
        inputs.update("second", ObservedBuild(second, 400L), null)
        resume.complete(Unit)
        withTimeout(5000) { done.await() }
        assertEquals(400L, published.single())
        collector.cancelAndJoin()
    }

    @Test
    fun sameKeyReinstallCannotReuseThePreviousCard() = runBlocking {
        val visible = mutableSetOf<String>()
        val inputs = emptySelections { visible.remove(it) }
        inputs.update("first", ObservedBuild(first, 200L), "Old")
        visible.add("first")
        val replacement = first.copy(createdAt = first.createdAt + 1)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            inputs.collect(listOf(replacement), load = { _, _, _ -> error("stale read") }) { _, _ ->
                error("stale publication")
            }
        }
        assertTrue(visible.isEmpty())
        collector.cancelAndJoin()
    }
}
