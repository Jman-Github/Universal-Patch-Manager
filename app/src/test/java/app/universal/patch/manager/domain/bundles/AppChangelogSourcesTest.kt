package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.data.room.bundles.Source
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.repairAppliedSource
import app.universal.patch.manager.domain.repository.repairDisplacedSource
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.patcher.patch.CompatiblePackage
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.ui.component.AppliedPatchBundleUi
import app.universal.patch.manager.ui.component.bundle.AppChangelogSubject
import app.universal.patch.manager.ui.component.bundle.appChangelogMarkdown
import app.universal.patch.manager.ui.component.bundle.changelogPatchNames
import app.universal.patch.manager.ui.component.bundle.relevantPatchReleases
import app.universal.patch.manager.ui.screen.installedAppPatchDetails
import app.universal.patch.manager.ui.screen.withPatchUpdates
import java.nio.file.Files
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AppChangelogSourcesTest {
    private val dir = Files.createTempDirectory("app-changelog").toFile()

    @AfterTest fun cleanup() {
        ExternalBundleMetadataStore.clear(dir)
        dir.deleteRecursively()
    }

    private fun remote(uid: Int, endpoint: String = "https://example.test/$uid") =
        JsonPatchBundle("Remote", uid, null, null, null, null, null, dir, endpoint, false, true, null, true)

    private fun bundle(uid: Int, endpoint: String?) =
        PatchProfilePayload.Bundle(uid, listOf("Patch"), emptyMap(), sourceEndpoint = endpoint)

    private fun pages(
        sources: List<RemotePatchBundle>,
        recorded: List<PatchProfilePayload.Bundle>,
        legacy: Map<Int, Boolean> = emptyMap(),
        pending: Set<Int> = emptySet(),
        updated: (RemotePatchBundle, PatchProfilePayload.Bundle) -> Boolean = { _, _ -> false },
    ) = appChangelogSources(sources, recorded, legacy, updated).changelogPages(pending).map { it.uid }

    private fun checkRepairedHistory(payload: PatchProfilePayload, target: RemotePatchBundle, expected: String?) {
        val restored = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(payload))
        val saved = restored.bundles.single()
        assertEquals("1", saved.version)
        assertEquals("old", saved.archiveSha256)
        assertEquals(payload.bundles.single().releaseTag, saved.releaseTag)
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0, selectionPayload = restored)
        val info = mapOf(target.uid to PatchBundleInfo.Global("Replacement", "5", target.uid,
            PatchBundleType.MORPHE, true, emptyList(), archiveSha256 = "new"))
        val details = installedAppPatchDetails(app, mapOf(target.uid to setOf("Patch")), listOf(target),
            info, "Default", "Missing")
        val history = (2..5).map { PatchBundleChangelogEntry("v$it", "* **Shared - Patch:** fixed", hasReleaseBody = true) }
        val row = details.withPatchUpdates(app, info, "Original", emptyMap(), mapOf(target.uid to history)).single()
        assertEquals(true, row.hasUpdate)
        assertEquals(expected != null, row.hasAppPatchUpdate)
        assertEquals(expected, details.changelogs.single().appliedVersion)
    }

    private fun mergedHistory(
        first: PatchProfilePayload.Bundle,
        second: PatchProfilePayload.Bundle,
    ): Pair<String?, List<String>> {
        val page = appChangelogSources(listOf(remote(9)), listOf(first, second), emptyMap()) { _, _ -> true }.single()
        assertEquals(9, page.source.uid)
        val subject = AppChangelogSubject("original.app", emptySet(),
            page.changelogPatchNames("original.app", emptyMap(), emptyList(), "1", null), emptySet())
        val history = (1..4).map {
            val patch = if (it == 3) "Unused" else "Settings"
            PatchBundleChangelogEntry("v$it", "* **Shared - $patch:** fixed", hasReleaseBody = true)
        }
        return page.appliedVersion to relevantPatchReleases(history, page.appliedVersion, "v3", subject).map { it.version }
    }

    @Test fun equivalentRemappedVersionsKeepSkippedPatchRelease() {
        val first = bundle(1, remote(9).endpoint).copy(releaseTag = "v1.0", version = "0.9")
        val second = bundle(2, first.sourceEndpoint).copy(version = "1.0", patches = listOf("Settings"))
        assertEquals("v1.0" to listOf("v2"), mergedHistory(first, second))
        assertEquals("1.0" to listOf("v2"), mergedHistory(second, first))
        assertEquals("v1.0" to listOf("v2"), mergedHistory(first, second.copy(version = "1.0.0")))
    }

    @Test fun remappedVersionsRequireAgreementAndKnownOrigin() {
        val first = bundle(1, remote(9).endpoint).copy(releaseTag = "v1.0")
        val second = bundle(2, first.sourceEndpoint).copy(version = "v1.0", patches = listOf("Settings"))
        assertEquals("v1.0" to listOf("v2"), mergedHistory(first, second))
        for (other in listOf(second.copy(version = "2"), second.copy(releaseTag = "v1.0-rc.1"),
            second.copy(version = null), second.copy(version = " "), second.copy(revisionFromOtherSource = true),
            second.copy(releaseTag = "1..0"))) {
            assertEquals(null to emptyList<String>(), mergedHistory(first, other))
            assertEquals(null to emptyList<String>(), mergedHistory(other, first))
        }
    }

    @Test fun identicalMalformedTagsCannotEstablishHistoryBounds() {
        val first = bundle(1, remote(9).endpoint).copy(releaseTag = "1..0")
        val second = bundle(2, first.sourceEndpoint).copy(releaseTag = "1..0", patches = listOf("Settings"))
        assertEquals(null to emptyList<String>(), mergedHistory(first, second))
    }

    @Test fun appliedRepairDoesNotBorrowReleaseBoundsAcrossOrigins() {
        val target = remote(2)
        val saved = bundle(1, remote(1).endpoint).copy(version = "1", releaseTag = "v1", archiveSha256 = "old")
        val repaired = PatchProfilePayload(listOf(saved)).repairAppliedSource(1, target, listOf(target))
        assertEquals("v1", repaired.bundles.single().releaseTag)
        checkRepairedHistory(repaired, target, null)
    }

    @Test fun displacedLegacyRepairStaysUnboundedAfterAnotherRepair() {
        val target = remote(2)
        val saved = bundle(1, "https://example.test/gone").copy(version = "1", archiveSha256 = "old")
        val repaired = requireNotNull(PatchProfilePayload(listOf(saved)).repairDisplacedSource(
            saved, target, listOf(remote(1), target)))
        val reopened = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(repaired))
        val moved = remote(3, target.endpoint)
        checkRepairedHistory(reopened.repairAppliedSource(3, moved, listOf(moved)), moved, null)
    }

    @Test fun sameOriginRepairKeepsTagAndLegacyManifestBounds() {
        val target = remote(2)
        for (tag in listOf("v1", null)) {
            val saved = bundle(1, target.endpoint + "/").copy(version = "1", releaseTag = tag, archiveSha256 = "old")
            val repaired = PatchProfilePayload(listOf(saved)).repairAppliedSource(2, target, listOf(target))
            checkRepairedHistory(repaired, target, tag ?: "1")
        }
    }

    @Test fun allUsedRemotesAreIncludedWithAppAndDownloadUpdatesFirst() {
        val sources = listOf(4, 2, 6, 3, 1).map { remote(it) }
        val recorded = listOf(bundle(1, "https://example.test/1"), bundle(2, "https://example.test/2"))
        val legacy = mapOf(4 to false, 6 to false, 7 to true)
        assertEquals(listOf(2, 1, 4, 6), pages(sources, recorded, legacy, setOf(2, 3)) { src, _ -> src.uid == 1 })
    }

    @Test fun remapsKnownEndpointWithoutBorrowingNotesFromAReusedUid() {
        val sources = listOf(remote(1), remote(9))
        val recorded = listOf(bundle(1, "https://example.test/9/"), bundle(1, "https://example.test/gone"))
        assertEquals(listOf(9), pages(sources, recorded, mapOf(1 to true, 9 to false)))
    }

    @Test fun aReusedLocalUidDoesNotShowAnotherBundlesNotesButLegacySelectionsStillWork() {
        val sources = listOf(remote(4))
        val legacy = mapOf(4 to false)
        assertEquals(emptyList(), pages(sources, listOf(bundle(4, null)), legacy, setOf(4)))
        assertEquals(emptyList(), pages(sources, listOf(bundle(4, "/")), legacy))
        assertEquals(listOf(4), pages(sources, emptyList(), legacy))
    }

    @Test fun reopeningAfterRemapUsesBothRecordedRemotesAndOrdersByResolvedRevision() {
        val one = "https://example.test/one"
        val two = "https://example.test/two"
        val saved = PatchProfilePayload(listOf(bundle(1, one), bundle(2, two), bundle(3, null)))
        // A local remap must not turn a recorded remote whose UID was reused into a local record.
        val remapped = saved.copy(bundles = listOf(bundle(1, null), bundle(2, two), bundle(5, null)))
        val reopened = remapped.retainRecordedRemoteOrigins(saved)
        assertEquals(listOf(bundle(1, one), bundle(2, two), bundle(5, null)), reopened.bundles)
        val sources = listOf(remote(2, one), remote(4, two))
        val result = pages(sources, reopened.bundles) { source, record ->
            assertEquals(record.sourceEndpoint, source.endpoint)
            source.uid == 4
        }
        assertEquals(listOf(4, 2), result)
    }

    @Test fun patchNamesFollowTheResolvedOriginAndExcludeUnappliedLabels() {
        val first = bundle(1, "https://example.test/9").copy(patchDisplayInfo = mapOf(
            "Patch" to PatchProfilePayload.PatchDisplayInfo("Hide ads"),
            "Unused" to PatchProfilePayload.PatchDisplayInfo("Other label"),
        ))
        val second = bundle(2, first.sourceEndpoint).copy(patches = listOf("Settings"))
        val sources = appChangelogSources(
            listOf(remote(1), remote(9)), listOf(first, second), mapOf(1 to false)
        ) { _, _ -> false }
        assertEquals(9, sources.single().source.uid)
        assertEquals(setOf("Patch", "Hide ads", "Settings"), sources.single().changelogPatchNames(
            "original.app", emptyMap(), emptyList(), "2", 200L))
    }

    @Test fun localOnlyAppHasNoChangelogAction() {
        assertEquals(emptyList(), pages(listOf(remote(4)), emptyList(), mapOf(1 to false), setOf(4)))
    }

    @Test fun officialAliasNeedsAnUnambiguousChannel() {
        val stable = remote(7, legacyOfficialBundleRegistryUrl(false))
        val dev = remote(9, legacyOfficialBundleRegistryUrl(true))
        for (alias in listOf("api", LEGACY_OFFICIAL_PATCHES_URL)) {
            val saved = listOf(bundle(7, alias))
            assertEquals(listOf(7), pages(listOf(stable), saved))
            assertEquals(emptyList(), pages(listOf(stable, dev), saved))
        }
        assertEquals(listOf(9), pages(listOf(stable, dev), listOf(bundle(7, dev.endpoint))))
    }

    private fun registry(prerelease: Boolean?) = Source.from(requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
        ExternalBundlesEndpoints.REGISTRY_HOST, "https://github.com/crimera/piko", prerelease
    ))).toString()

    @Test fun migratedDiscoveryUsesTheResolvedRevisionAndNeverCrossesChannels() {
        val old = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/crimera/piko/latest"
        val saved = bundle(10, old)
        val stable = remote(20, registry(false))
        val other = remote(30)
        val records = listOf(saved, bundle(30, other.endpoint), saved.copy(bundleUid = 11))
        val result = pages(listOf(other, remote(10), stable), records, mapOf(10 to true)) { source, record ->
            if (record.sourceEndpoint == old) assertEquals(20, source.uid)
            record.bundleUid == 10
        }
        assertEquals(listOf(20, 30), result)
        for (channel in listOf(true, null)) {
            assertEquals(emptyList(), pages(listOf(remote(10, registry(channel))), listOf(saved), mapOf(10 to true)))
        }
        assertEquals(emptyList(), pages(listOf(stable, remote(21, stable.endpoint)), listOf(saved)))
    }

    @Test fun numericDiscoveryRequiresTheVerifiedMigrationAtThisUidAndChannel() {
        val store = ExternalBundleMetadataStore
        val old = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/42"
        val saved = listOf(bundle(10, old))
        val target = registry(false)
        val metadata = ExternalBundleMetadata(bundleId = 42, version = "v1", downloadUrl = "https://example.test/piko.rvp",
            apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, sourceUrl = "https://github.com/crimera/piko", isPrerelease = false)
        fun source(uid: Int = 10, url: String = target) = ExternalGraphqlPatchBundle(
            "Remote", uid, null, null, null, null, null, dir, url, false, true, null, true, metadata)
        store.write(dir, metadata)
        assertEquals(emptyList(), pages(listOf(source()), saved, mapOf(10 to true)))
        store.writeMigration(dir, metadata, 10, old, target)
        store.write(dir, metadata.copy(bundleId = 101, version = "v2"))
        assertEquals(listOf(10), pages(listOf(source()), saved))
        assertEquals(emptyList(), pages(listOf(source(url = registry(true))), saved))
        assertEquals(emptyList(), pages(listOf(source(20)), listOf(bundle(20, old))))
        assertEquals(emptyList(), pages(listOf(source()), listOf(bundle(10, old.replace("42", "43")))))
        store.clear(dir)
        assertEquals(emptyList(), pages(listOf(source()), saved, mapOf(10 to true)))
    }

    @Test fun opaqueRecordedKeysIncludeResolvedDisplayNamesOnlyForTheSelectedOrigin() {
        val key = "Ads [morphe:123]"
        val ads = PatchInfo(key, null, true, null, null, displayName = "Hide ads")
        val unused = ads.copy(name = "Unused", displayName = "Not applied")
        val old = ads.copy(name = "New key", displayName = "New title", formerMorpheIds = listOf("Old key"))
        val peer = ads.copy(name = "Peer", displayName = "Wrong app",
            compatiblePackages = persistentListOf(CompatiblePackage("com.other", null)))
        val info = PatchBundleInfo.Global("Live", null, 9, PatchBundleType.MORPHE, true, listOf(ads, unused, old, peer))
        val saved = bundle(1, "https://example.test/9").copy(patches = listOf(key))
        val second = saved.copy(bundleUid = 2, patches = listOf("Old key", "Peer"), patchDisplayInfo = mapOf(
            "Old key" to PatchProfilePayload.PatchDisplayInfo("Unused")
        ))
        val pages = appChangelogSources(listOf(remote(1), remote(9)), listOf(saved, second), emptyMap()) { _, _ -> false }
        val row = AppliedPatchBundleUi(9, "Live", null, listOf(ads, unused), listOf("Other"), true)
        val reused = row.copy(uid = 1, patchInfos = listOf(ads.copy(displayName = "Wrong source")))
        assertEquals(setOf(key, "Hide ads", "Old key", "Peer", "New key", "New title"),
            pages.single().changelogPatchNames("com.example", mapOf(info.uid to info), listOf(reused, row), null, null))
    }

    @Test fun legacyPatchLabelsStillComeOnlyFromTheAppliedRow() {
        val patch = PatchInfo("Key", null, true, null, null, displayName = "Title")
        val row = AppliedPatchBundleUi(9, "Live", null, listOf(patch), listOf("Missing"), true)
        val page = appChangelogSources(listOf(remote(9)), emptyList(), mapOf(9 to false)) { _, _ -> false }.single()
        assertEquals(setOf("Key", "Title", "Missing"), page.changelogPatchNames("com.example", emptyMap(),
            listOf(row.copy(uid = 1, fallbackNames = listOf("Other")), row), null, null))
    }

    @Test fun mixedSelectionIncludesAppliedAliasesButNotDisplacedOrUnusedPatches() {
        val regular = PatchInfo("Regular", null, true, null, null)
        val universal = regular.copy(name = "current-id", displayName = "Universal", formerMorpheIds = listOf("former-id"))
        val unused = regular.copy(name = "Unused", displayName = "Not applied")
        val info = PatchBundleInfo.Global("Live", null, 7, PatchBundleType.MORPHE, true, listOf(regular, universal, unused))
        val live = bundle(7, "https://example.test/7").copy(patches = listOf("Regular"))
        val gone = live.copy(sourceEndpoint = "https://example.test/gone", patches = listOf("Unused"))
        for (records in listOf(listOf(live, gone), listOf(gone, live))) {
            val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
                selectionPayload = PatchProfilePayload(records))
            val details = installedAppPatchDetails(app, mapOf(7 to setOf("Regular", "former-id", "Unused", "Missing")),
                listOf(remote(7)), mapOf(7 to info), "Default", "Missing")
            assertEquals(listOf(gone), details.displaced)
            assertEquals(setOf("Regular", "former-id", "current-id", "Universal", "Missing"),
                details.changelogs.single().changelogPatchNames("original.app", mapOf(info.uid to info), details.history, app.version, app.versionCode))
        }
    }

    @Test fun appliedOnlyNamesFollowTheRemappedSourceNotTheReusedSlot() {
        val regular = PatchInfo("Regular", null, true, null, null)
        val extra = regular.copy(name = "Extra", displayName = "Applied title")
        val info = PatchBundleInfo.Global("Live", null, 9, PatchBundleType.MORPHE, true, listOf(regular, extra))
        val reused = info.copy(uid = 7, patches = listOf(regular, extra.copy(displayName = "Wrong title")))
        val saved = bundle(7, "https://example.test/9").copy(patches = listOf("Regular"))
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)))
        val details = installedAppPatchDetails(app, mapOf(7 to setOf("Regular", "Extra")),
            listOf(remote(7), remote(9)), mapOf(7 to reused, 9 to info), "Default", "Missing")
        assertEquals(9, details.changelogs.single().source.uid)
        assertEquals(setOf("Regular", "Extra", "Applied title"),
            details.changelogs.single().changelogPatchNames("original.app", mapOf(info.uid to info), details.bundles, app.version, app.versionCode))
    }

    @Test fun universalCanonicalCaseFallbackKeepsAppliedOnlyNamesOnTheResolvedRow() {
        val universal = PatchInfo("current-id", null, true, null, null, displayName = "Universal")
        val extra = universal.copy(name = "Extra", displayName = "Applied title")
        val info = PatchBundleInfo.Global("Live", null, 7, PatchBundleType.MORPHE, true, listOf(universal, extra))
        val saved = bundle(7, "https://example.test/7").copy(patches = listOf("current-ID"))
        val app = InstalledApp("renamed.app", "original.app", "1", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)))
        val details = installedAppPatchDetails(app, mapOf(7 to setOf("current-ID", "Extra")),
            listOf(remote(7)), mapOf(7 to info), "Default", "Missing")
        assertEquals(setOf(universal, extra), details.bundles.single().patchInfos.toSet())
        val page = details.changelogs.single()
        assertEquals(setOf("current-ID", "current-id", "Universal", "Extra", "Applied title"),
            page.changelogPatchNames("original.app", mapOf(info.uid to info), details.bundles, app.version, app.versionCode))
        assertEquals(setOf("current-ID", "current-id", "Universal"),
            page.changelogPatchNames("original.app", mapOf(info.uid to info),
                listOf(details.bundles.single().copy(patchInfos = listOf(extra))), app.version, app.versionCode))
    }

    @Test fun caseFallbackRejectsOrdinaryAmbiguousAndAliasOnlyRows() {
        val patch = PatchInfo("current-id", null, true, null, null, displayName = "Universal",
            formerMorpheIds = listOf("former-id"))
        val ordinary = patch.copy(compatiblePackages = persistentListOf(CompatiblePackage("original.app", null)))
        val sibling = patch.copy(name = "CURRENT-ID", displayName = "Sibling")
        val aliases = listOf("current-ID")
        fun reject(key: String, candidate: PatchInfo, vararg others: PatchInfo) {
            val saved = bundle(7, "https://example.test/7").copy(patches = listOf(key))
            val page = appChangelogSources(listOf(remote(7)), listOf(saved), emptyMap()) { _, _ -> false }.single()
            val info = PatchBundleInfo.Global("Live", null, 7, PatchBundleType.MORPHE, true, listOf(candidate) + others)
            val row = AppliedPatchBundleUi(7, "Live", null, listOf(candidate), listOf("Unrelated"), true)
            assertEquals(setOf(key), page.changelogPatchNames("original.app", mapOf(info.uid to info), listOf(row), null, null))
        }
        reject("current-ID", ordinary)
        reject("current-ID", patch, sibling)
        reject("former-ID", patch)
        reject("UNIVERSAL", patch)
        reject("current-ID", patch, patch.copy(name = "One", formerMorpheIds = aliases),
            patch.copy(name = "Two", formerMorpheIds = aliases))
    }

    @Test fun recordedLabelsMatchTheInstalledVersionInsteadOfTheFirstRow() {
        checkInstalledVariant("1", null)
    }

    @Test fun recordedLabelsMatchTheInstalledVersionCodeWithinOneVersion() {
        checkInstalledVariant("2", 100L)
    }

    private fun checkInstalledVariant(otherVersion: String, otherCode: Long?) {
        val pkg = "original.app"
        val key = "variant-key"
        fun variant(title: String, version: String, code: Long?) = PatchInfo(
            key, null, true, persistentListOf(CompatiblePackage(pkg, persistentSetOf(version),
                versionCodes = code?.let { persistentMapOf(version to persistentSetOf(it)) })), null, displayName = title
        )
        val other = variant("Wrong build", otherVersion, otherCode)
        val selected = variant("Right build", "2", otherCode?.let { 200L })
        val saved = bundle(7, "https://example.test/7").copy(patches = listOf(key))
        val app = InstalledApp("renamed.app", pkg, "2", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)), versionCode = 200L)
        for (rows in listOf(listOf(other, selected), listOf(selected, other))) {
            val info = PatchBundleInfo.Global("Live", null, 7, PatchBundleType.MORPHE, true, rows)
            val details = installedAppPatchDetails(app, mapOf(7 to setOf(key)), listOf(remote(7)),
                mapOf(7 to info), "Default", "Missing")
            assertEquals(listOf(selected), details.bundles.single().patchInfos)
            val names = details.changelogs.single().changelogPatchNames(pkg, mapOf(info.uid to info), details.bundles, app.version, app.versionCode)
            val subject = AppChangelogSubject(pkg, emptySet(), names, emptySet())
            val keep = "* **Shared - Right build:** fixed"
            val notes = "$keep\n* **Shared - Wrong build:** unrelated\n* updated `Wrong build`"
            assertEquals(keep, notes.appChangelogMarkdown(subject))
            assertEquals(setOf(key, "Right build"), names)
        }
    }

    @Test fun archiveLastVariantDoesNotOverrideTheInstalledBuildLabel() {
        checkArchiveLabels(remapped = false)
    }

    @Test fun archivedLabelFromReusedUidDoesNotFollowTheRemappedSource() {
        checkArchiveLabels(remapped = true)
    }

    private fun checkArchiveLabels(remapped: Boolean) {
        val pkg = "original.app"
        val key = "Ads [morphe:123]"
        fun variant(label: String, code: Long) = PatchInfo(key, null, true, persistentListOf(
            CompatiblePackage(pkg, persistentSetOf("2"), versionCodes = persistentMapOf("2" to persistentSetOf(code)))
        ), null, displayName = label)
        val selected = variant("Right build", 200L)
        val wrong = variant("Wrong build", 100L)
        val live = PatchBundleInfo.Global("Live", null, 9, PatchBundleType.MORPHE, true, listOf(selected, wrong))
        val reused = live.copy(uid = 7, patches = listOf(variant("Wrong source", 200L)))
        val info = mapOf(7 to reused, 9 to live)
        val uid = if (remapped) 7 else 9
        val record = bundle(uid, "https://example.test/9").copy(patches = listOf(key, "Removed"))
        // AppEntryArchive indexes the original UID and the last metadata row per selection key.
        val archived = info.getValue(record.bundleUid).patches.filter { it.name in record.patches }
            .associate { it.name to PatchProfilePayload.PatchDisplayInfo(it.displayName, it.description) }
        val stale = if (remapped) "Wrong source" else "Wrong build"
        assertEquals(stale, archived.getValue(key).label)
        val saved = record.copy(patchDisplayInfo = archived + ("Removed" to PatchProfilePayload.PatchDisplayInfo("Old title")))
        val app = InstalledApp("renamed.app", pkg, "2", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)), versionCode = 200L)
        val details = installedAppPatchDetails(app, mapOf(uid to record.patches.toSet()), listOf(remote(7), remote(9)),
            info, "Default", "Missing")
        assertEquals(listOf(selected), details.bundles.single().patchInfos)
        val page = details.changelogs.single()
        assertEquals(9, page.source.uid)
        val names = page.changelogPatchNames(pkg, info, details.bundles, app.version, app.versionCode)
        val keep = "* **Shared - Right build:** fixed\n* updated `Old title`"
        val notes = "$keep\n* **Shared - $stale:** unrelated\n* updated `$stale`"
        assertEquals(keep, notes.appChangelogMarkdown(AppChangelogSubject(pkg, emptySet(), names, emptySet())))
        assertEquals(setOf(key, "Right build", "Removed", "Old title"), names)
    }

    @Test fun archivedTitleFromAnotherPackageInTheSameBundleDoesNotMatch() {
        val peer = PatchInfo("K", null, true, persistentListOf(CompatiblePackage("other.app", null)),
            null, displayName = "Peer title")
        val live = PatchBundleInfo.Global("Live", null, 7, PatchBundleType.MORPHE, true, listOf(peer))
        val info = mapOf(7 to live)
        val record = bundle(7, "https://example.test/7").copy(patches = listOf("K", "Removed"))
        // AppEntryArchive looks up the key without checking the package.
        val archived = live.patches.filter { it.name in record.patches }
            .associate { it.name to PatchProfilePayload.PatchDisplayInfo(it.displayName, it.description) }
        assertEquals("Peer title", archived.getValue("K").label)
        val saved = record.copy(patchDisplayInfo = archived + ("Removed" to PatchProfilePayload.PatchDisplayInfo("Old title")))
        val app = InstalledApp("renamed.app", "original.app", "2", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)), versionCode = 200L)
        val details = installedAppPatchDetails(app, mapOf(7 to saved.patches.toSet()), listOf(remote(7)),
            info, "Default", "Missing")
        assertEquals(listOf("K", "Removed"), details.bundles.single().fallbackNames)
        val page = details.changelogs.single()
        val names = page.changelogPatchNames("original.app", info, details.bundles, app.version, app.versionCode)
        val keep = "* updated `Old title`"
        val notes = "$keep\n* updated `Peer title`"
        assertEquals(keep, notes.appChangelogMarkdown(AppChangelogSubject("original.app", emptySet(), names, emptySet())))
        assertEquals(setOf("K", "Removed", "Old title"), names)
        val different = live.copy(patches = listOf(peer.copy(displayName = "Different title")))
        assertEquals(names + "Peer title", page.changelogPatchNames("original.app", mapOf(7 to different),
            details.bundles, app.version, app.versionCode))
    }

    @Test fun droppedKeyRejectsOnlyTheArchiveLabelBorrowedFromTheReusedSlot() {
        val borrowed = PatchInfo("K", null, true, null, null, displayName = "Borrowed title")
        val reused = PatchBundleInfo.Global("Reused", null, 7, PatchBundleType.MORPHE, true,
            listOf(borrowed, borrowed.copy(name = "Other", displayName = "Old title")))
        val live = reused.copy(name = "Moved", uid = 9, patches = emptyList())
        val info = mapOf(7 to reused, 9 to live)
        val saved = bundle(7, "https://example.test/9").copy(patches = listOf("K", "Removed"),
            patchDisplayInfo = mapOf(
                "K" to PatchProfilePayload.PatchDisplayInfo(borrowed.displayName),
                "Removed" to PatchProfilePayload.PatchDisplayInfo("Old title"),
            ))
        val app = InstalledApp("renamed.app", "original.app", "2", InstallType.SAVED, 0,
            selectionPayload = PatchProfilePayload(listOf(saved)), versionCode = 200L)
        val details = installedAppPatchDetails(app, mapOf(7 to saved.patches.toSet()), listOf(remote(7), remote(9)),
            info, "Default", "Missing")
        val page = details.changelogs.single()
        assertEquals(9, page.source.uid)
        assertEquals(listOf("K", "Removed"), details.bundles.single().fallbackNames)
        val names = page.changelogPatchNames("original.app", info, details.bundles, app.version, app.versionCode)
        val keep = "* updated `Old title`\n* **Shared - K:** fixed"
        val notes = "$keep\n* updated `Borrowed title`\n* **Shared - Borrowed title:** wrong"
        assertEquals(keep, notes.appChangelogMarkdown(AppChangelogSubject("original.app", emptySet(), names, emptySet())))
        assertEquals(setOf("K", "Removed", "Old title"), names)
        val different = reused.copy(patches = listOf(borrowed.copy(displayName = "Different title")))
        assertEquals(names + "Borrowed title", page.changelogPatchNames("original.app", info + (7 to different),
            details.bundles, app.version, app.versionCode))
    }
}
