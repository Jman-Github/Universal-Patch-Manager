package app.universal.patch.manager.ui.screen

import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.options.Option.SerializedValue
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.batch.installedBatchConfiguration
import app.universal.patch.manager.domain.bundles.PatchBundleChangelogEntry
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.repository.remapAndExtractSelection
import app.universal.patch.manager.domain.repository.acceptsSavedRepair
import app.universal.patch.manager.domain.repository.displacedRepairs
import app.universal.patch.manager.domain.repository.resolveBatchSourceRows
import app.universal.patch.manager.domain.repository.repairSavedBundle
import app.universal.patch.manager.domain.repository.resolveSavedSelection
import app.universal.patch.manager.domain.repository.toConfiguration
import app.universal.patch.manager.domain.repository.toPayload
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchInstallerType
import app.universal.patch.manager.patcher.patch.needsMatchingMorpheBuild
import app.universal.patch.manager.patcher.worker.forOutputWithoutRevisionRecord
import app.universal.patch.manager.ui.viewmodel.forPickerAvailability
import app.universal.patch.manager.ui.viewmodel.visiblePickerBundles
import app.universal.patch.manager.ui.model.SelectedApp
import app.universal.patch.manager.ui.viewmodel.RepatchBuild
import app.universal.patch.manager.ui.viewmodel.resolveRepatchTarget
import app.universal.patch.manager.ui.viewmodel.initialPickerMount
import app.universal.patch.manager.ui.viewmodel.SelectionState
import app.universal.patch.manager.ui.viewmodel.selectionRecommendedVersion
import app.universal.patch.manager.ui.viewmodel.prunedForAvailability
import app.universal.patch.manager.ui.viewmodel.manualRepatchConfiguration
import app.universal.patch.manager.ui.viewmodel.recommendationSelections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.ui.component.bundle.ChangelogSelection
import app.universal.patch.manager.ui.component.bundle.appChangelogMarkdown
import app.universal.patch.manager.ui.component.bundle.changelogPatchNames
import app.universal.patch.manager.ui.component.bundle.relevantPatchReleases
import app.universal.patch.manager.ui.component.bundle.updateSubject
import app.universal.patch.manager.ui.viewmodel.installedAppBundleSummaries
import app.universal.patch.manager.ui.viewmodel.summaryApp
import app.universal.patch.manager.ui.viewmodel.withPatchUpdates
import app.universal.patch.manager.util.ExportNameFormatter
import app.universal.patch.manager.util.PatchBundleExportData
import app.universal.patch.manager.util.PatchSelection
import app.universal.patch.manager.util.PatchedAppExportData
import app.universal.patch.manager.util.resolvePackageLabel
import java.nio.file.Files
import kotlinx.serialization.json.Json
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

    @Test fun historyDistinguishesAppliedPatchFromPeerAndUnknownInListAndDetails() {
        val source = JsonPatchBundle("Bundle", 9, null, null, null, null, null, dir,
            "https://example.test/9", false, true, null, true)
        val saved = PatchProfilePayload.Bundle(7, listOf("former-id"), emptyMap(),
            sourceEndpoint = source.endpoint, version = "1.0")
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)))
        val sources = listOf(source)
        val stored = mapOf(7 to setOf("former-id"))
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "3.0", 9, PatchBundleType.MORPHE,
            true, listOf(universal, patch("Other", target = "com.reddit.frontpage"))))
        val details = installedAppPatchDetails(app, stored, sources, info, "Default", "Missing")
        val peer = PatchBundleChangelogEntry("3.0", "* **Reddit:** unrelated", hasReleaseBody = true)
        val relevant = PatchBundleChangelogEntry("2.0", "* **Shared - Universal:** fixed", hasReleaseBody = true)
        for ((history, expected) in listOf(emptyList<PatchBundleChangelogEntry>() to false,
            listOf(peer) to false, listOf(relevant.copy(version = "1.0")) to false,
            listOf(peer, relevant) to true)) {
            val rows = details.withPatchUpdates(app, info, "Original", emptyMap(), mapOf(9 to history))
            val summary = installedAppBundleSummaries(app, stored, sources, info, "Missing")
                .withPatchUpdates(rows).single()
            assertTrue(summary.hasUpdate && rows.single().hasUpdate)
            assertEquals(expected, rows.single().hasAppPatchUpdate)
            assertEquals(expected, summary.hasAppPatchUpdate)
        }
    }

    @Test fun recoveredBuild200ReplacesBuild100Evidence() = checkRecoveredBuild(100L, 200L)

    @Test fun recoveredBuild100ReplacesBuild200Evidence() = checkRecoveredBuild(200L, 100L)

    @Test fun coldAppsUsesBuild200BeforeOpeningDetails() = checkRecoveredBuild(100L, 200L, cold = true)

    @Test fun coldAppsUsesBuild100BeforeOpeningDetails() = checkRecoveredBuild(200L, 100L, cold = true)

    @Test fun appsWaitsForMatchingLookupAndDropsReplacedOrMissingBuilds() {
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.DEFAULT, 0)
        val first = app.withLocalBuild(null, build(app.currentPackageName, 100L)) { error(it) }
        val second = app.withLocalBuild(null, build(app.currentPackageName)) { error(it) }
        assertEquals(null, app.summaryApp(null))
        assertEquals(app.copy(versionCode = 100L), app.summaryApp(first))
        assertEquals(app.copy(versionCode = 200L), app.summaryApp(second))
        assertEquals(app, app.summaryApp(ObservedBuild(app, null)))
        val known = app.copy(versionCode = 100L)
        assertEquals(known, known.summaryApp(second))
        assertEquals(null, app.copy(createdAt = app.createdAt + 1).summaryApp(second))
        assertEquals(null, app.copy(version = "2").summaryApp(second))
        val saved = app.copy(installType = InstallType.SAVED)
        assertEquals(null, saved.summaryApp(second))
        assertEquals(saved, saved.summaryApp(ObservedBuild(saved, null)))
    }

    @Test fun coldAppsRejectsUnrelatedOrMissingPackageEvidence() {
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.DEFAULT, 0)
        for (type in InstallType.entries) {
            val row = app.copy(installType = type, repatchSourcePath = "input.apk")
            val known = row.copy(versionCode = 100L)
            val current = build(row.currentPackageName)
            assertEquals(100L, known.withLocalBuild(null, current) { error(it) }.versionCode)
            if (type != InstallType.SAVED) {
                assertEquals(100L, known.withLocalBuild(current, current) { error(it) }.versionCode)
            }
            val unrelated = row.withLocalBuild(build("other.app"), build(row.originalPackageName)) { build("other.app") }
            assertEquals(ObservedBuild(row, null), unrelated)
            assertEquals(ObservedBuild(row, null), row.withLocalBuild(null, null) { null })
            val wrongVersion = build(row.currentPackageName, version = "2")
            assertEquals(ObservedBuild(row, null), row.withLocalBuild(wrongVersion, wrongVersion) { wrongVersion })
            if (type == InstallType.SAVED || type == InstallType.MOUNT) {
                assertEquals(ObservedBuild(row, null), row.withLocalBuild(null, current) { null })
            }
        }
    }

    private fun build(pkg: String, code: Long = 200L, version: String = "1") =
        LocalBuild(pkg) { requested -> code.takeIf { requested == version } }

    @Test fun coldCustomBuild() = checkRecoveredBuild(100L, 200L, cold = true, type = InstallType.CUSTOM)

    @Test fun coldShizukuBuild() = checkRecoveredBuild(200L, 100L, cold = true, type = InstallType.SHIZUKU)

    @Test fun coldRetainedBuild() = checkRecoveredBuild(100L, 200L, cold = true, retained = true)

    @Test fun coldSavedCorrectsStaleBuild() = checkRecoveredBuild(
        100L, 200L, cold = true, type = InstallType.SAVED, recorded = 100L,
    )

    @Test fun coldSavedDelimiterBuild() = checkRecoveredBuild(
        100L, 200L, cold = true, type = InstallType.SAVED, recorded = 100L,
        output = "com.example.player__bundle_beta",
    )

    @Test fun identifierIsOnlyADisplayLabel() = checkLabel("com.example.app", false)

    @Test fun identifierClassIsOnlyADisplayLabel() = checkLabel("org.example.appApplication", false)

    @Test fun literalLabelMatchingThePackageSuffixCounts() = checkLabel(" app ", true)

    @Test fun identifierInArchiveStillAllowsRealDeviceEvidence() {
        val pkg = "com.example.app"
        val archive = resolvePackageLabel(pkg, pkg)
        val device = resolvePackageLabel("Player", pkg)
        val label = installedAppLabel(archive, device, pkg)
        assertEquals("app", label.display)
        assertEquals("Player", label.evidence)
        assertEquals(device, installedAppLabel(device, archive, pkg))
        assertEquals(null, installedAppLabel(null, null, pkg).evidence)
    }

    private fun checkLabel(raw: String, expected: Boolean) {
        val pkg = "com.example.app"
        val resolved = resolvePackageLabel(raw, pkg)
        val archive = installedAppLabel(resolved, null, pkg)
        assertEquals("app", archive.display)
        assertEquals(archive, installedAppLabel(null, resolved, pkg))
        val label = archive.evidence
        val source = JsonPatchBundle("Bundle", 9, null, null, null, null, null, dir,
            "https://example.test/9", false, true, null, true)
        val saved = PatchProfilePayload.Bundle(9, listOf("Former"), emptyMap(),
            sourceEndpoint = source.endpoint, version = "1.0")
        val app = InstalledApp(pkg, pkg, "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)))
        val stored = mapOf(9 to setOf("Former"))
        val sources = listOf(source)
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "3.0", 9, PatchBundleType.MORPHE,
            true, emptyList()))
        val details = installedAppPatchDetails(app, stored, sources, info, "Default", "Missing")
        val note = "- Fix app startup"
        val history = listOf(PatchBundleChangelogEntry("3.0", note, hasReleaseBody = true))
        val rows = details.withPatchUpdates(app, info, label, emptyMap(), mapOf(9 to history))
        val summaries = installedAppBundleSummaries(app, stored, sources, info, "Missing").withPatchUpdates(rows)
        assertTrue(rows.single().hasUpdate && summaries.single().hasUpdate)
        assertEquals(expected, rows.single().hasAppPatchUpdate, "provenance $raw")
        assertEquals(if (expected) 1 else 0, summaries.count { it.hasAppPatchUpdate })
        val subject = details.changelogs.single().updateSubject(
            pkg, pkg, app.version, app.versionCode, label, emptyMap(), info, details.bundles
        )
        assertEquals(if (expected) note else "", note.appChangelogMarkdown(subject))
    }

    @Test fun savedLabelsRejectUnrelatedArchiveAndDeviceFallback() {
        val app = InstalledApp("renamed.app__bundle_123456789abc", "com.google.android.youtube",
            "1", InstallType.SAVED, 0)
        assertFalse(app.acceptsLabelFrom("com.reddit.frontpage"))
        assertFalse(app.acceptsLabelFrom("com.reddit.frontpage", allowOriginal = true))
        assertFalse(app.acceptsLabelFrom(null))
        assertFalse(app.acceptsLabelFrom(app.originalPackageName))
        assertTrue(app.acceptsLabelFrom(app.originalPackageName, allowOriginal = true))
    }

    @Test fun savedLabelsAcceptRenamedOutputWithEmbeddedDelimiterAndNonce() {
        val output = "com.example.player__bundle_beta"
        val app = InstalledApp("${output}__bundle_123456789abc__abcdef12", "com.google.android.youtube",
            "1", InstallType.SAVED, 0)
        assertTrue(app.acceptsLabelFrom(output))
        assertTrue(app.acceptsLabelFrom(output, allowOriginal = true))
        assertFalse(app.acceptsLabelFrom("com.example.player", allowOriginal = true))
    }

    @Test fun savedNoncePreservesDelimiter() {
        val pkg = "com.example.player__bundle_beta"
        val key = "${pkg}__bundle_123456789abc__abcdef12"
        val row = InstalledApp(key, "original.app", "1", InstallType.SAVED, 0, versionCode = 100L)
        assertEquals(200L, row.withLocalBuild(build(pkg), null) { error(it) }.versionCode)
        assertEquals(100L, row.withLocalBuild(build("com.example.player"), null) { error(it) }.versionCode)
    }

    @Test fun savedRejectsTruncatedPackage() {
        val pkg = "com.example.player__bundle_beta"
        val row = InstalledApp(pkg, "original.app", "1", InstallType.SAVED, 0, versionCode = 100L)
        for (key in listOf(pkg, "${pkg}__bundle_123456789abc", "${pkg}__bundle_123456789abc__bad")) {
            val saved = row.copy(currentPackageName = key)
            val prefix = build("com.example.player")
            assertEquals(100L, saved.withLocalBuild(prefix, null) { error(it) }.versionCode, key)
        }
        assertEquals(200L, row.withLocalBuild(build(pkg), null) { error(it) }.versionCode)
    }

    @Test fun archiveReconcilesStaleBuild() {
        val row = InstalledApp("renamed.app__bundle_123456789abc", "original.app", "1", InstallType.SAVED, 0,
            versionCode = 100L, repatchSourcePath = "input.apk")
        val archive = build("renamed.app")
        val device = build("renamed.app", 300L)
        for (missing in listOf(null, build("original.app"), build("renamed.app", version = "2"))) {
            val observed = row.withLocalBuild(missing, device) { error(it) }
            assertEquals(ObservedBuild(row, 100L), observed)
            assertEquals(row, row.summaryApp(observed))
            assertEquals(row, row.withRecoveredVersion(observed))
        }
        val result = row.withLocalBuild(archive, device) { error(it) }
        assertEquals(200L, result.versionCode)
        assertEquals(null, row.summaryApp(null))
        val corrected = row.copy(versionCode = 200L)
        assertEquals(corrected, row.summaryApp(result))
        assertEquals(corrected, row.withRecoveredVersion(result))
        for (changed in listOf(row.copy(versionCode = 300L), row.copy(createdAt = row.createdAt + 1),
            row.copy(repatchSourcePath = "new.apk"))) {
            assertEquals(null, changed.summaryApp(result))
            assertEquals(changed, changed.withRecoveredVersion(result))
        }
    }

    @Test fun coldArchiveBuild() = checkRecoveredBuild(100L, 200L, cold = true, type = InstallType.SAVED)

    @Test fun coldWaitsAcrossInstallTypes() {
        for (type in InstallType.entries) {
            val row = InstalledApp("renamed.app", "original.app", "1", type, 0)
            assertEquals(null, row.summaryApp(null), type.name)
            assertEquals(row, row.summaryApp(ObservedBuild(row, null)))
            val observed = ObservedBuild(row, 200L)
            assertEquals(null, row.copy(createdAt = row.createdAt + 1).summaryApp(observed))
            assertEquals(null, row.copy(repatchSourcePath = "new.apk").summaryApp(observed))
        }
    }

    @Test fun coldSourcePriority() {
        for (type in InstallType.entries) {
            val row = InstalledApp("renamed.app", "original.app", "1", type, 0, repatchSourcePath = "input.apk")
            val archive = build(row.currentPackageName)
            val device = build(row.currentPackageName, 100L)
            assertEquals(200L, row.withLocalBuild(archive, device) { error(it) }.versionCode, type.name)
            val stock = type == InstallType.MOUNT || type == InstallType.SAVED
            val result = row.withLocalBuild(null, device) { path ->
                check(stock && path == "input.apk")
                build(row.originalPackageName)
            }
            assertEquals(if (stock) 200L else 100L, result.versionCode, type.name)
            assertEquals(200L, row.withLocalBuild(null, null) { build(row.currentPackageName) }.versionCode)
        }
    }

    private fun variant(code: Long) = PatchInfo.fromMorpheMetadata(mapOf(
        "name" to "Build $code", "selectionId" to "current-id",
        "compatiblePackages" to listOf(mapOf(
            "packageName" to "original.app", "versions" to listOf("1"),
            "versionCodes" to mapOf("1" to listOf(code)),
        )),
    ), morpheSelectionIds = true)

    @Test fun unsupportedBuild100FirstDoesNotSupplyUpdateEvidence() = checkUnsupportedBuild(100L, 300L)

    @Test fun unsupportedBuild300FirstDoesNotSupplyUpdateEvidence() = checkUnsupportedBuild(300L, 100L)

    private fun checkUnsupportedBuild(first: Long, second: Long) {
        val source = remote(null)
        val saved = PatchProfilePayload.Bundle(9, listOf("current-id"), emptyMap(),
            sourceEndpoint = source.endpoint, version = "1.0",
            patchDisplayInfo = mapOf("current-id" to PatchProfilePayload.PatchDisplayInfo("Archived title")))
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)), versionCode = 200L)
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "2.0", 9, PatchBundleType.MORPHE,
            true, listOf(variant(first), variant(second))))
        val details = installedAppPatchDetails(app, stored, listOf(source), info, "Default", "Missing")
        val summaries = installedAppBundleSummaries(app, stored, listOf(source), info, "Default")
        val page = details.changelogs.single()
        val subject = page.updateSubject(app.originalPackageName, app.currentPackageName, app.version,
            app.versionCode, "Original", emptyMap(), info, details.bundles)
        val wrong = "* **Shared - Build $first:** fixed"
        val keep = "* **Shared - current-id:** fixed\n* **Shared - Archived title:** fixed"
        val note = PatchBundleChangelogEntry("2.0", wrong, hasReleaseBody = true)
        val rows = details.withPatchUpdates(app, info, "Original", emptyMap(), mapOf(9 to listOf(note)))
        assertTrue(rows.single().hasUpdate)
        assertEquals("Build $first", details.bundles.single().patchInfos.single().displayName)
        val recorded = page.changelogPatchNames(app.originalPackageName, info, emptyList(), app.version, app.versionCode)
        val applied = page.copy(recordedLabels = emptyMap()).changelogPatchNames(
            app.originalPackageName, info, details.bundles, app.version, app.versionCode
        )
        assertEquals(listOf(false, 0, setOf("current-id", "Archived title"), setOf("current-id")),
            listOf(rows.single().hasAppPatchUpdate, summaries.withPatchUpdates(rows).count { it.hasAppPatchUpdate },
                recorded, applied), "Unsupported build $first")
        assertEquals(keep, "$keep\n$wrong\n* **Shared - Build $second:** unrelated".appChangelogMarkdown(subject))
        val stale = page.copy(recordedLabels = mapOf("current-id" to setOf("Build $second")))
        assertEquals(setOf("current-id"), stale.changelogPatchNames(
            app.originalPackageName, info, details.bundles, app.version, app.versionCode
        ))
    }

    private fun renamedVariant(code: Long) = variant(code).copy(name = "new-id", formerMorpheIds = listOf("old-id"))

    @Test fun unsupportedFormerIdRejectsLiveTitle() = checkAliasEvidence("Build 100", "Build 100")

    @Test fun unsupportedFormerIdRejectsBorrowedKey() = checkAliasEvidence(
        "Archived title", "new-id", extra = setOf("Archived title")
    )

    @Test fun unsupportedFormerIdRejectsSiblingTitle() = checkAliasEvidence(
        "Build 300", "Build 300", patches = listOf(renamedVariant(100), renamedVariant(300))
    )

    @Test fun unsupportedFormerIdDoesNotSelectCompatibleSiblingByCurrentKey() = checkAliasEvidence(
        "Build 100", "new-id", patches = listOf(renamedVariant(100), variant(200).copy(name = "new-id"))
    )

    @Test fun unsupportedFormerIdKeepsSeparatelyRecordedCurrentKey() = checkAliasEvidence(
        "Archived title", "new-id", extra = setOf("Archived title", "new-id"), keys = listOf("old-id", "new-id")
    )

    @Test fun compatibleFormerIdKeepsCurrentKeyAndTitle() = checkAliasEvidence(
        "Build 100", "Build 200", patches = listOf(renamedVariant(200)), extra = setOf("new-id", "Build 200")
    )

    @Test fun compatibleCanonicalKeyWinsOverUnsupportedFormerId() = checkAliasEvidence(
        "Build 100", "Build 100", patches = listOf(renamedVariant(100), variant(200).copy(name = "old-id")),
        extra = setOf("Build 200")
    )

    @Test fun appliedFormerIdRejectsBorrowedKey() = checkAliasEvidence(
        "Build 100", "new-id", keys = listOf("Regular"), appliedOnly = "old-id"
    )

    @Test fun appliedFormerIdKeepsSelectionKey() = checkAliasEvidence(
        "Build 100", "old-id", keys = listOf("Regular"), appliedOnly = "old-id"
    )

    @Test fun recordedFormerIdKeepsAppliedCurrentKey() = checkAliasEvidence(
        "Build 100", "new-id", appliedOnly = "new-id"
    )

    @Test fun incompleteRowCannotStandInForARecordedFormerId() {
        val source = remote(null)
        val saved = PatchProfilePayload.Bundle(9, listOf("old-id"), emptyMap(),
            sourceEndpoint = source.endpoint, version = "1.0")
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)), versionCode = 200L)
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "2.0", 9, PatchBundleType.MORPHE,
            true, listOf(renamedVariant(100))))
        val page = installedAppPatchDetails(app, emptyMap(), listOf(source), info, "Default", "Missing")
            .changelogs.single()
        val other = installedAppPatchDetails(app.copy(selectionPayload = null), mapOf(9 to setOf("new-id")),
            listOf(source), info, "Default", "Missing")
        assertEquals(setOf("old-id"), page.changelogPatchNames(app.originalPackageName, info, other.bundles,
            app.version, app.versionCode), "Alias incomplete")
    }

    @Test fun compatibleAppliedFormerIdUsesCurrentKeyAndTitle() = checkAliasEvidence(
        "Build 100", "Build 200", patches = listOf(renamedVariant(200)), keys = listOf("Regular"),
        appliedOnly = "old-id", extra = setOf("new-id", "Build 200")
    )

    @Test fun compatibleAppliedFormerIdMatchesSkippedSharedScope() =
        checkSkippedFormerId("* **Shared - old-id:** fixed")

    @Test fun compatibleAppliedFormerIdMatchesSkippedInlineKey() =
        checkSkippedFormerId("* updated `old-id`")

    @Test fun displacedRepairKeepsGenuineOptionsAndRevisionSeparateFromMarkers() {
        val target = remote(null)
        val old = "https://example.test/old"
        val options = mapOf("Regular" to mapOf("color" to SerializedValue.fromValue("saved")))
        val genuine = PatchProfilePayload.Bundle(9, listOf("Regular"), options, sourceEndpoint = old,
            sourceName = "Old", version = "1", archiveSha256 = "hash", releaseTag = "v1")
        val marker = PatchProfilePayload.Bundle(9, listOf("Extra"), emptyMap(), sourceEndpoint = "$old/",
            sourceName = "Renamed", repatchOnly = true)
        val payload = PatchProfilePayload(listOf(genuine, marker))
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "2", 9, PatchBundleType.MORPHE,
            true, listOf(ordinary, patch("Extra"))))
        val repair = payload.bundles.displacedRepairs().single()
        val (fixed, selection) = requireNotNull(payload.repairSavedBundle(
            emptyMap(), 9, target, listOf(target), info, repair, "original.app"
        ))
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(fixed))
        assertEquals(mapOf(9 to setOf("Regular", "Extra")), selection)
        val recorded = loaded.bundles.single { !it.repatchOnly }
        assertEquals(genuine.copy(sourceEndpoint = target.endpoint, displayName = target.displayTitle,
            sourceName = target.name, revisionFromOtherSource = true), recorded)
        assertEquals(marker.copy(sourceEndpoint = target.endpoint, displayName = target.displayTitle,
            sourceName = target.name), loaded.bundles.single { it.repatchOnly })
        assertEquals(null, loaded.repairSavedBundle(selection, 9, target, listOf(target), info, repair, "original.app"))
    }

    @Test fun brokenRememberedReferenceWarnsBeforeDownloadedFallback() = runBlocking {
        val bad = dir.resolve("broken.apk").apply { writeText("UPM_SHARED_APK_V1\ninvalid") }
        val entry = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            versionCode = 101L, repatchSourcePath = bad.path)
        val cached = SelectedApp.Local("original.app", "3", dir.resolve("download.apk"), false)
        val target = resolveRepatchTarget(entry, { null }, { RepatchBuild("original.app", "3", 300L) }) {
            assertEquals(SelectedApp.Search("original.app", null), it)
            cached
        }
        assertFalse(target.remembered)
        assertEquals(cached.copy(versionCode = 300L), target.app)
    }

    @Test fun vacantUidRejectsCaseMismatch() = vacantRepair()
    @Test fun vacantUidRechecksCurrentRows() = vacantRepair(changed = true)
    @Test fun vacantUidFormerIdReopensWithOptions() = vacantRepair(alias = true)

    private fun vacantRepair(alias: Boolean = false, changed: Boolean = false) {
        val target = remote(null)
        val sources = listOf(target)
        val options = mapOf("OldID" to mapOf("color" to SerializedValue.fromValue("green")))
        val payload = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(7, listOf("OldID"), options,
            sourceEndpoint = "https://example.test/old")))
        val extra = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to "oldid", "selectionId" to "oldid", "formerSelectionIds" to if (alias) listOf("OldID") else emptyList(),
            "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")),
        ), morpheSelectionIds = true)
        val info = PatchBundleInfo.Global("Target", null, 9, PatchBundleType.MORPHE, true, listOf(ordinary, extra))
        val (current, selection) = payload.resolveSavedSelection(emptyMap(), sources, emptyMap())
        assertEquals(mapOf(7 to setOf("OldID")), selection)
        val rows = if (changed) mapOf(7 to setOf("Regular")) else selection
        val result = current.repairSavedBundle(rows, 7, target, sources, mapOf(9 to info), null, "original.app")
        if (!alias) {
            assertEquals(null, result)
            assertTrue(current.repairSavedBundle(rows, 7, target, sources, mapOf(9 to info), null,
                "original.app", allowIncompatible = true) != null)
            return
        }
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(requireNotNull(result).first))
        val reopened = loaded.toConfiguration(mapOf(9 to info.forPackage("original.app", "1")), sources.associateBy { it.uid })
        assertEquals(mapOf(9 to setOf("oldid")), reopened.selection)
        assertEquals("green", reopened.options[9]?.get("oldid")?.get("color"))
    }

    @Test fun missingPayloadSourceDoesNotSelectDefaults() = checkNoDefaults(99)
    @Test fun explicitlyEmptySourceDoesNotSelectDefaults() = checkNoDefaults(9)

    private fun checkNoDefaults(uid: Int) = runBlocking {
        val payload = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(uid, emptyList(), emptyMap())))
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = payload)
        val history = mapOf(9 to setOf("Regular"))
        val info = mapOf(9 to repairTarget(true))
        val sources = listOf(remote(null))
        val request = payload.manualRepatchConfiguration("original.app", history,
            info.mapValues { it.value.forPackage("original.app", "2") }, sources.associateBy { it.uid }, false, false) {
            error("Unexpected Room fallback")
        }
        assertEquals(if (uid == 9) mapOf(9 to emptySet<String>()) else emptyMap(), request.selectionForLaunch)
        val checks = mutableListOf<PatchSelection>()
        val block = repatchBlock(app, history, sources, info, false, false,
            target = resolveRepatchTarget(app, { "2" }, { error("No local input") }, { null }).app,
            rules = PickerInstallRules(false, false, false),
            mixedTypes = { checks.add(it); false }, mixedVersions = { checks.add(it); false })
        assertEquals(null, block)
        assertEquals(listOf(emptyMap(), emptyMap()), checks)
    }

    @Test fun localRepatchUsesActualVersion() = runBlocking {
        val source = dir.resolve("base.apk").apply { writeText("local") }
        val row = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, repatchSourcePath = source.path)
        for (remembered in listOf(true, false)) {
            val input = if (remembered) row else row.copy(repatchSourcePath = null)
            val target = resolveRepatchTarget(input, { "1" }, { RepatchBuild("original.app", "2", 200L) }) {
                SelectedApp.Local(it.packageName, "1", source, false)
            }
            assertEquals(SelectedApp.Local("original.app", "2", source, false, !remembered, 200L), target.app)
        }
    }

    @Test fun invalidBuildFallsBackWithoutSwallowingCancellation() = runBlocking {
        val source = dir.resolve("base.apk").apply { writeText("local") }
        val row = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, repatchSourcePath = source.path)
        val target = resolveRepatchTarget(row, { "2" }, { file ->
            if (file == source) error("invalid archive")
            RepatchBuild("wrong.app", "2", 200L)
        }) { SelectedApp.Local(it.packageName, "2", dir.resolve("cached.apk"), false) }
        assertEquals(SelectedApp.Search("original.app", "2"), target.app)
        assertFalse(target.remembered)
        val cancelled = kotlinx.coroutines.CancellationException("stop")
        val failure = runCatching {
            resolveRepatchTarget(row, { "2" }, { throw cancelled }) { null }
        }.exceptionOrNull()
        assertTrue(failure === cancelled)
    }

    @Test fun cachedBuildExcludesMorphe() = checkLocalTarget(false, 200L)
    @Test fun cachedBuildIncludesMorphe() = checkLocalTarget(false, 100L)
    @Test fun rememberedBuildExcludesMorphe() = checkLocalTarget(true, 200L)
    @Test fun rememberedBuildIncludesMorphe() = checkLocalTarget(true, 100L)

    private fun checkLocalTarget(remembered: Boolean, code: Long) = runBlocking {
        val source = dir.resolve("base.apk").apply { writeText("local") }
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            versionCode = if (code == 100L) 200L else 100L,
            repatchSourcePath = source.path.takeIf { remembered }, selectionPayload = PatchProfilePayload(emptyList()))
        val target = resolveRepatchTarget(app, { "1" }, readBuild = {
            assertEquals(source, it)
            RepatchBuild("original.app", "1", code)
        }) {
            check(!remembered)
            SelectedApp.Local(it.packageName, "1", source, false)
        }
        assertEquals(remembered, target.remembered)
        val old = JsonPatchBundle("Old", 7, null, null, null, null, null,
            dir, "https://example.test/7", false, true, null, true)
        val morphe = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to "Other", "selectionId" to "Other", "use" to true,
            "compatiblePackages" to listOf(mapOf("packageName" to "original.app", "versions" to listOf("1"),
                "versionCodes" to mapOf("1" to listOf(100L)))),
        ), morpheSelectionIds = true)
        val info = mapOf(
            7 to PatchBundleInfo.Global("Old", null, 7, PatchBundleType.MORPHE, true, listOf(morphe)),
            9 to PatchBundleInfo.Global("Live", null, 9, PatchBundleType.REVANCED, true, listOf(ordinary)),
        )
        val picker = SelectionState.Default.patches(info.values.map { it.forPackage("original.app", "1", code) },
            false, PatchInstallerType.STANDARD, false, false).filterValues { it.isNotEmpty() }
        assertEquals(if (code == 100L) setOf(7, 9) else setOf(9), picker.keys)
        var checked: PatchSelection? = null
        val block = repatchBlock(app, mapOf(9 to setOf("Regular")), listOf(old, remote(null)), info, false, false,
            mixedTypes = { checked = it; it.size > 1 }, mixedVersions = { false },
            rules = PickerInstallRules(false, false, false), target = target.app)
        assertEquals(if (code == 100L) RepatchBlock.MIXED else null, block)
        assertEquals(picker, checked)
    }

    @Test fun repatchWaitsForSavedDefaults() = checkRepatchOrder()
    @Test fun repatchDefaultsBeforeRecommendations() = checkRepatchOrder(early = true)
    @Test fun repatchWaitsForGenuineSavedChoice() = checkRepatchOrder(genuine = true)
    @Test fun repatchLegacyRetainsAppliedChoice() = checkRepatchOrder(legacy = true)
    @Test fun repatchCancelledLookupPublishesNothing() = checkRepatchOrder(cancelled = true)

    private fun checkRepatchOrder(
        early: Boolean = false, genuine: Boolean = false, legacy: Boolean = false, cancelled: Boolean = false,
    ) = runBlocking {
        val pkg = "original.app"
        fun patch(name: String, vararg versions: String) = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to name, "selectionId" to name, "use" to true,
            "compatiblePackages" to listOf(mapOf("packageName" to pkg, "versions" to versions.toList())),
        ), morpheSelectionIds = true)
        val info = mapOf(
            21 to PatchBundleInfo.Global("Older", null, 21, PatchBundleType.REVANCED, true,
                listOf(patch("Both", "1", "2"), patch("One", "1"))),
            22 to PatchBundleInfo.Global("Newer", null, 22, PatchBundleType.REVANCED, true, listOf(patch("New", "2"))),
        )
        val applied = mapOf(21 to setOf("Both"), 22 to setOf("New"))
        val source = JsonPatchBundle("Older", 21, null, null, null, null, null,
            dir, "https://example.test/21", false, true, null, true)
        val saved = when {
            legacy -> null
            genuine -> PatchProfilePayload(listOf(PatchProfilePayload.Bundle(21, listOf("One"), emptyMap(), sourceEndpoint = source.endpoint)))
            else -> PatchProfilePayload(emptyList())
        }
        val app = InstalledApp("renamed.app", pkg, "1", InstallType.SAVED, 0, selectionPayload = saved)
        var checked: PatchSelection? = null
        assertEquals(null, repatchBlock(app, applied, listOf(source), info, false, false,
            mixedTypes = { false }, mixedVersions = { checked = it; it.keys.size > 1 },
            rules = PickerInstallRules(false, false, false), target = SelectedApp.Search(pkg, "1")))
        val expected = when {
            genuine -> setOf("One")
            legacy -> setOf("Both")
            else -> setOf("Both", "One")
        }
        assertEquals(mapOf(21 to expected), checked)
        fun bundles(version: String) = info.values.map { it.forPackage(pkg, version, null) }.visiblePickerBundles(false)
        val rows = MutableStateFlow(bundles("1"))
        val state = MutableStateFlow(SelectionState.Customized(applied).forPickerAvailability(
            rows.value, false, PatchInstallerType.STANDARD, false, false,
        ))
        val release = CompletableDeferred<Unit>()
        val lookup = launch(Dispatchers.Unconfined) {
            release.await()
            if (saved != null) {
                val config = saved.manualRepatchConfiguration(pkg, applied, rows.value.associateBy { it.uid },
                    mapOf(21 to source), false, false) { error("Unexpected Room options") }
                state.value = config.selectionForLaunch?.let { SelectionState.Customized(it, fromRecord = true) }
                    ?: SelectionState.Default
            }
        }
        if (early) release.complete(Unit)
        val emissions = mutableListOf<Pair<String, PatchSelection>>()
        val collector = launch(Dispatchers.Unconfined) {
            recommendationSelections(rows, state.map { Triple(it, false, emptyMap()) }, flowOf(false), false, { false }) {
                lookup
            }.collect { selection ->
                val version = selectionRecommendedVersion(rows.value, selection, pkg) ?: "1"
                emissions += version to selection.filterValues { it.isNotEmpty() }
                if (version == "2" && rows.value.first().compatible.size > 1) rows.value = bundles(version)
            }
        }
        try {
            if (cancelled) lookup.cancel() else release.complete(Unit)
            withTimeout(5_000) { lookup.join() }
            if (cancelled) assertTrue(emissions.isEmpty(), emissions.toString())
            else assertEquals(listOf((if (legacy) "2" else "1") to requireNotNull(checked)), emissions.distinct())
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test fun searchRechecksMixedVersionsAfterRemovedSelection() = checkSearchRecommendation()
    @Test fun localKeepsItsVersionAfterRemovedSelection() = checkSearchRecommendation(local = true)
    @Test fun searchKeepsSurvivingCustomSelection() = checkSearchRecommendation(custom = true)

    private fun checkSearchRecommendation(local: Boolean = false, custom: Boolean = false) = runBlocking {
        val pkg = "original.app"
        fun versioned(name: String, use: Boolean, vararg versions: String) = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to name, "selectionId" to name, "use" to use,
            "compatiblePackages" to listOf(mapOf("packageName" to pkg, "versions" to versions.toList())),
        ), morpheSelectionIds = true)
        val info = mapOf(
            21 to PatchBundleInfo.Global("Older", null, 21, PatchBundleType.REVANCED, true, listOf(
                versioned("Both", true, "1", "2"), versioned("Extra", false, "1"), versioned("More", false, "1"),
            )),
            22 to PatchBundleInfo.Global("Newer", null, 22, PatchBundleType.REVANCED, true,
                listOf(versioned("New", true, "2"))),
        )
        val history = mapOf(21 to setOf(if (custom) "Both" else "Removed"))
        val app = InstalledApp("renamed.app", pkg, "1", InstallType.SAVED, 0)
        val target = if (local) SelectedApp.Local(pkg, "1", dir.resolve("local.apk"), false, versionCode = 100L)
            else resolveRepatchTarget(app, { "1" }, { error("No file") }, { null }).app
        fun bundles(version: String?) = info.values.map { it.forPackage(pkg, version, null) }.visiblePickerBundles(false)
        val initial = bundles(target.version)
        val state = SelectionState.Customized(history).forPickerAvailability(
            initial, false, PatchInstallerType.STANDARD, false, false,
        )
        assertEquals(!custom, state == SelectionState.Default)
        fun selected(rows: List<PatchBundleInfo.Scoped>) = state.patches(
            rows, false, PatchInstallerType.STANDARD, false, false,
        ).filterValues { it.isNotEmpty() }
        val first = selected(initial)
        assertEquals(mapOf(21 to setOf("Both")), first)
        val recommendation = selectionRecommendedVersion(initial, first, pkg)
        assertEquals("2", recommendation)
        val final = if (target is SelectedApp.Search) bundles(recommendation) else initial
        val picker = selected(final)
        val mixed = !local && !custom
        assertEquals(if (mixed) first + (22 to setOf("New")) else first, picker)
        assertEquals(recommendation, selectionRecommendedVersion(final, picker, pkg))
        var checked: PatchSelection? = null
        val block = repatchBlock(app, history, emptyList(), info, false, false,
            mixedTypes = { false }, mixedVersions = { checked = it; it.keys == setOf(21, 22) },
            rules = PickerInstallRules(false, false, false), target = target)
        assertEquals(picker, checked)
        assertEquals(if (mixed) RepatchBlock.VERSIONS else null, block)
    }


    @Test fun emptyPayloadUsesPickerDefaults() = checkLaunchTarget(emptyPayload = true)
    @Test fun suggestedSingleEngine() = checkLaunchTarget(supported = "1")
    @Test fun suggestedMixedEngines() = checkLaunchTarget(supported = "2")

    private fun checkLaunchTarget(emptyPayload: Boolean = false, supported: String = "2") = runBlocking {
        val old = JsonPatchBundle("Old", 7, null, null, null, null, null,
            dir, "https://example.test/7", false, true, null, true)
        val sources = listOf(old, remote(null))
        val payload = if (emptyPayload) PatchProfilePayload(emptyList()) else null
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            versionCode = 101L, selectionPayload = payload)
        val second = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to "Other", "selectionId" to "Other", "use" to true,
            "compatiblePackages" to listOf(mapOf("packageName" to "original.app", "versions" to listOf(supported))),
        ), morpheSelectionIds = true)
        val info = mapOf(
            7 to PatchBundleInfo.Global("Old", null, 7, PatchBundleType.MORPHE, true, listOf(second)),
            9 to PatchBundleInfo.Global("Live", null, 9, PatchBundleType.REVANCED, true, listOf(ordinary)),
        )
        val history = if (emptyPayload) mapOf(9 to setOf("Regular")) else mapOf(7 to setOf("Other"), 9 to setOf("Regular"))
        val suggested = "2"
        val scoped = info.mapValues { it.value.forPackage("original.app", suggested, null) }
        val state = if (payload == null) SelectionState.Customized(history) else {
            val request = payload.manualRepatchConfiguration("original.app", history, scoped,
                sources.associateBy { it.uid }, false, false) { error("Unexpected Room fallback") }
            assertEquals(null, request.selectionForLaunch)
            SelectionState.Default
        }
        val picker = state.patches(scoped.values.toList(), false, PatchInstallerType.STANDARD, false, false)
            .filterValues { it.isNotEmpty() }
        assertEquals(if (supported == suggested) setOf(7, 9) else setOf(9), picker.keys)
        val target = resolveRepatchTarget(app, { suggested }, { error("No local input") }, { null })
        assertFalse(target.remembered)
        assertEquals(SelectedApp.Search("original.app", suggested), target.app)
        var checked: PatchSelection? = null
        val block = repatchBlock(app, history, sources, info, false, false,
            target = target.app,
            rules = PickerInstallRules(false, false, false),
            mixedTypes = { checked = it; it.size > 1 }, mixedVersions = { false })
        assertEquals(picker, checked)
        assertEquals(if (picker.size > 1) RepatchBlock.MIXED else null, block)
    }

    @Test fun caseMismatchHidden() = checkRepairIds(visibleOnly = true)
    @Test fun caseMismatchRefused() = checkRepairIds()
    @Test fun ambiguousAliasHidden() = checkRepairIds(aliases = 2, visibleOnly = true)
    @Test fun ambiguousAliasRefused() = checkRepairIds(aliases = 2)
    @Test fun formerIdReopensWithOptions() = checkRepairIds(aliases = 1)
    @Test fun exactIdReopensWithOptions() = checkRepairIds(exact = true)

    private fun checkRepairIds(aliases: Int = 0, visibleOnly: Boolean = false, exact: Boolean = false) {
        val target = remote(null)
        val sources = listOf(target)
        val old = "https://example.test/old"
        val colors = mapOf("Extra" to mapOf("color" to SerializedValue.fromValue("green")))
        val payload = PatchProfilePayload(listOf(
            PatchProfilePayload.Bundle(9, listOf("Regular"), emptyMap(), sourceEndpoint = old),
            PatchProfilePayload.Bundle(9, listOf("Extra"), colors, sourceEndpoint = "$old/"),
        ))
        val action = payload.bundles.displacedRepairs().single()
        val id = if (exact) "Extra" else "extra"
        val extra = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to id, "selectionId" to id, "formerSelectionIds" to if (aliases > 0) listOf("Extra") else emptyList(),
            "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")),
        ), morpheSelectionIds = true)
        val patches = buildList {
            add(ordinary)
            add(extra)
            if (aliases == 2) add(patch("Other", former = listOf("Extra")))
        }
        val info = PatchBundleInfo.Global("Target", null, 9, PatchBundleType.MORPHE, true, patches)
        val accepted = exact || aliases == 1
        if (visibleOnly) return assertEquals(accepted, info.acceptsSavedRepair(action.requiredKeys, "original.app"))
        val result = payload.repairSavedBundle(emptyMap(), 9, target, sources, mapOf(9 to info), action, "original.app")
        if (!accepted) return assertEquals(null, result)
        assertTrue(info.acceptsSavedRepair(action.requiredKeys, "original.app"))
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(requireNotNull(result).first))
        val reopened = loaded.toConfiguration(mapOf(9 to info.forPackage("original.app", "1")), sources.associateBy { it.uid })
        assertEquals(mapOf(9 to setOf("Regular", id)), reopened.selection)
        assertEquals("green", reopened.options[9]?.get(id)?.get("color"))
    }

    @Test fun recycledAndVacantOriginShareOneRepair() = repairRemoteFragments(recycled = true)
    @Test fun twoVacantIdsShareOneRepair() = repairRemoteFragments(recycled = false)
    @Test fun recycledFragmentCannotMoveAlone() = repairRemoteFragments(recycled = true, partial = true)
    @Test fun vacantFragmentCannotMoveAlone() = repairRemoteFragments(recycled = false, partial = true)
    @Test fun changedVacantFragmentInvalidatesRepair() = repairRemoteFragments(recycled = true, stale = true)
    @Test fun differentVacantOriginsStayIndependent() = repairRemoteFragments(recycled = false, separate = true)

    private fun repairRemoteFragments(
        recycled: Boolean, partial: Boolean = false, stale: Boolean = false, separate: Boolean = false,
    ) {
        val target = remote(null)
        val live = JsonPatchBundle("Live", 7, null, null, null, null, null,
            dir, "https://example.test/live", false, true, null, true)
        val sources = if (recycled) listOf(live, target) else listOf(target)
        val origin = "https://example.test/old"
        val first = PatchProfilePayload.Bundle(7, listOf("Regular"), emptyMap(), sourceEndpoint = origin,
            version = "1", releaseTag = "v1")
        val second = PatchProfilePayload.Bundle(8, listOf("Extra"),
            mapOf("Extra" to mapOf("color" to SerializedValue.fromValue("green"))),
            sourceEndpoint = if (separate) "$origin/other" else "$origin/", version = "2", releaseTag = "v2")
        val independent = first.copy(sourceEndpoint = live.endpoint, patches = listOf("Independent"))
        val payload = PatchProfilePayload(listOf(first, second) + if (recycled) listOf(independent) else emptyList())
        val stored = if (recycled) mapOf(7 to setOf("Independent")) else emptyMap()
        val extra = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to "Extra", "selectionId" to "Extra",
            "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")),
        ), morpheSelectionIds = true)
        val targetInfo = PatchBundleInfo.Global("Target", null, 9, PatchBundleType.MORPHE, true,
            if (partial) listOf(ordinary) else listOf(ordinary, extra))
        val info = mapOf(9 to targetInfo, 7 to PatchBundleInfo.Global("Live", null, 7,
            PatchBundleType.MORPHE, true, listOf(patch("Independent"))))
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = payload)
        val page = installedAppPatchDetails(app, stored, sources, info, "Default", "Missing")
        val action = page.displacedRepairs.singleOrNull()
        if (separate) {
            assertTrue(page.displacedRepairs.isEmpty())
            assertEquals(setOf(7, 8), page.missingBundles.map { it.uid }.toSet())
        } else {
            assertTrue(page.missingBundles.isEmpty())
            assertEquals(1, page.displacedRepairs.size)
            assertEquals(setOf("Regular", "Extra"), action?.requiredKeys.orEmpty())
            assertEquals(!partial, targetInfo.acceptsSavedRepair(requireNotNull(action).requiredKeys, "original.app"))
            // Neither a stale ordinary dialog nor a developer override may split the origin.
            assertEquals(null, payload.repairSavedBundle(page.selection, 8, target, sources, info, null, "original.app"))
            assertEquals(null, payload.repairSavedBundle(page.selection, 8, target, sources, info, null,
                "original.app", allowIncompatible = true))
        }
        val current = if (stale) payload.copy(bundles = payload.bundles.map {
            if (it == second) it.copy(version = "3") else it
        }) else payload
        val result = current.repairSavedBundle(page.selection, 7, target, sources, info, action, "original.app")
        if (partial || stale) return assertEquals(null, result)
        val (fixed, selection) = requireNotNull(result)
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(fixed))
        if (separate) {
            assertEquals(mapOf(9 to setOf("Regular"), 8 to setOf("Extra")), selection)
            assertEquals(second, loaded.bundles.single { it.bundleUid == 8 })
            return
        }
        val keys = setOf("Regular", "Extra")
        assertEquals(stored + (9 to keys), selection)
        if (recycled) assertEquals(independent, loaded.bundles.single { it.bundleUid == 7 })
        val rows = loaded.bundles.filter { it.bundleUid == 9 }
        assertEquals(listOf("1" to "v1", "2" to "v2"), rows.map { it.version to it.releaseTag })
        assertTrue(rows.all { it.revisionFromOtherSource && it.sourceEndpoint == target.endpoint })
        val (record, applied) = loaded.resolveBatchSourceRows(selection, sources, emptyMap())
        val batch = requireNotNull(loaded.installedBatchConfiguration(record, applied, sources.associateBy { it.uid },
            "original.app", info.mapValues { it.value.forPackage("original.app", "1") }, stored + (9 to keys)))
        assertEquals(stored + (9 to keys), batch.selection)
        assertEquals("green", batch.options?.get(9)?.get("Extra")?.get("color"))
    }

    @Test fun oneDisplacedRepairPerOrigin() = checkDisplacedRepair(actionsOnly = true)
    @Test fun partialDisplacedRepairRejected() = checkDisplacedRepair(partial = true)
    @Test fun staleDisplacedRepairRejected() = checkDisplacedRepair(stale = true)
    @Test fun moveAllDisplacedFragments() = checkDisplacedRepair()

    private fun checkDisplacedRepair(
        actionsOnly: Boolean = false, partial: Boolean = false, stale: Boolean = false,
    ) {
        val first = remote(null)
        val stored = mapOf(7 to setOf("Extra"), 9 to setOf("Regular"))
        val saved = requireNotNull(null.repairSavedBundle(stored, 7, first, listOf(first), emptyMap(), null, allowIncompatible = true)).first
        val reopened = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(saved))
        val other = PatchProfilePayload.Bundle(9, listOf("Other"), emptyMap(), sourceEndpoint = "https://example.test/other")
        val payload = reopened.copy(bundles = reopened.bundles + other)
        fun live(id: Int) = JsonPatchBundle("Live", id, null, null, null, null, null,
            dir, "https://example.test/live/$id", false, true, null, true)
        val sources = listOf(live(9), live(8))
        val target = sources.last()
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = payload)
        val patches = if (partial) listOf(patch("Extra")) else listOf(ordinary, patch("Extra"))
        val info = mapOf(8 to PatchBundleInfo.Global("Live", "2", 8, PatchBundleType.MORPHE, true, patches))
        val page = installedAppPatchDetails(app, emptyMap(), sources, info, "Default", "Missing")
        val actions = page.displacedRepairs
        val action = actions.first { "Extra" in it.patches }
        if (actionsOnly) {
            assertEquals(2, actions.size)
            assertEquals(setOf("Extra", "Regular"), action.patches)
            assertEquals(setOf("Extra", "Regular"), action.requiredKeys)
            return
        }
        val current = if (!stale) payload else payload.copy(bundles = payload.bundles.map {
            if (it.appliedOnly) it.copy(version = "changed") else it
        })
        val result = current.repairSavedBundle(mapOf(9 to setOf("Independent")), 9, target, sources, info, action, "original.app")
        if (partial || stale) return assertEquals(null, result)
        val (moved, selection) = requireNotNull(result)
        assertEquals(mapOf(8 to setOf("Regular", "Extra"), 9 to setOf("Independent")), selection)
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(moved))
        assertEquals(listOf(other), loaded.bundles.filter { it.bundleUid == 9 })
        val rows = loaded.bundles.filter { it.bundleUid == 8 }
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.repatchOnly && !it.appliedOnly && it.sourceEndpoint == target.endpoint })
        val after = installedAppPatchDetails(app.copy(selectionPayload = loaded), mapOf(8 to selection.getValue(8)),
            sources, info, "Default", "Missing")
        assertTrue(after.changelogs.isEmpty())
        assertTrue(after.bundles.single().appliedByKey.isEmpty())
    }

    @Test fun repeatedRepairKeepsIndependentKey() = checkSecondRepair()
    @Test fun repeatedRepairKeepsOnlyOverlappingKey() = checkSecondRepair(onlyOverlap = true)
    @Test fun displacedMarkerKeepsIndependentKey() = checkSecondRepair(displace = true)
    @Test fun repeatedRepairKeepsLegacyKeyBesideRecordedKeys() = checkSecondRepair(recorded = true)
    @Test fun repeatedRepairDoesNotCreditAnotherMarker() = checkSecondRepair(marker = true)

    private fun checkSecondRepair(
        displace: Boolean = false, recorded: Boolean = false, marker: Boolean = false, onlyOverlap: Boolean = false,
    ) {
        val middle = remote(null)
        val target = JsonPatchBundle("Target", 8, null, null, null, null, null,
            dir, "https://example.test/8", false, true, null, true)
        val saved = when {
            recorded -> listOf(PatchProfilePayload.Bundle(8, listOf("Regular"), emptyMap(),
                sourceEndpoint = target.endpoint, version = "1.0"))
            marker -> listOf(PatchProfilePayload.Bundle(8, listOf("X"), emptyMap(),
                sourceEndpoint = target.endpoint, repatchOnly = true))
            else -> emptyList()
        }
        val moved = if (onlyOverlap) setOf("X") else setOf("X", "Moved")
        val stored = mapOf(7 to moved, 8 to setOf("X"))
        val sources = listOf(middle, target)
        val initial = PatchProfilePayload(saved).resolveSavedSelection(stored, sources, emptyMap())
        val (first, applied) = requireNotNull(initial.first.repairSavedBundle(
            initial.second, 7, middle, sources, emptyMap(), null, allowIncompatible = true
        ))
        val live = if (!displace) sources else listOf(target, JsonPatchBundle("Replacement", 9, null,
            null, null, null, null, dir, "https://example.test/reused", false, true, null, true))
        val reopened = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(first))
        val (payload, selection) = reopened.resolveSavedSelection(applied, live, emptyMap())
        val displaced = if (displace) payload.bundles.filter { it.bundleUid == 9 }.displacedRepairs().single() else null
        val info = mapOf(8 to PatchBundleInfo.Global("Target", "2", 8, PatchBundleType.MORPHE, true,
            listOf(ordinary, patch("X"), patch("Moved"))))
        val (second, updated) = requireNotNull(payload.repairSavedBundle(selection, 9, target, live, info, displaced, "original.app"))
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(second))
        val result = details(updated, mapOf(8 to listOf(ordinary, patch("X"), patch("Moved"))), loaded.bundles)
        val keys = if (recorded) setOf("X", "Regular") else setOf("X")
        assertEquals(mapOf(8 to keys + moved), result.selection)
        assertEquals(if (marker) emptySet() else keys, result.bundles.single().appliedByKey.keys)
        if (marker) return assertTrue(result.changelogs.isEmpty())
        val page = result.changelogs.single()
        assertEquals(if (recorded) "1.0" else null, page.appliedVersion)
        assertEquals(keys, page.changelogPatchNames("original.app", emptyMap(), result.bundles, "1", null))
    }

    @Test fun nullPayloadDoesNotCreditMovedKeys() = checkNullRepair(emptySet())
    @Test fun nullPayloadKeepsOnlyIndependentKeys() = checkNullRepair(setOf("Regular"))

    private fun checkNullRepair(existing: Set<String>) {
        val target = remote(null)
        val stored = buildMap {
            put(7, setOf("X"))
            if (existing.isNotEmpty()) put(9, existing)
        }
        val (payload, updated) = requireNotNull(null.repairSavedBundle(stored, 7, target, listOf(target), emptyMap(), null, allowIncompatible = true))
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(payload))
        val result = details(updated, mapOf(9 to listOf(ordinary, patch("X"))), loaded.bundles)
        assertEquals(mapOf(9 to existing + "X"), result.selection)
        assertEquals(existing, result.bundles.single().appliedByKey.keys)
        assertEquals(existing.isEmpty(), result.changelogs.isEmpty())
        assertEquals(null, result.changelogs.singleOrNull()?.appliedVersion)
        assertEquals(listOf("X"), loaded.bundles.single { it.repatchOnly }.patches)
    }

    @Test fun legacyUnavailableUsesMixedDefaults() = checkLegacyDefaults()
    @Test fun legacyRemovedGmsUsesMixedDefaults() = checkLegacyDefaults(gms = true)
    @Test fun legacyUnavailableUsesVersionGuard() = checkLegacyDefaults(versions = true)
    @Test fun legacyAvailabilityOffKeepsChoice() = checkLegacyDefaults(availability = false)
    @Test fun savedUnavailableDoesNotUseDefaults() = checkLegacyDefaults(saved = true)
    @Test fun legacyDisabledBundleWaits() = checkLegacyDefaults(disabled = true)

    private fun checkLegacyDefaults(
        gms: Boolean = false, versions: Boolean = false, availability: Boolean = true,
        saved: Boolean = false, disabled: Boolean = false,
    ) = runBlocking {
        val old = JsonPatchBundle("Old", 7, null, null, null, null, null,
            dir, "https://example.test/7", false, true, null, true)
        val key = if (gms) "GmsCore support" else "Old"
        val choice = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to key, "selectionId" to key,
            "compatiblePackages" to listOf(mapOf("packageName" to "original.app")),
            "availability" to mapOf("STANDARD" to "UNAVAILABLE"),
        ), morpheSelectionIds = true)
        val payload = if (saved) PatchProfilePayload(listOf(
            PatchProfilePayload.Bundle(7, listOf(key), emptyMap(), sourceEndpoint = old.endpoint),
        )) else null
        val app = InstalledApp("original.app__bundle_123456789abc", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = payload)
        val history = mapOf(7 to setOf(key))
        val info = mapOf(
            7 to PatchBundleInfo.Global("Old", null, 7,
                if (versions) PatchBundleType.REVANCED else PatchBundleType.MORPHE, true, listOf(choice, ordinary)),
            9 to PatchBundleInfo.Global("Live", null, 9, PatchBundleType.REVANCED, true,
                listOf(patch("Live", target = "original.app"))),
        )
        val applied = if (disabled) history + (12 to setOf("Waiting")) else history
        val expected = when {
            saved || disabled -> emptyMap()
            !availability -> history
            else -> mapOf(7 to setOf("Regular"), 9 to setOf("Live"))
        }
        var checked: PatchSelection? = null
        val block = repatchBlock(app, applied, listOf(old, remote(null)), info, false, false,
            mixedTypes = { selection ->
                checked = selection
                selection.keys.map { info.getValue(it).bundleType }.distinct().size > 1
            }, mixedVersions = { versions && it.size > 1 },
            rules = PickerInstallRules(gms, availability, gms), target = SelectedApp.Search("original.app", "1"))
        assertEquals(expected, checked)
        assertEquals(when {
            expected.size < 2 -> null
            versions -> RepatchBlock.VERSIONS
            else -> RepatchBlock.MIXED
        }, block)
    }

    @Test fun preflightUnavailableStandard() = checkPickerRules()
    @Test fun preflightAvailabilityDisabled() = checkPickerRules(availability = false)
    @Test fun preflightMountAvailable() = checkPickerRules(mount = true)
    @Test fun preflightPrimaryMountDropsGms() = checkPickerRules(mount = true, gms = true, remove = true)
    @Test fun preflightMountKeepsGms() = checkPickerRules(mount = true, gms = true)
    @Test fun preflightRequiredReplacement() = checkPickerRules(required = true)
    @Test fun preflightMobileHidesTv() = checkPickerRules(split = true, factor = "MOBILE")
    @Test fun preflightTvKeepsTv() = checkPickerRules(split = true, factor = "TV")
    @Test fun preflightUnknownKeepsTv() = checkPickerRules(split = true)
    @Test fun preflightMissingSourceKeepsTv() = checkPickerRules(split = true, factor = "MOBILE", missing = true)

    @Test fun preflightBrokenReferenceKeepsTv() = checkPickerRules(split = true, factor = "MOBILE", broken = true)
    @Test fun preflightSharedMobileHidesTv() = checkPickerRules(split = true, factor = "MOBILE", shared = true)
    @Test fun preflightRememberedPayloadHidesTv() = checkPickerRules(split = true, factor = "MOBILE", saved = true)

    private fun checkPickerRules(
        mount: Boolean = false, availability: Boolean = true, gms: Boolean = false, remove: Boolean = false,
        required: Boolean = false, split: Boolean = false, factor: String? = null, missing: Boolean = false,
        broken: Boolean = false, shared: Boolean = false, saved: Boolean = false,
    ) = runBlocking {
        val reference = dir.resolve("remembered.apk")
        val source = if (shared) dir.resolve("app_shared-apks").apply { mkdirs() }.resolve("a".repeat(64) + ".apk")
            else reference
        if (!missing) source.writeText("fixture")
        if (shared || broken) reference.writeText("UPM_SHARED_APK_V1\n${source.canonicalPath}")
        val old = JsonPatchBundle("Old", 7, null, null, null, null, null,
            dir, "https://example.test/7", false, true, null, true)
        val live = remote(null)
        val sources = listOf(old, live)
        val payload = if (saved) PatchProfilePayload(listOf(
            PatchProfilePayload.Bundle(7, listOf("Old"), emptyMap(), sourceEndpoint = old.endpoint),
            PatchProfilePayload.Bundle(9, listOf("Live"), emptyMap(), sourceEndpoint = live.endpoint),
        )) else null
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            useMount = mount, repatchSourcePath = reference.path, selectionPayload = payload)
        fun variant(id: String, build: String?, state: String?) = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to id, "selectionId" to id,
            "compatiblePackages" to listOf(mapOf("packageName" to "original.app", "formFactor" to build)),
            "availability" to state?.let { mapOf("STANDARD" to it) },
        ), morpheSelectionIds = true)
        val key = if (gms) "GmsCore support" else "Old"
        val rows = buildList {
            add(variant(key, "TV".takeIf { split }, "UNAVAILABLE".takeUnless { split || gms }))
            if (split) add(variant("Phone", "MOBILE", null))
            if (required) add(variant("Mandatory", null, "REQUIRED"))
        }
        val info = mapOf(
            7 to PatchBundleInfo.Global("Old", null, 7, PatchBundleType.MORPHE, true, rows),
            9 to PatchBundleInfo.Global("Live", null, 9, PatchBundleType.REVANCED, true,
                listOf(patch("Live", target = "original.app"))),
        )
        val history = mapOf(7 to setOf(key), 9 to setOf("Live"))
        val scoped = info.values.map { it.forPackage("original.app", "1", null, factor.takeUnless { missing || broken }) }
        val restored = payload?.manualRepatchConfiguration("original.app", history, scoped.associateBy { it.uid },
            sources.associateBy { it.uid }, false, false) { error("Unexpected Room fallback") }
        val installer = if (mount) PatchInstallerType.MOUNT else PatchInstallerType.STANDARD
        val state = if (restored == null) SelectionState.Customized(history).forPickerAvailability(
            scoped, false, installer, availability, remove,
        ) else SelectionState.Customized(requireNotNull(restored.selectionForLaunch), fromRecord = true)
        val waiting = (state as? SelectionState.Customized)?.patchSelection?.needsMatchingMorpheBuild(scoped) == true
        assertEquals(split && !missing && !broken && factor == "MOBILE", waiting)
        val picker = if (waiting) emptyMap() else state.patches(scoped, false, installer, availability, remove)
            .filterValues { it.isNotEmpty() }
        val absent = waiting || remove || (!split && !required && !mount && availability)
        assertEquals(if (absent) null else setOf(if (required) "Mandatory" else key), picker[7])
        assertEquals(if (waiting) null else setOf("Live"), picker[9])
        val checks = mutableListOf<PatchSelection>()
        var probes = 0
        val block = repatchBlock(app, history, sources, info, false, false,
            mixedTypes = { checks.add(it); it.size > 1 }, mixedVersions = { checks.add(it); false },
            target = resolveRepatchTarget(app, { "1" }, { RepatchBuild("original.app", "1", 1L) }, { null }).app,
            rules = PickerInstallRules(mount, availability, remove),
            formFactor = { assertEquals(source, it); probes++; factor },
        )
        assertEquals(if (absent) null else RepatchBlock.MIXED, block)
        assertEquals(if (waiting) emptyList() else List(if (absent) 2 else 1) { picker }, checks)
        assertEquals(if (split && !missing && !broken) 1 else 0, probes)
        assertEquals(setOf(key), history[7])
    }

    @Test fun legacyHiddenBuild() = checkBuildGate(saved = false)
    @Test fun savedHiddenBuild() = checkBuildGate(saved = true)
    @Test fun legacyMatchingBuild() = checkBuildGate(saved = false, factor = "TV")
    @Test fun savedMatchingBuild() = checkBuildGate(saved = true, factor = "TV")
    @Test fun legacyAmbiguousBuild() = checkBuildGate(saved = false, ambiguous = true)
    @Test fun savedAmbiguousBuild() = checkBuildGate(saved = true, ambiguous = true)
    @Test fun legacyHiddenBeforeVersions() = checkBuildGate(saved = false, versions = true)
    @Test fun savedHiddenBeforeVersions() = checkBuildGate(saved = true, versions = true)
    @Test fun legacyUniversalBeforeBuild() = checkBuildGate(saved = false, universal = true)
    @Test fun savedUniversalBeforeBuild() = checkBuildGate(saved = true, universal = true)

    private fun checkBuildGate(
        saved: Boolean, factor: String = "MOBILE", ambiguous: Boolean = false,
        versions: Boolean = false, universal: Boolean = false,
    ) = runBlocking {
        val apk = dir.resolve("local.apk").apply { writeText("fixture") }
        val pkg = "original.app"
        fun variant(id: String, build: String) = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to id, "selectionId" to id,
            "compatiblePackages" to listOf(mapOf("packageName" to pkg, "formFactor" to build)),
        ), morpheSelectionIds = true)
        val morphe = listOf(variant("TV only", "TV"), variant("Phone", "MOBILE"),
            patch("Shared", target = pkg), patch("First", "Alias", pkg), patch("Second", "Alias", pkg))
        val info = buildMap {
            put(7, PatchBundleInfo.Global("Split", null, 7, PatchBundleType.MORPHE, true, morphe))
            put(9, PatchBundleInfo.Global("Live", null, 9, PatchBundleType.REVANCED, true,
                listOf(patch("Live", target = pkg.takeUnless { universal }))))
            if (versions) put(10, PatchBundleInfo.Global("Other", null, 10, PatchBundleType.REVANCED, true,
                listOf(patch("Other", target = pkg))))
        }
        val history = buildMap {
            put(7, buildSet {
                add(if (ambiguous) "Alias" else "TV only")
                if (!versions) add("Shared")
            })
            put(9, setOf("Live"))
            if (versions) put(10, setOf("Other"))
        }
        val sources = info.keys.associateWith { uid -> JsonPatchBundle("Bundle $uid", uid, null, null, null, null, null,
            dir, "https://example.test/$uid", false, true, null, true) }
        val payload = if (!saved) null else PatchProfilePayload(history.map { (uid, keys) ->
            PatchProfilePayload.Bundle(uid, keys.toList(), emptyMap(), sourceEndpoint = sources.getValue(uid).endpoint)
        })
        val app = InstalledApp(pkg, pkg, "1", InstallType.SAVED, 0, selectionPayload = payload)
        val scoped = info.mapValues { it.value.forPackage(pkg, "1", null, factor) }
        val visible = scoped.values.visiblePickerBundles(false)
        val state = if (payload == null) SelectionState.Customized(history).forPickerAvailability(
            visible, false, PatchInstallerType.STANDARD, false, false,
        ) else {
            val request = payload.manualRepatchConfiguration(pkg, history, scoped, sources, false, false) {
                error("Unexpected Room fallback")
            }
            SelectionState.Customized(requireNotNull(request.selectionForLaunch), fromRecord = true)
        }
        val waiting = (state as SelectionState.Customized).patchSelection.needsMatchingMorpheBuild(visible)
        assertEquals(factor == "MOBILE", waiting)
        val picker = if (waiting) emptyMap() else state.patches(visible, false, PatchInstallerType.STANDARD, false, false)
            .filterValues { it.isNotEmpty() }
        assertEquals(if (waiting) emptyMap() else history, picker)
        val checks = mutableListOf<PatchSelection>()
        val block = repatchBlock(app, history, sources.values.toList(), info, false, false,
            mixedTypes = { checks.add(it); 7 in it && 9 in it },
            mixedVersions = { checks.add(it); 9 in it && 10 in it },
            target = SelectedApp.Local(pkg, "1", apk, false), rules = PickerInstallRules(false, false, false),
            formFactor = { assertEquals(apk, it); factor },
        )
        assertEquals(when {
            universal -> RepatchBlock.UNIVERSAL
            waiting -> null
            else -> RepatchBlock.MIXED
        }, block)
        assertEquals(if (waiting) emptyList() else listOf(picker), checks)
    }

    @Test fun legacyRemovedKeySkipsRequired() = checkRemovedKey(required = true, legacy = true)
    @Test fun preflightRemovedKeyRestoresRequired() = checkRemovedKey(required = true)
    @Test fun preflightRemovedKeyWithoutReplacement() = checkRemovedKey(required = false)
    @Test fun preflightRemovedKeyAvailabilityOff() = checkRemovedKey(required = true, availability = false)
    @Test fun preflightAbsentBundleSkipsRequired() = checkRemovedKey(required = true, recorded = false)

    private fun checkRemovedKey(
        required: Boolean, availability: Boolean = true, recorded: Boolean = true, legacy: Boolean = false,
    ) = runBlocking {
        val old = JsonPatchBundle("Old", 7, null, null, null, null, null,
            dir, "https://example.test/7", false, true, null, true)
        val live = remote(null)
        val sources = listOf(old, live)
        val payload = PatchProfilePayload(buildList {
            if (recorded) add(PatchProfilePayload.Bundle(7, listOf("Gone"), emptyMap(), sourceEndpoint = old.endpoint))
            add(PatchProfilePayload.Bundle(9, listOf("Live"), emptyMap(), sourceEndpoint = live.endpoint))
        })
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = payload.takeUnless { legacy })
        val replacement = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to "New", "selectionId" to "New",
            "compatiblePackages" to listOf(mapOf("packageName" to "original.app")),
            "availability" to mapOf("STANDARD" to if (required) "REQUIRED" else "ENABLED"),
        ), morpheSelectionIds = true)
        val info = mapOf(
            7 to PatchBundleInfo.Global("Old", null, 7, PatchBundleType.MORPHE, true, listOf(replacement)),
            9 to PatchBundleInfo.Global("Live", null, 9, PatchBundleType.REVANCED, true,
                listOf(patch("Live", target = "original.app"))),
        )
        val applied = mapOf(7 to setOf("Gone"), 9 to setOf("Live"))
        val history = installedAppPatchDetails(app, applied, sources, info, "Default", "Missing")
        val scoped = info.mapValues { it.value.forPackage("original.app", "1") }
        val pickerState = if (legacy) {
            SelectionState.Customized(history.selection).prunedForAvailability(scoped.values.toList(), false)
        } else {
            val config = payload.manualRepatchConfiguration("original.app", history.selection, scoped,
                sources.associateBy { it.uid }, false, false) { error("Unexpected Room fallback") }
            val launch = requireNotNull(config.selectionForLaunch)
            assertEquals(if (recorded) emptySet<String>() else null, launch[7])
            SelectionState.Customized(launch, fromRecord = true)
        }
        val picker = pickerState
            .patches(scoped.values.toList(), false, PatchInstallerType.STANDARD, availability, false)
            .filterValues { it.isNotEmpty() }
        val mixed = !legacy && recorded && required && availability
        assertEquals(if (mixed) setOf("New") else null, picker[7])
        assertEquals(setOf("Live"), picker[9])
        val checks = mutableListOf<PatchSelection>()
        val block = repatchBlock(app, history.selection, sources, info, false, false,
            target = SelectedApp.Search(app.originalPackageName, app.version, app.versionCode),
            rules = PickerInstallRules(false, availability, false),
            mixedTypes = { checks.add(it); it.size > 1 }, mixedVersions = { checks.add(it); false })
        assertEquals(if (mixed) RepatchBlock.MIXED else null, block)
        assertEquals(List(if (mixed) 1 else 2) { picker }, checks)
        assertEquals(applied, history.selection)
    }

    @Test fun preflightInstallerUsesRememberedModeOnlyWithRoot() {
        assertFalse(initialPickerMount(true, hasRoot = false, choosePerInstall = false, primaryMount = true))
        assertFalse(initialPickerMount(false, hasRoot = true, choosePerInstall = false, primaryMount = true))
        assertTrue(initialPickerMount(true, hasRoot = true, choosePerInstall = true, primaryMount = false))
        assertTrue(initialPickerMount(null, hasRoot = true, choosePerInstall = false, primaryMount = true))
        assertFalse(initialPickerMount(null, hasRoot = true, choosePerInstall = true, primaryMount = true))
        assertFalse(initialPickerMount(null, hasRoot = true, choosePerInstall = false, primaryMount = false))
    }

    @Test fun removedAppliedOnlyEngine() = checkRemovedPatch()
    @Test fun removedRepatchOnlyEngine() = checkRemovedPatch(repatchOnly = true)
    @Test fun removedAppliedOnlyVersion() = checkRemovedPatch(revanced = true)
    @Test fun removedRepatchOnlyVersion() = checkRemovedPatch(repatchOnly = true, revanced = true)
    @Test fun removedAliasOtherBuild() = checkRemovedPatch(build = 300L)

    private fun checkRemovedPatch(
        repatchOnly: Boolean = false, revanced: Boolean = false, build: Long? = null,
    ) = runBlocking {
        val old = JsonPatchBundle("Old", 7, null, null, null, null, null,
            dir, "https://example.test/7", false, true, null, true)
        val target = remote(null)
        val sources = listOf(old, target)
        val payload = PatchProfilePayload(listOf(
            PatchProfilePayload.Bundle(7, listOf("old-id"), emptyMap(), sourceEndpoint = old.endpoint),
            PatchProfilePayload.Bundle(9, listOf("Live"), emptyMap(), sourceEndpoint = target.endpoint,
                appliedOnly = !repatchOnly, repatchOnly = repatchOnly),
        ))
        val oldType = if (build == null) PatchBundleType.REVANCED else PatchBundleType.MORPHE
        val type = if (revanced || build != null) PatchBundleType.REVANCED else PatchBundleType.MORPHE
        val info = mapOf(
            7 to PatchBundleInfo.Global("Old", null, 7, oldType, true,
                if (build == null) listOf(patch("Unrelated", target = "original.app")) else listOf(renamedVariant(build))),
            9 to PatchBundleInfo.Global("Bundle", null, 9, type, true, listOf(patch("Live", target = "original.app"))),
        )
        val scoped = info.mapValues { it.value.forPackage("original.app", "1", 200L) }
        val applied = mapOf(7 to setOf("old-id"), 9 to setOf("Live"))
        var loaded = payload
        repeat(2) {
            loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(loaded))
            val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
                versionCode = 200L, selectionPayload = loaded)
            val history = installedAppPatchDetails(app, applied, sources, info, "Default", "Missing")
            assertEquals(applied, history.selection)
            val config = loaded.manualRepatchConfiguration("original.app", history.selection, scoped,
                sources.associateBy { it.uid }, false, false) { PatchProfilePayload(emptyList()) }
            assertEquals(setOf("old-id"), config.selection[7])
            val chosen = SelectionState.Customized(requireNotNull(config.selectionForLaunch), fromRecord = true)
                .patches(scoped.values.toList(), false, PatchInstallerType.STANDARD, false, false)
                .filterValues { it.isNotEmpty() }
            assertEquals(mapOf(9 to setOf("Live")), chosen)
            val checks = mutableListOf<PatchSelection>()
            val block = repatchBlock(app, history.selection, sources, info, false, false,
                target = SelectedApp.Search(app.originalPackageName, app.version, app.versionCode),
                rules = PickerInstallRules(false, false, false),
                mixedTypes = { checks.add(it); !revanced && it.size > 1 },
                mixedVersions = { checks.add(it); revanced && it.size > 1 },
            )
            assertEquals(null, block)
            assertEquals(listOf(chosen, chosen), checks)
            assertEquals(applied, history.selection)
            assertEquals(payload, loaded)
        }
    }

    @Test fun preflightResolvesLiveAliasOnSelectedBuild() = runBlocking {
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, versionCode = 200L)
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", null, 9, PatchBundleType.MORPHE, true,
            listOf(renamedVariant(200L))))
        val history = mapOf(9 to setOf("old-id", "removed"))
        val checks = mutableListOf<PatchSelection>()
        val block = repatchBlock(app, history, listOf(remote(null)), info, false, false,
            target = SelectedApp.Search(app.originalPackageName, app.version, app.versionCode),
            rules = PickerInstallRules(false, false, false),
            mixedTypes = { checks.add(it); false }, mixedVersions = { checks.add(it); false })
        assertEquals(null, block)
        assertEquals(List(2) { mapOf(9 to setOf("new-id")) }, checks)
    }

    @Test fun preflightPartialAfterRemap() = checkPreflight()
    @Test fun preflightAppliedOnlyAfterRemap() = checkPreflight(marker = true)
    @Test fun preflightEnabledHistoryIsNotARequest() = checkPreflight(oldEnabled = true)
    @Test fun preflightEnabledAppliedOnlyIsNotARequest() = checkPreflight(marker = true, oldEnabled = true)
    @Test fun preflightHistoricalVersion() = checkPreflight(revanced = true)
    @Test fun preflightHistoricalUniversal() = checkPreflight(historicalUniversal = true)
    @Test fun preflightTrueMixed() = checkPreflight(both = true, expected = RepatchBlock.MIXED)
    @Test fun preflightTrueVersions() = checkPreflight(both = true, revanced = true, expected = RepatchBlock.VERSIONS)
    @Test fun preflightTrueUniversal() = checkPreflight(universalKey = true, expected = RepatchBlock.UNIVERSAL)

    private fun checkPreflight(
        marker: Boolean = false, both: Boolean = false, revanced: Boolean = false, oldEnabled: Boolean = both,
        historicalUniversal: Boolean = false, universalKey: Boolean = false, expected: RepatchBlock? = null,
    ) = runBlocking {
        val target = remote(null)
        val old = JsonPatchBundle("Old", 7, null, null, null, null, null,
            dir, "https://example.test/7", false, oldEnabled, null, true)
        val sources = listOf(old, target)
        val key = if (universalKey) "former-id" else "Recorded"
        val saved = PatchProfilePayload.Bundle(3, listOf(key), mapOf(
            key to mapOf("color" to SerializedValue.fromValue("saved"))
        ), sourceEndpoint = target.endpoint)
        val previous = PatchProfilePayload.Bundle(7, listOf("Extra"), emptyMap(),
            sourceEndpoint = old.endpoint, appliedOnly = marker)
        val payload = PatchProfilePayload(if (marker || both) listOf(saved, previous) else listOf(saved))
        val reopened = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(payload))
        val app = InstalledApp("renamed.app", "pkg", "1", InstallType.SAVED, 0, selectionPayload = reopened)
        val type = if (revanced || historicalUniversal) PatchBundleType.REVANCED else PatchBundleType.MORPHE
        val metadata = BundleMetadata(PatchBundleType.MORPHE, listOf(mapOf(
            "name" to "Recorded", "compatiblePackages" to listOf(mapOf("packageName" to "pkg")),
            "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")),
        )))
        val info = mapOf(
            7 to PatchBundleInfo.Global("Old", null, 7, PatchBundleType.REVANCED, oldEnabled,
                listOf(patch("Extra", target = if (historicalUniversal) null else "pkg"))),
            9 to PatchBundleInfo.Global("Bundle", null, 9, type, true, metadata.patches + universal),
        )
        val history = installedAppPatchDetails(app, mapOf(7 to setOf("Extra")), sources, info, "Default", "Missing")
        assertEquals(mapOf(7 to setOf("Extra"), 9 to setOf(key)), history.selection)
        val enabled = info.filterValues { it.enabled }.mapValues { it.value.forPackage("pkg", "1") }
        val picker = reopened.manualRepatchConfiguration("pkg", history.selection, enabled,
            sources.associateBy { it.uid }, false, false) { error("Unexpected Room fallback") }
        if (!universalKey) assertEquals("saved", picker.options[9]?.get(key)?.get("color"))
        var checked: PatchSelection? = null
        val block = repatchBlock(app, history.selection, sources, info, false, false,
            target = SelectedApp.Search(app.originalPackageName, app.version, app.versionCode),
            rules = PickerInstallRules(false, false, false),
            mixedTypes = { selection ->
                checked = selection
                selection.keys.map { info.getValue(it).bundleType }.distinct().size > 1
            },
            mixedVersions = { selection -> revanced && selection.keys.containsAll(listOf(7, 9)) },
        )
        assertEquals(expected, block)
        if (!universalKey) assertEquals(picker.selection, checked)
    }

    @Test fun manualLegacy() = checkManual(null)
    @Test fun manualEmpty() = checkManual("")
    @Test fun manualPartial() = checkManual("Gone")
    @Test fun manualGenuine() = checkManual("Recorded")
    @Test fun manualOlderMarkerWithoutSnapshot() = checkManual("", true, legacyMarker = true)
    @Test fun manualLegacyReopened() = checkManual(null, true)
    @Test fun manualEmptyReopened() = checkManual("", true)
    @Test fun manualPartialReopened() = checkManual("Gone", true)
    @Test fun manualGenuineReopened() = checkManual("Recorded", true)

    private fun checkManual(key: String?, reopen: Boolean = false, legacyMarker: Boolean = false) = runBlocking {
        val target = remote(null)
        fun color(value: String) = mapOf("color" to SerializedValue.fromValue(value))
        val original = key?.let {
            PatchProfilePayload(if (it.isEmpty()) emptyList() else listOf(
                PatchProfilePayload.Bundle(9, listOf(it), mapOf(it to color("saved")), sourceEndpoint = target.endpoint)
            ))
        }
        val stored = mapOf(7 to setOf("Extra"), 9 to setOf("Regular"))
        val sources = listOf(target)
        val selection = original?.resolveSavedSelection(stored, sources, emptyMap())?.second ?: stored
        val (saved, applied) = requireNotNull(original.repairSavedBundle(selection, 7, target, sources, emptyMap(), null, allowIncompatible = true))
        val archive = if (legacyMarker) saved.copy(bundles = saved.bundles.filterNot { it.appliedOnly }) else saved
        val loaded = if (reopen) Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(archive)) else archive
        val (payload, rows) = loaded.resolveSavedSelection(applied, sources, emptyMap())
        val type = PatchBundleType.MORPHE
        val metadata = BundleMetadata(type, listOf("Regular", "Extra", "Recorded").map { name ->
            mapOf("name" to name, "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")))
        })
        val bundle = PatchBundleInfo.Global("Bundle", null, 9, type, true, metadata.patches).forPackage("pkg", "1")
        val room = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(9, emptyList(), mapOf(
            "Regular" to color("blue"), "Extra" to color("green"), "Recorded" to color("room")
        ))))
        val config = payload.manualRepatchConfiguration("pkg", rows, mapOf(9 to bundle), mapOf(9 to target), true, false) {
            check(key != "Recorded")
            room
        }
        val chosen = SelectionState.Customized(requireNotNull(config.selectionForLaunch), fromRecord = true)
            .patches(listOf(bundle), false, PatchInstallerType.STANDARD, false, false)
        val genuine = key == "Recorded"
        assertEquals(mapOf(9 to setOf(if (genuine) "Recorded" else "Regular", "Extra")), chosen)
        val expected = if (genuine) mapOf("Recorded" to mapOf("color" to "saved")) else mapOf(
            "Regular" to mapOf("color" to "blue"), "Extra" to mapOf("color" to "green")
        )
        assertEquals(expected, config.options[9].orEmpty().filterKeys { it in chosen.getValue(9) })
        if (!genuine) assertEquals(room, config.storedOptions)
    }

    private fun repairTarget(enabled: Boolean) = PatchBundleInfo.Global(
        "Bundle", null, 9, PatchBundleType.MORPHE, enabled, listOf(ordinary)
    )

    @Test fun disabledRepairTarget() {
        val keys = setOf("Regular")
        assertTrue(repairTarget(true).acceptsSavedRepair(keys, "original.app"))
        assertFalse(repairTarget(true).acceptsSavedRepair(keys + "missing", "original.app"))
        assertFalse(repairTarget(false).acceptsSavedRepair(keys, "original.app"))
    }

    @Test fun disabledRepairCommit() {
        val target = remote(null)
        val payload = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(9, listOf("Regular"), emptyMap(),
            sourceEndpoint = "https://example.test/old")))
        assertEquals(null, payload.repairSavedBundle(emptyMap(), 9, target, listOf(target),
            mapOf(9 to repairTarget(false)), payload.bundles.displacedRepairs().single(), "original.app"))
    }

    @Test fun legacyRepairAfterCascade() = checkCascade(null)
    @Test fun emptyPayloadAfterCascade() = checkCascade(PatchProfilePayload(emptyList()))
    @Test fun partialPayloadAfterCascade() = checkCascade(PatchProfilePayload(listOf(
        PatchProfilePayload.Bundle(10, listOf("Independent"), emptyMap(), sourceName = "Other",
            sourceEndpoint = "https://example.test/Other"),
    )))

    private fun checkCascade(original: PatchProfilePayload?) {
        fun source(id: Int, endpoint: String) = JsonPatchBundle(endpoint, id, null, null, null, null, null,
            dir, "https://example.test/$endpoint", false, true, null, true)
        fun sources(offset: Int) = listOf(source(9 + offset, "Target"), source(10 + offset, "Other"))
        val initial = sources(0)
        val stored = mapOf(7 to setOf("Extra"), 9 to setOf("Regular"), 10 to setOf("Independent"))
        val (saved, applied) = requireNotNull(original.repairSavedBundle(stored, 7, initial.first(), initial, emptyMap(), null, allowIncompatible = true))
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(saved))
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = loaded)
        // Deleting both sources cascades their applied rows. Only the payload survives.
        val missing = installedAppPatchDetails(app, emptyMap(), emptyList(), emptyMap(), "Default", "Missing")
        assertEquals(applied, missing.selection)
        assertEquals(applied.values.sumOf { it.size }, loaded.bundles.sumOf { it.patches.size })
        assertTrue(loaded.bundles.filter { it.appliedOnly }.all {
            it.options.isEmpty() && it.version == null && it.archiveSha256 == null && it.releaseTag == null
        })
        assertEquals(setOf("Target", "Other"), missing.bundles.map { it.title }.toSet())
        val info = mapOf(19 to listOf(ordinary, patch("Extra")), 20 to listOf(patch("Independent"))).mapValues { (id, patches) ->
            PatchBundleInfo.Global("Bundle", "2", id, PatchBundleType.MORPHE, true, patches)
        }
        val reopened = installedAppPatchDetails(app, emptyMap(), sources(10), info, "Default", "Missing")
        assertEquals(mapOf(19 to setOf("Regular", "Extra"), 20 to setOf("Independent")), reopened.selection)
        assertEquals(mapOf(19 to setOf("Regular"), 20 to setOf("Independent")),
            reopened.bundles.associate { it.uid to it.appliedByKey.keys })
        assertEquals(setOf(19, 20), reopened.changelogs.map { it.source.uid }.toSet())
        assertTrue(reopened.changelogs.all { it.appliedVersion == null })
    }

    @Test fun movedLegacySnapshotIsNotTargetEvidence() {
        val target = remote(null)
        val other = JsonPatchBundle("Other", 8, null, null, null, null, null,
            dir, "https://example.test/8", false, true, null, true)
        val sources = listOf(target, other)
        val stored = mapOf(7 to setOf("Extra"), 9 to setOf("Regular"), 8 to setOf("Independent"))
        val (first, _) = requireNotNull(null.repairSavedBundle(stored, 7, target, sources, emptyMap(), null, allowIncompatible = true))
        val (loaded, selection) = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(first))
            .resolveSavedSelection(emptyMap(), sources, emptyMap())
        val (second, _) = requireNotNull(loaded.repairSavedBundle(selection, 9, other, sources, emptyMap(), null, allowIncompatible = true))
        val result = details(emptyMap(), mapOf(8 to listOf(ordinary, patch("Extra"), patch("Independent"))), second.bundles)
        assertEquals(mapOf(8 to stored.values.flatten().toSet()), result.selection)
        assertEquals(setOf("Independent"), result.bundles.single().appliedByKey.keys)
    }

    @Test fun legacyTargetSurvivesRepair() = checkLegacyTarget(reopen = false)
    @Test fun legacyTargetSurvivesReopenedRepair() = checkLegacyTarget(reopen = true)
    @Test fun movedKeysAloneDoNotCreateLegacyHistory() = checkLegacyTarget(reopen = true, existing = false)

    private fun checkLegacyTarget(reopen: Boolean, existing: Boolean = true) {
        val target = remote(null)
        val sources = listOf(target)
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "3.0", 9, PatchBundleType.MORPHE,
            true, listOf(ordinary, patch("Extra", "Moved label")), archiveSha256 = "new", archiveUpdatedAt = 100L))
        val stored = buildMap {
            put(7, setOf("Extra"))
            if (existing) put(9, setOf("Regular"))
        }
        val (payload, selection) = PatchProfilePayload(emptyList()).resolveSavedSelection(stored, sources, emptyMap())
        val (repaired, applied) = requireNotNull(payload.repairSavedBundle(selection, 7, target, sources, info, null, "original.app"))
        val loaded = if (reopen) Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(repaired)) else repaired
        assertEquals(listOf("Extra"), loaded.bundles.single { it.repatchOnly }.patches)
        assertEquals(stored[9].orEmpty(), loaded.bundles.filter { it.appliedOnly }.flatMap { it.patches }.toSet())
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = loaded, createdAt = 1L)
        val result = installedAppPatchDetails(app, applied, sources, info, "Default", "Missing")
        assertEquals(mapOf(9 to stored.values.flatten().toSet()), result.selection)
        assertEquals(stored[9].orEmpty(), result.bundles.single().appliedByKey.keys)
        assertEquals(if (existing) listOf(9) else emptyList(), result.changelogs.map { it.source.uid }, "Legacy pages")
        if (!existing) return
        val page = result.changelogs.single()
        assertEquals(null, page.appliedVersion)
        assertTrue(page.recordedLabels.isEmpty())
        assertEquals(setOf("Regular"), page.changelogPatchNames(app.originalPackageName, info, result.bundles,
            app.version, app.versionCode))
        val subject = page.updateSubject(app.originalPackageName, app.currentPackageName, app.version, app.versionCode,
            "Original", emptyMap(), info, result.bundles)
        val keep = "* **Shared - Regular:** changed"
        val notes = "$keep\n* **Shared - Extra:** moved\n* **Shared - Moved label:** moved"
        assertEquals(keep, notes.appChangelogMarkdown(subject))
        val history = listOf(PatchBundleChangelogEntry("2.0", notes, hasReleaseBody = true))
        assertTrue(relevantPatchReleases(history, page.appliedVersion, "3.0", subject).isEmpty())
        val rows = result.withPatchUpdates(app, info, "Original", emptyMap(), mapOf(9 to history))
        assertTrue(rows.single().hasUpdate)
        assertFalse(rows.single().hasAppPatchUpdate)
    }

    @Test fun overlappingMarkerKeepsGenuineAppliedKeys() {
        val saved = PatchProfilePayload.Bundle(9, listOf("Regular"), emptyMap(),
            sourceEndpoint = "https://example.test/9", version = "1.0")
        val marker = saved.copy(patches = listOf("Regular", "Moved"), version = null, repatchOnly = true)
        for (records in listOf(listOf(saved, marker), listOf(marker, saved))) {
            val result = details(mapOf(9 to setOf("Existing")), mapOf(9 to listOf(ordinary)), records, resolveFirst = true)
            val page = result.changelogs.single()
            assertEquals("1.0", page.appliedVersion)
            assertEquals(setOf("Regular", "Existing"), page.changelogPatchNames("original.app", emptyMap(),
                result.bundles, "1", null), "Genuine keys")
        }
    }

    @Test fun repairDoesNotBorrowTargetRevision() = checkPartialRepair(reopen = false)
    @Test fun reopenedRepairDoesNotBorrowTargetRevision() = checkPartialRepair(reopen = true)
    @Test fun repairRetainsKeyAlreadyAppliedToTarget() = checkPartialRepair(reopen = true, overlap = true)

    private fun checkPartialRepair(reopen: Boolean, overlap: Boolean = false) {
        val target = remote(null)
        // The old bundle still has a database row and applied patches, but no loaded metadata.
        val missing = JsonPatchBundle("Missing", 7, null, null, null, null, null,
            dir, "https://example.test/7", false, true, null, true)
        val sources = listOf(missing, target)
        val saved = PatchProfilePayload.Bundle(9, listOf("Regular"), emptyMap(),
            sourceEndpoint = target.endpoint, version = "1.0")
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)))
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "3.0", 9, PatchBundleType.MORPHE,
            true, listOf(ordinary, patch("Extra"), patch("Existing"))))
        val shared = if (overlap) setOf("Existing") else emptySet()
        val stored = mapOf(7 to shared + "Extra", 9 to shared + "Regular")
        val before = installedAppPatchDetails(app, stored, sources, info, "Default", "Missing")
        assertEquals(stored, before.selection, "Repair lost applied-only UID")
        assertEquals(7, before.bundles.single { !it.bundleAvailable }.uid)
        val (payload, selection) = requireNotNull(app.selectionPayload).resolveSavedSelection(stored, sources, emptyMap())
        val (repaired, applied) = requireNotNull(payload.repairSavedBundle(selection, 7, target, sources, info, null, "original.app"))
        val loaded = if (reopen) Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(repaired)) else repaired
        val updated = app.copy(selectionPayload = loaded)
        val details = installedAppPatchDetails(updated, applied, sources, info, "Default", "Missing")
        val summaries = installedAppBundleSummaries(updated, applied, sources, info, "Default")
        assertEquals(mapOf(9 to shared + setOf("Regular", "Extra")), applied)
        assertEquals(applied, details.selection)
        val scoped = info.getValue(9).forPackage(app.originalPackageName, app.version, app.versionCode)
        val configured = loaded.toConfiguration(mapOf(9 to scoped), mapOf(9 to target))
        assertTrue("Extra" in configured.selection.getValue(9))
        val page = details.changelogs.single()
        assertEquals("1.0", page.appliedVersion)
        val subject = page.updateSubject(app.originalPackageName, app.currentPackageName,
            app.version, app.versionCode, "Original", emptyMap(), info, details.bundles)
        for (key in shared + listOf("Regular", "Extra")) {
            val release = PatchBundleChangelogEntry("2.0", "* **Shared - $key:** changed", hasReleaseBody = true)
            val history = listOf(release)
            val rows = details.withPatchUpdates(updated, info, "Original", emptyMap(), mapOf(9 to history))
            val updates = summaries.withPatchUpdates(rows)
            val matches = key != "Extra"
            assertEquals(listOf(matches, if (matches) 1 else 0, matches, history.filter { matches }),
                listOf(updates.single().hasAppPatchUpdate, updates.count { it.hasAppPatchUpdate },
                    rows.single().hasAppPatchUpdate, relevantPatchReleases(history, page.appliedVersion, "3.0", subject)),
                "Repair $key reopen=$reopen")
        }
    }

    private fun checkSkippedFormerId(line: String) {
        val source = remote(null)
        val saved = PatchProfilePayload.Bundle(9, listOf("Regular"), emptyMap(),
            sourceEndpoint = source.endpoint, version = "1.0")
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)), versionCode = 200L)
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "3.0", 9, PatchBundleType.MORPHE,
            true, listOf(renamedVariant(200).copy(formerMorpheIds = listOf("old-id", "unused-id")))))
        val applied = mapOf(9 to setOf("Regular", "old-id"))
        val summaries = installedAppBundleSummaries(app, applied, listOf(source), info, "Default")
        val details = installedAppPatchDetails(app, applied, listOf(source), info, "Default", "Missing")
        val subject = details.changelogs.single().updateSubject(app.originalPackageName, app.currentPackageName,
            app.version, app.versionCode, "Original", emptyMap(), info, details.bundles)
        val peer = PatchBundleChangelogEntry("3.0", "* **Shared - unused-id:** unrelated", hasReleaseBody = true)
        val skipped = PatchBundleChangelogEntry("2.0", "$line\n${peer.description}", hasReleaseBody = true)
        val history = listOf(peer, skipped)
        val rows = details.withPatchUpdates(app, info, "Original", emptyMap(), mapOf(9 to history))
        val updates = summaries.withPatchUpdates(rows)
        assertTrue(rows.single().hasUpdate && updates.single().hasUpdate)
        assertEquals(listOf(true, 1, true, listOf(skipped.copy(description = line))),
            listOf(updates.single().hasAppPatchUpdate, updates.count { it.hasAppPatchUpdate },
                rows.single().hasAppPatchUpdate, relevantPatchReleases(history, "1.0", "3.0", subject)),
            "Alias $line")
    }

    private fun checkAliasEvidence(
        archived: String,
        candidate: String,
        patches: List<PatchInfo> = listOf(renamedVariant(100)),
        extra: Set<String> = emptySet(),
        keys: List<String> = listOf("old-id"),
        appliedOnly: String = "extra-id",
    ) {
        val source = remote(null)
        val saved = PatchProfilePayload.Bundle(9, keys, emptyMap(),
            sourceEndpoint = source.endpoint, version = "1.0",
            patchDisplayInfo = mapOf("old-id" to PatchProfilePayload.PatchDisplayInfo(archived)))
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)), versionCode = 200L)
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "2.0", 9, PatchBundleType.MORPHE,
            true, patches + patch("extra-id", "Applied only")))
        val applied = mapOf(9 to (keys.toSet() + appliedOnly))
        val details = installedAppPatchDetails(app, applied, listOf(source), info, "Default", "Missing")
        val summaries = installedAppBundleSummaries(app, applied, listOf(source), info, "Default")
        val page = details.changelogs.single()
        val subject = page.updateSubject(app.originalPackageName, app.currentPackageName, app.version,
            app.versionCode, "Original", emptyMap(), info, details.bundles)
        val line = "* **Shared - $candidate:** fixed"
        val note = PatchBundleChangelogEntry("2.0", line, hasReleaseBody = true)
        val rows = details.withPatchUpdates(app, info, "Original", emptyMap(), mapOf(9 to listOf(note)))
        assertTrue(rows.single().hasUpdate)
        val expected = keys.toSet() + appliedOnly + extra +
            if (appliedOnly == "extra-id") setOf("Applied only") else emptySet()
        val matches = candidate in expected
        val keep = "* **Shared - ${keys.first()}:** fixed"
        val markdown = "$keep\n$line"
        assertEquals(listOf(matches, if (matches) 1 else 0, if (matches) markdown else keep, expected),
            listOf(rows.single().hasAppPatchUpdate, summaries.withPatchUpdates(rows).count { it.hasAppPatchUpdate },
                markdown.appChangelogMarkdown(subject), page.changelogPatchNames(
                    app.originalPackageName, info, details.bundles, app.version, app.versionCode)), "Alias $candidate")
    }

    private fun checkRecoveredBuild(
        first: Long, recovered: Long, cold: Boolean = false,
        type: InstallType = InstallType.DEFAULT, retained: Boolean = false, recorded: Long? = null,
        output: String = "renamed.app",
    ) {
        val source = remote(null)
        val saved = PatchProfilePayload.Bundle(9, listOf("current-id"), emptyMap(),
            sourceEndpoint = source.endpoint, version = "1.0")
        val archived = type == InstallType.SAVED
        val key = if (archived) "${output}__bundle_123456789abc" else output
        val initial = InstalledApp(key, "original.app", "1", type, 0,
            versionCode = recorded, repatchSourcePath = "input.apk".takeIf { retained })
        val resolved = initial.copy(selectionPayload = PatchProfilePayload(listOf(saved)))
        val app = if (cold) {
            val archive = if (archived) build(output, recovered) else null
            val device = if (retained) null else build(output, if (archived) first else recovered)
            val observed = initial.withLocalBuild(archive, device) { path ->
                assertEquals("input.apk", path)
                build(initial.originalPackageName, recovered)
            }
            requireNotNull(resolved.summaryApp(observed))
        } else resolved.withRecoveredVersion(ObservedBuild(initial, recovered))
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "2.0", 9, PatchBundleType.MORPHE,
            true, listOf(variant(first), variant(recovered))))
        val details = installedAppPatchDetails(app, stored, listOf(source), info, "Default", "Missing")
        val summaries = installedAppBundleSummaries(app, stored, listOf(source), info, "Default")
        for (code in listOf(first, recovered)) {
            val note = PatchBundleChangelogEntry("2.0", "* **Shared - Build $code:** fixed", hasReleaseBody = true)
            val rows = details.withPatchUpdates(app, info, "Original", emptyMap(), mapOf(9 to listOf(note)))
            val updates = summaries.withPatchUpdates(rows)
            assertEquals(if (code == recovered) 1 else 0, updates.count { it.hasAppPatchUpdate }, "Build $code")
            assertEquals(if (code == recovered) 0 else 1, updates.count { it.hasUpdate && !it.hasAppPatchUpdate })
            assertEquals(code == recovered, rows.single().hasAppPatchUpdate, "Build $code")
        }
        assertEquals("Build $recovered", details.bundles.single().patchInfos.single().displayName)
        val names = details.changelogs.single().changelogPatchNames(
            app.originalPackageName, info, details.bundles, app.version, app.versionCode
        )
        assertEquals(setOf("current-id", "Build $recovered"), names)
    }

    @Test fun recoveryKeepsKnownCodesAndNeverFollowsAnotherInstall() {
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.DEFAULT, 0)
        val recovered = ObservedBuild(app, 200L)
        assertEquals(app, app.withRecoveredVersion(null))
        assertEquals(app, app.withRecoveredVersion(ObservedBuild(app, null)))
        for (current in listOf(
            app.copy(versionCode = 100L), app.copy(currentPackageName = "other.app"),
            app.copy(originalPackageName = "other.app"), app.copy(version = "2"),
            app.copy(installType = InstallType.SAVED), app.copy(createdAt = app.createdAt + 1),
            app.copy(repatchSourcePath = "replacement.apk"),
        )) assertEquals(current, current.withRecoveredVersion(recovered))
    }

    @Test fun openChangelogSurvivesBuildRecovery() {
        val source = remote(null)
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.DEFAULT, 0)
        val recovered = app.withRecoveredVersion(ObservedBuild(app, 200L))
        val open = ChangelogSelection(app, source)
        val loading = open.retained(recovered, null)
        assertEquals(open, loading, "Loading must retain the open source")
        val refreshed = installedAppPatchDetails(recovered, stored, listOf(remote("v2")),
            metadata("2", "new"), "Default", "Missing")
        val selected = loading?.retained(recovered, refreshed.changelogs)
        assertEquals(9, selected?.uid)
        assertEquals("v2", refreshed.changelogs.single { it.source.uid == selected?.uid }.source.installedVersionSignature)
    }

    @Test fun openChangelogRejectsReplacementInstall() {
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.DEFAULT, 0)
        val open = ChangelogSelection(app, remote(null))
        val pages = installedAppPatchDetails(app, stored, listOf(remote(null)),
            metadata("2", "new"), "Default", "Missing").changelogs
        for (other in listOf(app.copy(currentPackageName = "other.app"), app.copy(originalPackageName = "other.app"),
            app.copy(version = "2"), app.copy(createdAt = app.createdAt + 1), app.copy(installType = InstallType.SAVED),
            app.copy(repatchSourcePath = "replacement.apk"))) {
            assertEquals(null, open.retained(other, pages))
            assertEquals(null, open.retained(other, null))
        }
    }

    @Test fun openChangelogRejectsUnrelatedSources() {
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.DEFAULT, 0)
        val open = ChangelogSelection(app, remote(null))
        for (uid in listOf(9, 10)) {
            val replacement = JsonPatchBundle("Bundle", uid, null, null, null, null, null,
                dir, "https://example.test/other", false, true, null, true)
            val pages = installedAppPatchDetails(app, mapOf(uid to setOf("current-id")), listOf(replacement),
                emptyMap(), "Default", "Missing").changelogs
            assertEquals(uid, pages.single().source.uid)
            assertEquals(null, open.retained(app, pages))
        }
    }

    @Test fun openChangelogKeepsNonFirstSourceButClosesOnCompletedEmptyResult() {
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.DEFAULT, 0)
        val open = ChangelogSelection(app, remote(null))
        val first = JsonPatchBundle("Other", 10, null, null, null, null, null,
            dir, "https://example.test/other", false, true, null, true)
        val pages = installedAppPatchDetails(app, stored + (10 to setOf("other")), listOf(first, remote(null)),
            emptyMap(), "Default", "Missing").changelogs
        assertEquals(listOf(10, 9), pages.map { it.source.uid })
        assertEquals(9, open.retained(app, pages)?.uid)
        assertEquals(null, open.retained(app, emptyList()))
    }

    private fun remote(tag: String?) = JsonPatchBundle("Bundle", 9, null, null, null, tag, null,
        dir, "https://example.test/9", false, true, null, true)

    private val stored = mapOf(9 to setOf("current-id"))
    private fun metadata(version: String, hash: String) = mapOf(9 to PatchBundleInfo.Global(
        "Bundle", version, 9, PatchBundleType.MORPHE, true, listOf(universal), archiveSha256 = hash
    ))

    private fun checkReleaseBounds(saved: PatchProfilePayload, tag: String, expected: Boolean) {
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = saved)
        val sources = listOf(remote(tag))
        val info = metadata("4.4.0", "new")
        val details = installedAppPatchDetails(app, stored, sources, info, "Default", "Missing")
        val stable = PatchBundleChangelogEntry("v4.4.0", "* **Shared - Universal:** fixed", hasReleaseBody = true)
        val rows = details.withPatchUpdates(app, info, "Original", emptyMap(), mapOf(9 to listOf(stable)))
        val summary = installedAppBundleSummaries(app, stored, sources, info, "Missing").withPatchUpdates(rows).single()
        assertTrue(summary.hasUpdate && rows.single().hasUpdate)
        assertEquals(expected, rows.single().hasAppPatchUpdate)
        assertEquals(expected, summary.hasAppPatchUpdate)
    }

    @Test fun unappliedRemapDoesNotSupplyArchiveEvidence() {
        val sources = listOf(remote("v3.0"))
        val info = metadata("1.0", "new")
        val unused = PatchProfilePayload.Bundle(7, emptyList(), emptyMap(),
            sourceEndpoint = sources.single().endpoint, version = "1.0", archiveSha256 = "old")
        val selected = unused.copy(bundleUid = 9, patches = listOf("current-id"), archiveSha256 = null)
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(unused, selected)))
        val details = installedAppPatchDetails(app, stored, sources, info, "Default", "Missing")
        assertFalse(details.changelogs.single().hasUpdate)
        assertFalse(details.bundles.single().hasUpdate, "Unapplied remap must not supply evidence")
        assertFalse(installedAppBundleSummaries(app, stored, sources, info, "Missing").single().hasUpdate)
    }

    @Test fun changedArchiveBeforeLegacyRemap() = checkRemappedArchive(changedFirst = true)

    @Test fun changedArchiveAfterLegacyRemap() = checkRemappedArchive(changedFirst = false)

    private fun checkRemappedArchive(changedFirst: Boolean) {
        val sources = listOf(remote("v3.0"))
        val info = metadata("1.0", "new")
        val changed = PatchProfilePayload.Bundle(7, listOf("current-id"), emptyMap(),
            sourceEndpoint = sources.single().endpoint, version = "1.0", releaseTag = "v1.0", archiveSha256 = "old")
        val legacy = changed.copy(bundleUid = 8, patches = listOf("Other"), releaseTag = null, archiveSha256 = null)
        val saved = if (changedFirst) listOf(changed, legacy) else listOf(legacy, changed)
        val applied = saved.associate { it.bundleUid to it.patches.toSet() }
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(saved))
        val summaries = installedAppBundleSummaries(app, applied, sources, info, "Missing")
        val details = installedAppPatchDetails(app, applied, sources, info, "Default", "Missing")
        val page = details.changelogs.single()
        assertTrue(page.hasUpdate)
        assertEquals(if (changedFirst) "v1.0" else "1.0", page.appliedVersion)
        val skipped = PatchBundleChangelogEntry("v2.0", "* **Shared - Universal:** fixed", hasReleaseBody = true)
        val rows = details.withPatchUpdates(app, info, "Original", emptyMap(), mapOf(9 to listOf(skipped)))
        val apps = summaries.withPatchUpdates(rows)
        assertTrue(summaries.single().hasUpdate, "Remapped archive must trigger history lookup")
        assertTrue(rows.single().hasUpdate)
        assertTrue(rows.single().hasAppPatchUpdate)
        assertEquals(1, apps.count { it.hasAppPatchUpdate })
        assertEquals(0, apps.count { it.hasUpdate && !it.hasAppPatchUpdate })
    }

    @Test fun installedDevTagExcludesStableNotesDespiteSharedManifest() {
        val saved = stored.toPayload(listOf(remote("v4.3.0")), metadata("4.3.0", "old"), emptyMap(), true)!!
        checkReleaseBounds(saved, "v4.4.0-dev.2", false)
        checkReleaseBounds(saved, "v4.4.0", true)
    }

    @Test fun appliedDevSnapshotSurvivesSerializationAndIncludesStableNotes() {
        val saved = stored.toPayload(listOf(remote("v4.4.0-dev.2")), metadata("4.4.0", "old"), emptyMap(), true)!!
        assertEquals("4.4.0", saved.bundles.single().version)
        assertEquals("v4.4.0-dev.2", saved.bundles.single().releaseTag)
        assertEquals(null, saved.bundles.single().withoutRevision().releaseTag)
        checkReleaseBounds(Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(saved)), "v4.4.0", true)
    }

    @Test fun ordinaryProfilesAndNonReleaseSignaturesDoNotRecordTags() {
        val info = metadata("4.4.0", "old")
        assertEquals(null, stored.toPayload(listOf(remote("v4.4.0-dev.2")), info)!!.bundles.single().releaseTag)
        for (signature in listOf(null, " ", "sha256:abc", "url:abc", "a".repeat(64))) {
            val saved = stored.toPayload(listOf(remote(signature)), info, emptyMap(), true)!!
            assertEquals(null, saved.bundles.single().releaseTag)
        }
    }

    @Test fun legacySharedManifestKeepsChecksumUpdateWithoutAssumingDev() {
        val saved = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(9, listOf("current-id"), emptyMap(),
            sourceEndpoint = remote(null).endpoint, version = "4.4.0", archiveSha256 = "old")))
        checkReleaseBounds(saved, "v4.4.0", false)
    }

    @Test fun displacedRepairCoversItsReusedUidWithoutHidingRealMissingBundles() {
        val live = JsonPatchBundle("Live", 7, null, null, null, null, null,
            dir, "https://example.test/live", false, true, null, true)
        val target = JsonPatchBundle("Target", 9, null, null, null, null, null,
            dir, "https://example.test/target", false, true, null, true)
        val missing = JsonPatchBundle("Missing", 10, null, null, null, null, null,
            dir, "https://example.test/missing", false, true, null, true)
        val sources = listOf(live, target, missing)
        val origin = "https://example.test/old"
        val genuine = PatchProfilePayload.Bundle(7, listOf("Regular"), emptyMap(), displayName = "Old",
            sourceName = "Old", sourceEndpoint = origin, version = "1.0", archiveSha256 = "old")
        val marker = PatchProfilePayload.Bundle(7, listOf("Extra"), emptyMap(), displayName = "Old",
            sourceName = "Old", sourceEndpoint = "$origin/", repatchOnly = true)
        val liveRow = PatchProfilePayload.Bundle(7, listOf("Independent"), emptyMap(), displayName = "Live",
            sourceName = "Live", sourceEndpoint = live.endpoint)
        val payload = PatchProfilePayload(listOf(genuine, marker, liveRow))
        val stored = mapOf(7 to setOf("Independent"), 10 to setOf("Gap"))
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = payload)
        val info = mapOf(9 to PatchBundleInfo.Global("Target", "2.0", 9, PatchBundleType.MORPHE, true,
            listOf(ordinary, patch("Extra", target = "original.app")), archiveSha256 = "new"))
        val page = installedAppPatchDetails(app, stored, sources, info, "Default", "Missing")
        assertEquals(setOf(10), page.missingBundles.map { it.uid }.toSet())
        assertEquals(mapOf(7 to setOf("Independent"), 10 to setOf("Gap")), page.selection)
        val action = page.displacedRepairs.single()
        assertEquals(emptySet(), action.vacantUids)
        assertEquals(listOf(genuine, marker), action.rows)
        assertEquals(setOf("Regular", "Extra"), action.requiredKeys)
        assertEquals(null, payload.repairSavedBundle(page.selection, 7, target, sources,
            mapOf(9 to info.getValue(9)), null, "original.app", allowIncompatible = true))
        val (repaired, applied) = requireNotNull(payload.repairSavedBundle(
            page.selection, action.saved.bundleUid, target, sources, mapOf(9 to info.getValue(9)), action, "original.app"
        ))
        assertEquals(mapOf(7 to setOf("Independent"), 10 to setOf("Gap"), 9 to setOf("Regular", "Extra")), applied)
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(repaired))
        assertEquals(liveRow, loaded.bundles.single { it.bundleUid == 7 })
        val moved = loaded.bundles.filter { it.bundleUid == 9 }
        val genuineRow = moved.single { !it.repatchOnly }
        assertEquals(target.endpoint, genuineRow.sourceEndpoint)
        assertEquals(listOf("Regular"), genuineRow.patches)
        assertTrue(genuineRow.revisionFromOtherSource)
        val markerRow = moved.single { it.repatchOnly }
        assertEquals(target.endpoint, markerRow.sourceEndpoint)
        assertEquals(listOf("Extra"), markerRow.patches)
    }

    @Test fun groupedVacantAndDisplacedOriginShareOneActionWithoutDuplicateMissingRow() {
        val live = JsonPatchBundle("Live", 7, null, null, null, null, null,
            dir, "https://example.test/live", false, true, null, true)
        val target = JsonPatchBundle("Target", 9, null, null, null, null, null,
            dir, "https://example.test/target", false, true, null, true)
        val sources = listOf(live, target)
        val origin = "https://example.test/old"
        val first = PatchProfilePayload.Bundle(7, listOf("Regular"), emptyMap(),
            sourceEndpoint = origin, version = "1.0")
        val second = PatchProfilePayload.Bundle(8, listOf("Extra"), emptyMap(),
            sourceEndpoint = "$origin/", version = "2.0")
        val liveRow = PatchProfilePayload.Bundle(7, listOf("Independent"), emptyMap(),
            sourceEndpoint = live.endpoint)
        val payload = PatchProfilePayload(listOf(first, second, liveRow))
        val stored = mapOf(7 to setOf("Independent"))
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = payload)
        val info = mapOf(9 to PatchBundleInfo.Global("Target", "3.0", 9, PatchBundleType.MORPHE, true,
            listOf(ordinary, patch("Extra", target = "original.app"))))
        val page = installedAppPatchDetails(app, stored, sources, info, "Default", "Missing")
        assertTrue(page.missingBundles.isEmpty(), page.missingBundles.map { it.uid }.toString())
        assertEquals(mapOf(7 to setOf("Independent"), 8 to setOf("Extra")), page.selection)
        val action = page.displacedRepairs.single()
        assertEquals(setOf(8), action.vacantUids)
        assertEquals(setOf("Regular", "Extra"), action.requiredKeys)
        assertEquals(null, payload.repairSavedBundle(page.selection, 7, target, sources,
            mapOf(9 to info.getValue(9)), null, "original.app", allowIncompatible = true))
        assertEquals(null, payload.repairSavedBundle(page.selection, 8, target, sources,
            mapOf(9 to info.getValue(9)), null, "original.app", allowIncompatible = true))
        val (repaired, applied) = requireNotNull(payload.repairSavedBundle(
            page.selection, action.saved.bundleUid, target, sources, mapOf(9 to info.getValue(9)), action, "original.app"
        ))
        assertEquals(mapOf(7 to setOf("Independent"), 9 to setOf("Regular", "Extra")), applied)
        val loaded = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(repaired))
        assertEquals(liveRow, loaded.bundles.single { it.bundleUid == 7 })
        assertEquals(setOf("1.0", "2.0"), loaded.bundles.filter { it.bundleUid == 9 }.map { it.version }.toSet())
    }

    @Test fun patchedOutputFallbackClearsMarkersAndKeepsAppliedEvidenceVisible() {
        val source = remote(null)
        val info = mapOf(9 to PatchBundleInfo.Global("Bundle", "2.0", 9, PatchBundleType.MORPHE, true,
            listOf(ordinary, patch("Extra", target = "original.app")),
            archiveSha256 = "new", archiveUpdatedAt = 100L))
        val clean = PatchProfilePayload.Bundle(9, listOf("Regular"), mapOf("Regular" to mapOf(
            "color" to SerializedValue.fromValue("blue"))), displayName = "Bundle", sourceName = "Bundle",
            sourceEndpoint = source.endpoint, version = "1.0", archiveSha256 = "old", releaseTag = "v1")
        val repatch = PatchProfilePayload.Bundle(9, listOf("Extra"), emptyMap(), displayName = "Bundle",
            sourceName = "Bundle", sourceEndpoint = source.endpoint, repatchOnly = true,
            patchDisplayInfo = mapOf("Extra" to PatchProfilePayload.PatchDisplayInfo("Extra label")))
        val appliedOnly = PatchProfilePayload.Bundle(9, listOf("Legacy"), emptyMap(), displayName = "Bundle",
            sourceName = "Bundle", sourceEndpoint = source.endpoint, appliedOnly = true,
            patchDisplayInfo = mapOf("Legacy" to PatchProfilePayload.PatchDisplayInfo("Legacy label")))
        val input = PatchProfilePayload(listOf(clean, repatch, appliedOnly),
            PatchProfilePayload.SignatureWorkflow(enabled = true, remembered = true, injected = true), patchedAt = 5L)
        val outputFile = dir.resolve("fallback.apk").apply {
            writeText("apk")
            setLastModified(1_000L)
        }
        val fallback = input.forOutputWithoutRevisionRecord(outputFile)
        assertEquals(listOf(clean, repatch, appliedOnly), input.bundles)
        assertEquals(5L, input.patchedAt)
        assertTrue(fallback.bundles.none { it.repatchOnly || it.appliedOnly })
        assertTrue(fallback.bundles.all {
            it.version == null && it.archiveSha256 == null && it.releaseTag == null && !it.revisionFromOtherSource
        })
        assertEquals(input.signatureWorkflow, fallback.signatureWorkflow)
        assertEquals(1_000L, fallback.patchedAt)
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = fallback)
        val page = installedAppPatchDetails(app, mapOf(9 to setOf("Regular", "Extra", "Legacy")),
            listOf(source), info, "Default", "Missing")
        assertEquals(setOf("Regular", "Extra", "Legacy"), page.bundles.single().appliedByKey.keys)
        val changelog = page.changelogs.single()
        assertEquals(setOf("Regular", "Extra", "Legacy"), changelog.recordedLabels.keys)
        assertEquals(setOf("Extra label"), changelog.recordedLabels.getValue("Extra"))
        assertEquals(setOf("Legacy label"), changelog.recordedLabels.getValue("Legacy"))
        assertFalse(changelog.hasUpdate)
    }
}
