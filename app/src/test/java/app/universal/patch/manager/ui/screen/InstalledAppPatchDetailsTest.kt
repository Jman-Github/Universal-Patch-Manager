package app.universal.patch.manager.ui.screen

import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.repository.remapAndExtractSelection
import app.universal.patch.manager.domain.repository.resolveSavedSelection
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.ui.viewmodel.installedAppBundleSummaries
import app.universal.patch.manager.util.ExportNameFormatter
import app.universal.patch.manager.util.PatchBundleExportData
import app.universal.patch.manager.util.PatchSelection
import app.universal.patch.manager.util.PatchedAppExportData
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InstalledAppPatchDetailsTest {
    private val dir = Files.createTempDirectory("installed-patches").toFile()

    @AfterTest fun cleanup() {
        dir.deleteRecursively()
    }

    private fun patch(id: String, name: String = id, target: String? = null, former: List<String> = emptyList()) =
        PatchInfo.fromMorpheMetadata(mapOf(
            "name" to name, "selectionId" to id, "formerSelectionIds" to former,
            "compatiblePackages" to target?.let { listOf(mapOf("packageName" to it)) },
        ), morpheSelectionIds = true)

    private fun details(
        applied: PatchSelection,
        patches: Map<Int, List<PatchInfo>>,
        recorded: List<PatchProfilePayload.Bundle>? = null,
        resolveFirst: Boolean = false,
    ): InstalledAppPatchDetails {
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = recorded?.let { PatchProfilePayload(it) })
        val sources = patches.keys.map { uid -> JsonPatchBundle("Bundle $uid", uid, null, null, null, null, null,
            dir, "https://example.test/$uid", false, true, null, true) }
        val info = patches.mapValues { (uid, rows) ->
            PatchBundleInfo.Global("Bundle $uid", "2", uid, PatchBundleType.MORPHE, true, rows)
        }
        if (!resolveFirst) return installedAppPatchDetails(app, applied, sources, info, "Default", "Missing")
        val (payload, selection) = requireNotNull(app.selectionPayload).resolveSavedSelection(applied, sources, emptyMap())
        return installedAppPatchDetails(app.copy(selectionPayload = payload), selection, sources, info, "Default", "Missing")
    }

    private val ordinary = patch("Regular", target = "original.app")
    private val universal = patch("current-id", "Universal", former = listOf("former-id"))

    @Test fun savedMixedSelectionBlocksUniversalLegacyAndFormerKeysWithoutChangingStoredKeys() {
        val otherApp = patch("other-id", "Universal", "other.app", listOf("former-id"))
        for (key in listOf("Universal", "former-id", "current-id")) {
            val keys = setOf(key, "Regular")
            val recorded = PatchProfilePayload.Bundle(7, keys.toList(), emptyMap(), sourceEndpoint = "https://example.test/7")
            val result = details(mapOf(7 to keys), mapOf(7 to listOf(ordinary, universal, otherApp)), listOf(recorded))
            assertTrue(result.containsUniversalPatches, key)
            assertEquals(keys, result.selection.getValue(7))
            assertEquals(listOf("Regular", "current-id"), result.bundles.single().patchInfos.map { it.name })
            assertEquals(emptyList(), result.bundles.single().fallbackNames)
        }
    }

    @Test fun uidOnlySelectionsKeepTheSafeguardAndDoNotDuplicateAliases() {
        val info = mapOf(7 to listOf(ordinary, universal))
        val result = details(mapOf(7 to setOf("Universal", "current-id", "former-id")), info)
        assertTrue(result.containsUniversalPatches)
        assertEquals(listOf(universal), result.bundles.single().patchInfos)
        assertEquals(1, result.appliedPatchCount)
        assertEquals(setOf("Universal", "current-id", "former-id"), result.selection.getValue(7))
        assertTrue(details(mapOf(7 to setOf(" CURRENT-ID ")), info).containsUniversalPatches)
        assertFalse(details(mapOf(7 to setOf("Regular")), info).containsUniversalPatches)
    }

    @Test fun ambiguousAliasesAndDisplayLabelsNeverSelectTheWrongPatch() {
        val sibling = patch("sibling", "Universal", "original.app", listOf("former-id"))
        val info = mapOf(7 to listOf(ordinary, universal.copy(displayName = "Label"), sibling))
        val result = details(mapOf(7 to setOf("Regular", "Universal", "former-id", "Label")), info)
        assertFalse(result.containsUniversalPatches)
        assertEquals(listOf(ordinary), result.bundles.single().patchInfos)
        assertEquals(listOf("Label", "Universal", "former-id"), result.bundles.single().fallbackNames)
        assertEquals(4, result.appliedPatchCount)
    }

    @Test fun currentOrdinaryKeyBeatsAUniversalAliasAndCaseCollision() {
        val info = mapOf(7 to listOf(ordinary, patch("REGULAR", "Regular", former = listOf("Regular"))))
        val result = details(mapOf(7 to setOf("Regular")), info)
        assertFalse(result.containsUniversalPatches)
        assertEquals(listOf(ordinary), result.bundles.single().patchInfos)
    }

    @Test fun displacedSiblingDoesNotHideAStoredUniversalKeyOnTheLiveRow() {
        val live = PatchProfilePayload.Bundle(7, listOf("Regular"), emptyMap(), sourceEndpoint = "https://example.test/7")
        val gone = live.copy(patches = listOf("Gone"), sourceEndpoint = "https://example.test/gone")
        val applied = mapOf(7 to setOf("Regular", "former-id"))
        for (records in listOf(listOf(gone, live), listOf(live, gone))) {
            val result = details(applied, mapOf(7 to listOf(ordinary, universal)), records, resolveFirst = true)
            assertTrue(result.containsUniversalPatches)
            assertEquals(applied, result.selection)
            assertEquals(listOf(gone), result.displaced)
            assertEquals(listOf(7), result.changelogs.map { it.source.uid })
        }
    }

    @Test fun displacedHistoryNeverBorrowsTheLiveBundlesMetadataOrSafeguards() {
        val live = PatchProfilePayload.Bundle(7, listOf("Regular"), emptyMap(), sourceEndpoint = "https://example.test/7")
        val first = live.copy(displayName = "Removed", version = "1", sourceEndpoint = "https://example.test/gone",
            patches = listOf("former-id"), patchDisplayInfo = mapOf(
                "former-id" to PatchProfilePayload.PatchDisplayInfo("Historical label", "Historical description")))
        val second = live.copy(displayName = "Earlier", sourceEndpoint = "https://example.test/earlier",
            patches = listOf("Other"))
        val info = mapOf(7 to listOf(ordinary, universal))
        val stored = mapOf(7 to setOf("Regular", "former-id", "Other"))
        val result = details(stored, info, listOf(first, live, second), resolveFirst = true)
        assertEquals(mapOf(7 to setOf("Regular")), result.selection)
        assertFalse(result.containsUniversalPatches)
        assertEquals(listOf(7), result.changelogs.map { it.source.uid })
        assertEquals(1, result.bundles.size)
        assertEquals(3, result.appliedPatchCount)
        assertEquals(3, result.history.map { it.rowKey }.distinct().size)
        val historical = result.history.single { it.title == "Removed" }
        assertEquals("1", historical.version)
        assertEquals(listOf("former-id"), historical.fallbackNames)
        assertEquals(first.patchDisplayInfo, historical.fallbackDetails)
        assertTrue(historical.patchInfos.isEmpty())
        assertFalse(historical.bundleAvailable)
        assertFalse(historical.hasUpdate)

        val missing = details(stored, info, listOf(first, second), resolveFirst = true)
        assertTrue(missing.bundles.isEmpty())
        assertTrue(missing.selection.isEmpty())
        assertFalse(missing.containsUniversalPatches)
        assertTrue(missing.changelogs.isEmpty())
        assertEquals(2, missing.appliedPatchCount)
        assertEquals(listOf("Removed", "Earlier"), missing.history.map { it.title })
    }

    @Test fun endpointOnlyArchiveRowsNeverSupplyTitlesOrApkNames() {
        val row = PatchProfilePayload.Bundle(Int.MIN_VALUE, listOf("Regular"), emptyMap(),
            sourceEndpoint = "https://fixture.invalid/group/repo/-/raw/main/patches.json?signature=privateMarker")
        val (payload, _) = PatchProfilePayload(listOf(row)).remapAndExtractSelection(emptyList(), emptyMap())
        assertTrue(payload.bundles.single().sourceEndpoint == row.sourceEndpoint)
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = payload)
        for (sources in listOf(emptyList(), listOf(JsonPatchBundle("Reused", row.bundleUid, null, null, null,
            null, null, dir, "https://other.invalid/patches.json", false, true, null, true)))) {
            val single = installedAppPatchDetails(app, emptyMap(), sources, emptyMap(), "Default", "Unnamed")
            val bulk = installedAppBundleSummaries(app, emptyMap(), sources, emptyMap(), "Unnamed")
            val titles = listOf(single.history.single().title, bulk.single().title)
            val names = titles.map { title ->
                ExportNameFormatter.format("{patch bundle names}", PatchedAppExportData("App", "original.app", "1",
                    listOf(PatchBundleExportData(title, null))))
            }
            assertTrue((titles + names).none { "privateMarker" in it || "fixture" in it })
            assertTrue(titles.all { it == "Unnamed (#${row.bundleUid})" })
            assertTrue(names.all { "Unnamed" in it && it.endsWith(".apk") })
        }
    }

    @Test fun listAndExportSummariesMoveAppliedAndRecordedRowsTogether() {
        fun source(uid: Int, title: String) = JsonPatchBundle(title, uid, null, null, null, null, null,
            dir, "https://example.test/$uid", false, true, null, true)
        val sources = listOf(source(7, "Unrelated"), source(8, "Current"))
        val recorded = PatchProfilePayload.Bundle(7, listOf("Regular"), emptyMap(),
            sourceEndpoint = sources[1].endpoint, displayName = "Original", version = "1")
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(recorded)))
        val stored = mapOf(7 to setOf("Regular", "Extra"))
        val moved = installedAppBundleSummaries(app, stored, sources, emptyMap(), "Unnamed")
        assertEquals(listOf("Current" to "1"), moved.map { it.title to it.version })
        val removed = installedAppBundleSummaries(app, stored, sources.take(1), emptyMap(), "Unnamed")
        assertEquals(listOf("Original" to "1"), removed.map { it.title to it.version })
        assertFalse(removed.single().hasUpdate)
        val sibling = recorded.copy(bundleUid = 8, displayName = "Earlier", sourceEndpoint = "https://example.test/earlier")
        val mixed = app.copy(selectionPayload = PatchProfilePayload(listOf(recorded, sibling)))
        assertEquals(listOf("Current", "Earlier"),
            installedAppBundleSummaries(mixed, stored, sources, emptyMap(), "Unnamed").map { it.title })
    }

    @Test fun movedOrMissingSavedSourceNeverUsesRecycledUidMetadata() {
        val recorded = PatchProfilePayload.Bundle(7, listOf("Universal"), emptyMap(), sourceEndpoint = "https://example.test/8")
        val applied = mapOf(7 to setOf("Universal"))
        val specific = patch("specific", "Universal", "original.app")
        val valid = details(applied, mapOf(7 to listOf(universal), 8 to listOf(specific)), listOf(recorded))
        assertFalse(valid.containsUniversalPatches)
        assertEquals(listOf(specific), valid.bundles.single().patchInfos)
        assertEquals(listOf(8), valid.changelogs.map { it.source.uid })
        val moved = details(applied, mapOf(7 to listOf(specific), 8 to listOf(universal)), listOf(recorded))
        assertTrue(moved.containsUniversalPatches)
        assertEquals(setOf(8), moved.selection.keys)
        val gone = details(applied, mapOf(7 to listOf(universal)), listOf(recorded))
        assertFalse(gone.containsUniversalPatches)
        assertEquals(listOf(recorded), gone.displaced)
        assertTrue(gone.changelogs.isEmpty())
    }
}
