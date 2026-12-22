package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.data.room.bundles.Source
import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.batch.BatchConfiguration
import app.universal.patch.manager.domain.bundles.ExternalBundleMetadata
import app.universal.patch.manager.domain.bundles.ExternalBundleMetadataStore
import app.universal.patch.manager.domain.bundles.ExternalGraphqlPatchBundle
import app.universal.patch.manager.network.service.withBundleExportAliases
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.bundles.LocalPatchBundle
import app.universal.patch.manager.domain.bundles.discoveryRegistryMigration
import app.universal.patch.manager.domain.bundles.legacyDiscoveryEndpoint
import app.universal.patch.manager.domain.bundles.retainRecordedRemoteOrigins
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.patcher.worker.forOutputWithoutRevisionRecord
import app.universal.patch.manager.ui.viewmodel.BundleSourceType
import app.universal.patch.manager.ui.viewmodel.EverythingExportFile
import app.universal.patch.manager.ui.viewmodel.ManagerSettingsExportFile
import app.universal.patch.manager.ui.viewmodel.PatchBundleExportFile
import app.universal.patch.manager.ui.viewmodel.PatchBundleSnapshot
import app.universal.patch.manager.ui.viewmodel.PatchProfileExportFile
import app.universal.patch.manager.ui.viewmodel.PatchSelectionExportFile
import app.universal.patch.manager.ui.viewmodel.profileBundleRow
import app.universal.patch.manager.ui.viewmodel.profileOptionDisplays
import app.universal.patch.manager.ui.viewmodel.profilePatchLabels
import app.universal.patch.manager.ui.viewmodel.replaceProfileBundle
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PatchProfileMapperTest {
    @Test
    fun `profile labels do not merge same-name variants or change option keys`() {
        val phone = "Ads [morphe:${"a".repeat(32)}]"
        val tv = "Ads [morphe:${"b".repeat(32)}]"
        val rows = listOf(phone, tv).map { key ->
            mapOf("name" to "Ads", "selectionId" to key, "displayName" to "Hide ads")
        }
        val scoped = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, rows).patches).forPackage("test.app", null)
        val saved = PatchProfilePayload.Bundle(1, listOf(phone, tv),
            mapOf(phone to mapOf("color" to Option.SerializedValue.fromValue("blue")),
                tv to mapOf("color" to Option.SerializedValue.fromValue("red"))),
            patchDisplayInfo = mapOf(tv to PatchProfilePayload.PatchDisplayInfo("Saved TV title")))
        val labels = saved.profilePatchLabels(scoped)
        assertEquals(mapOf(phone to "Hide ads", tv to "Hide ads"), labels)
        assertEquals(mapOf(phone to "Ads", tv to "Saved TV title"), saved.profilePatchLabels(null))
        assertEquals(listOf("blue", "red").map { Option.SerializedValue.fromValue(it) },
            labels.keys.map { saved.options.getValue(it).getValue("color") })
    }

    @Test
    fun `profile options follow current Morphe metadata without changing the saved patch key`() {
        val current = "Ads [morphe:${"a".repeat(32)}]"
        val former = "Ads [morphe:${"b".repeat(32)}]"
        val row = mapOf(
            "name" to "Ads", "selectionId" to current, "formerSelectionIds" to listOf(former),
            "options" to listOf(mapOf(
                "key" to "color", "title" to "Ad color", "type" to "kotlin.String", "default" to "blue",
                "presets" to mapOf("Ocean" to "blue", "Cherry" to "red"),
            )),
        )
        val global = PatchBundleInfo.Global("Bundle", null, 10, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, listOf(row)).patches)
        val scoped = global.forPackage("test.app", null)
        val other = global.patches.single().copy(name = "tv-id")
        val ambiguous = global.copy(patches = global.patches + other).forPackage("test.app", null)
        val cached = mapOf("color" to PatchProfilePayload.OptionDisplayInfo("Old title", "Old value"))
        for (key in listOf("Ads", former)) {
            val saved = bundle(10, patches = listOf(key))
            val defaults = saved.profileOptionDisplays(scoped)
            assertEquals(setOf(key), defaults.keys)
            assertEquals("Ad color", defaults.getValue(key).single().label)
            assertEquals("Ocean", defaults.getValue(key).single().displayValue)

            val edited = saved.copy(options = mapOf(
                key to mapOf("color" to Option.SerializedValue.fromValue("blue")),
                current to mapOf("color" to Option.SerializedValue.fromValue("red")),
            ), optionDisplayInfo = mapOf(current to cached))
            val config = PatchProfilePayload(listOf(edited)).toConfiguration(mapOf(10 to scoped), emptyMap())
            val details = edited.profileOptionDisplays(scoped, config.options.getValue(10))
            assertEquals(setOf(key), details.keys)
            assertEquals("Cherry", details.getValue(key).single().displayValue)
            assertEquals(emptyMap(), saved.profileOptionDisplays(ambiguous))
            val offline = saved.copy(optionDisplayInfo = mapOf(key to cached))
            for (info in listOf(null, ambiguous)) {
                val fallback = offline.profileOptionDisplays(info).getValue(key).single()
                assertEquals("Old title", fallback.label)
                assertEquals("Old value", fallback.displayValue)
            }
        }
        val imported = "  ${current.uppercase()}  "
        val details = bundle(10, patches = listOf(imported)).profileOptionDisplays(scoped)
        assertEquals("Ocean", details.getValue(imported).single().displayValue)

        val original = global.patches.single().copy(name = "Theme", legacyMorpheName = null, formerMorpheIds = emptyList())
        val variants = global.copy(patches = listOf(original, original.copy(name = "theme"))).forPackage("test.app", null)
        val separate = bundle(10, patches = listOf("Theme", "theme")).copy(
            options = mapOf("theme" to mapOf("color" to Option.SerializedValue.fromValue("red"))))
        val displays = separate.profileOptionDisplays(variants)
        assertEquals("Ocean", displays.getValue("Theme").single().displayValue)
        assertEquals("Cherry", displays.getValue("theme").single().displayValue)
        assertEquals(emptyMap(), bundle(10, patches = listOf("THEME")).profileOptionDisplays(variants))
    }

    @Test
    fun `remote payload selection resolves a replaced bundle uid by endpoint`() {
        val sourceDirectory = Files.createTempDirectory("remote-bundle-source").toFile()
        try {
            val source = JsonPatchBundle(
                name = "Example bundle",
                uid = 200,
                displayName = null,
                createdAt = null,
                updatedAt = null,
                installedVersionSignature = null,
                error = null,
                directory = sourceDirectory,
                endpoint = "https://example.com/patches/",
                autoUpdate = false,
                searchUpdate = true,
                lastNotifiedVersion = null,
                enabled = true
            )
            val payload = PatchProfilePayload(
                bundles = listOf(
                    bundle(uid = 100, endpoint = "https://example.com/patches", patches = listOf("One")),
                    bundle(uid = 101, endpoint = "https://example.com/patches/", patches = listOf("Two"))
                )
            )

            val (remappedPayload, selection) = payload.remapAndExtractSelection(listOf(source), emptyMap())
            val merged = mapOf(100 to setOf("Stored only")).mergeWithRemappedSelection(
                originalPayload = payload,
                remappedPayload = remappedPayload,
                remappedSelection = selection,
                sources = listOf(source)
            )

            assertEquals(mapOf(200 to setOf("One", "Two")), selection)
            assertEquals(mapOf(200 to setOf("One", "Two", "Stored only")), merged)

            val schema = listOf("label", "size").map { mapOf("key" to it, "type" to "kotlin.String") }
            val rows = listOf(
                mapOf("name" to "One", "selectionId" to "one-current", "options" to schema),
                mapOf("name" to "Two")
            )
            val info = PatchBundleInfo.Global("Bundle", null, 200, PatchBundleType.MORPHE, true,
                BundleMetadata(PatchBundleType.MORPHE, rows).patches).forPackage("test.app", null)
            val first = payload.bundles[0].copy(options = mapOf("One" to mapOf(
                "label" to Option.SerializedValue.fromValue("old"), "size" to Option.SerializedValue.fromValue("large"))))
            val second = payload.bundles[1].copy(options = mapOf("one-current" to mapOf("label" to Option.SerializedValue.fromValue(null))))
            for (entries in listOf(listOf(first, second), listOf(second, first))) {
                val config = PatchProfilePayload(entries).toConfiguration(mapOf(200 to info), mapOf(200 to source))
                assertEquals(mapOf(200 to setOf("one-current", "Two")), config.selection)
                assertEquals(mapOf(200 to mapOf("one-current" to mapOf("label" to null, "size" to "large"))), config.options)
            }
        } finally {
            sourceDirectory.deleteRecursively()
        }
    }

    @Test
    fun `renamed local source matches legacy Morphe keys without choosing a variant`() {
        val dir = Files.createTempDirectory("profile-morphe-signature").toFile()
        try {
            val source = LocalPatchBundle("Renamed", 20, null, null, null, null, dir, true)
            val rows = listOf("MOBILE", "TV").map { build -> mapOf(
                "name" to "Ads", "selectionId" to build, "formerSelectionIds" to listOf("old-$build"),
                "compatiblePackages" to listOf(mapOf("packageName" to "test.app", "formFactor" to build)),
                "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String")),
            ) }
            val global = PatchBundleInfo.Global("Renamed", null, 20, PatchBundleType.MORPHE, true,
                BundleMetadata(PatchBundleType.MORPHE, rows).patches)
            val signatures = mapOf(20 to global).toSignatureMap()
            assertEquals(setOf("ads", "mobile", "tv", "old-mobile", "old-tv"), signatures.getValue(20).acceptedKeys)
            for (key in listOf("Ads", "old-TV", "TV")) {
                val payload = PatchProfilePayload(listOf(bundle(10, patches = listOf(key)).copy(
                    options = mapOf(key to mapOf("color" to Option.SerializedValue.fromValue("blue"))))))
                val remapped = payload.remapLocalBundles(listOf(source), signatures)
                assertEquals(20, remapped.bundles.single().bundleUid)
                assertEquals(listOf(key), remapped.bundles.single().patches)
                if (key != "TV") {
                    val other = LocalPatchBundle("Different", 30, null, null, null, null, dir, true)
                    val both = signatures + (30 to signatures.getValue(20))
                    assertEquals(10, payload.remapLocalBundles(listOf(source, other), both).bundles.single().bundleUid)
                }
                val tv = global.forPackage("test.app", null, apkFormFactor = "TV")
                val config = remapped.toConfiguration(mapOf(20 to tv), mapOf(20 to source))
                assertEquals(setOf("TV"), config.selection.getValue(20))
                assertEquals(mapOf("TV" to mapOf("color" to "blue")), config.options.getValue(20))
                if (key == "Ads") {
                    val unknown = global.forPackage("test.app", null)
                    assertEquals(emptySet(), unknown.resolveStoredSelection(setOf(key)))
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stored selection follows a local payload uid remap without duplicating bundles`() {
        val originalPayload = PatchProfilePayload(
            bundles = listOf(bundle(uid = 10, patches = listOf("One")))
        )
        val remappedPayload = PatchProfilePayload(
            bundles = listOf(bundle(uid = 20, patches = listOf("One")))
        )

        val merged = mapOf(10 to setOf("One", "Stored only")).mergeWithRemappedSelection(
            originalPayload = originalPayload,
            remappedPayload = remappedPayload,
            remappedSelection = mapOf(20 to setOf("One", "Payload only")),
            sources = emptyList()
        )

        assertEquals(
            mapOf(20 to setOf("One", "Stored only", "Payload only")),
            merged
        )
    }

    @Test
    fun `profile options use the compatible row for a duplicate patch key`() {
        val compatible = PatchInfo.fromMorpheMetadata(
            mapOf("name" to "One", "options" to listOf(mapOf("key" to "label", "type" to "kotlin.String")))
        )
        val incompatible = compatible.copy(options = null)
        val info = PatchBundleInfo.Scoped(
            "Bundle", null, 10, PatchBundleType.MORPHE, true,
            listOf(compatible, incompatible), listOf(compatible), listOf(incompatible), emptyList()
        )
        val payload = PatchProfilePayload(
            bundles = listOf(
                bundle(uid = 10, patches = listOf("One")).copy(
                    options = mapOf("One" to mapOf("label" to Option.SerializedValue.fromValue("Saved")))
                )
            )
        )

        val config = payload.toConfiguration(mapOf(10 to info), emptyMap())

        assertEquals(mapOf(10 to mapOf("One" to mapOf("label" to "Saved"))), config.options)
        assertEquals(emptySet(), config.changedBundles)
    }

    @Test
    fun `editing another patch preserves ambiguous options until a build is known`() {
        fun row(id: String, factor: String) = mapOf(
            "name" to "Ads", "selectionId" to id,
            "compatiblePackages" to listOf(mapOf("packageName" to "test.app", "formFactor" to factor)),
            "options" to listOf("color", "size").map { mapOf("key" to it, "type" to "kotlin.String") }
        )
        val metadata = BundleMetadata(PatchBundleType.MORPHE,
            listOf(row("phone-id", "MOBILE"), row("tv-id", "TV")))
        val global = PatchBundleInfo.Global("Bundle", null, 10, PatchBundleType.MORPHE, true, metadata.patches)
        val stored = mapOf("Ads" to mapOf("color" to Option.SerializedValue.fromValue("blue"),
            "size" to Option.SerializedValue.fromValue("large")))
        val unknown = global.forPackage("test.app", null)
        val pending = PatchProfilePayload(listOf(bundle(10, patches = emptyList()).copy(options = stored)))
            .toConfiguration(mapOf(10 to unknown), emptyMap())
        assertEquals(stored.keys, unknown.unresolvedMorpheOptionKeys)
        assertEquals(emptyMap(), pending.options)

        val tv = global.forPackage("test.app", null, apkFormFactor = "TV")
        val restored = requireNotNull(pending.pendingOptions).toConfiguration(mapOf(10 to tv), emptyMap())
        val edited = mapOf("Other" to mapOf("label" to "new"), "tv-id" to mapOf("color" to null))
        assertEquals(setOf("phone-id"), tv.unresolvedMorpheOptionKeys)
        assertEquals(mapOf(10 to (edited + ("tv-id" to mapOf("color" to null, "size" to "large")))),
            restored.applyRestoredOptionsTo(mapOf(10 to edited)))

        // The navigation handoff carries serialized values, not a guess at a phone/TV option type.
        val json = kotlinx.serialization.json.Json
        val handoff = json.decodeFromString<PatchProfilePayload>(json.encodeToString(requireNotNull(pending.pendingOptions)))
        val unavailable = bundle(20, patches = emptyList()).copy(options = stored)
        val twoSources = handoff.copy(bundles = handoff.bundles + unavailable)
        val visible = twoSources.restoreVisibleOptions(mapOf(10 to tv))
        assertEquals(restored.options, visible.options)
        assertEquals(listOf(unavailable), visible.pendingOptions?.bundles)
        val reenabled = requireNotNull(visible.pendingOptions).restoreVisibleOptions(mapOf(20 to tv.copy(uid = 20)))
        assertEquals(mapOf(20 to restored.options.getValue(10)), reenabled.options)
        assertEquals(null, reenabled.pendingOptions)

        val current = mapOf(10 to edited)
        val selection = mapOf(10 to setOf("tv-id"))
        assertEquals(current, handoff.resolveDeferredRunOptions(current, selection, mapOf(10 to unknown)))
        assertEquals(current, handoff.resolveDeferredRunOptions(current, mapOf(10 to setOf("Other")), mapOf(10 to tv)))
        assertEquals(restored.applyRestoredOptionsTo(current), handoff.resolveDeferredRunOptions(current, selection, mapOf(10 to tv)))
    }

    @Test
    fun `worker preflight merges deferred and typed options before replacing former ids`() {
        val schema = listOf("color", "mode", "size").map { mapOf("key" to it, "type" to "kotlin.String") }
        val rows = listOf(mapOf("name" to "Ads", "selectionId" to "tv-id", "options" to schema))
        val info = PatchBundleInfo.Global("Bundle", null, 10, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, rows).patches).forPackage("test.app", null)
        val deferred = PatchProfilePayload(listOf(bundle(10, patches = emptyList()).copy(options = mapOf(
            "tv-id" to mapOf("color" to Option.SerializedValue.fromValue(null)),
            "Ads" to mapOf("mode" to Option.SerializedValue.fromValue("legacy"))
        ))))
        val raw = mapOf(10 to mapOf("Ads" to mapOf("color" to "red", "size" to "large"),
            "tv-id" to mapOf("mode" to "edited")))
        assertEquals(mapOf(10 to mapOf("tv-id" to mapOf("color" to null, "mode" to "edited", "size" to "large"))),
            deferred.resolveWorkerOptions(raw, mapOf(10 to setOf("tv-id")), mapOf(10 to info)))
    }

    private fun discoveryRegistryUrl(repo: String = "crimera/piko", prerelease: Boolean? = false) =
        requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
            ExternalBundlesEndpoints.REGISTRY_HOST, "https://github.com/$repo", prerelease
        ))

    @Test fun legacyDiscoveryMigrationPreservesProfilesAndSavedAppSelections() {
        val dir = Files.createTempDirectory("profile-discovery").toFile()
        try {
            val old = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/crimera/piko/latest"
            val saved = bundle(10, old, listOf("Ads")).copy(options = mapOf("Ads" to
                mapOf("color" to Option.SerializedValue.fromValue("blue"))))
            val payload = PatchProfilePayload(listOf(saved))
            val endpoint = Source.from(discoveryRegistryUrl()).toString()
            val patch = PatchInfo.fromMorpheMetadata(mapOf("name" to "Ads", "options" to
                listOf(mapOf("key" to "color", "type" to "kotlin.String"))))
            for (uid in listOf(10, 20)) {
                val source = JsonPatchBundle("Remote", uid, null, null, null, null, null,
                    dir, endpoint, false, true, null, true)
                val sources = mapOf(uid to source)
                val global = mapOf(uid to PatchBundleInfo.Global("Bundle", null, uid,
                    PatchBundleType.MORPHE, true, listOf(patch)))
                val scoped = global.mapValues { it.value.forPackage("test.app", null) }
                assertEquals(ProfileLaunchAvailability(1, true), payload.launchAvailability(sources, scoped, global))
                val (recorded, applied) = payload.resolveSavedSelection(
                    mapOf(10 to setOf("Stored")), listOf(source), emptyMap())
                assertEquals(saved.copy(bundleUid = uid), recorded.bundles.single())
                assertEquals(mapOf(uid to setOf("Ads", "Stored")), applied)
                for (snapshot in listOf(payload, recorded)) {
                    val config = snapshot.toConfiguration(scoped, sources)
                    assertEquals(emptySet(), config.missingBundles)
                    assertEquals(mapOf(uid to setOf("Ads")), config.selection)
                    assertEquals(mapOf(uid to mapOf("Ads" to mapOf("color" to "blue"))), config.options)
                }
            }
        } finally { dir.deleteRecursively() }
    }

    private fun gitLabMetadata(prerelease: Boolean?) = ExternalBundleMetadata(
        bundleId = 42, version = "v1", downloadUrl = "https://example.test/piko.rvp",
        apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, sourceUrl = "https://gitlab.com/crimera/piko",
        isPrerelease = prerelease
    )

    @Test fun verifiedGitLabDiscoveryPathsPreserveAppAndProfileSelectionsAndOptions() {
        val dir = Files.createTempDirectory("profile-discovery-path").toFile()
        val store = ExternalBundleMetadataStore
        try {
            val patch = PatchInfo.fromMorpheMetadata(mapOf("name" to "Ads", "options" to
                listOf(mapOf("key" to "color", "type" to "kotlin.String"))))
            val v2 = "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v2/bundle/crimera/piko/latest"
            for ((old, channel) in listOf(
                "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/crimera/piko/latest" to false,
                "$v2?channel=prerelease" to true, "$v2?channel=any" to null
            )) {
                val saved = bundle(10, old, listOf("Ads")).copy(options = mapOf("Ads" to
                    mapOf("color" to Option.SerializedValue.fromValue("blue"))))
                val payload = PatchProfilePayload(listOf(saved))
                val metadata = gitLabMetadata(channel)
                val migration = requireNotNull(discoveryRegistryMigration(
                    requireNotNull(legacyDiscoveryEndpoint(old)), metadata.sourceUrl))
                assertEquals(metadata.sourceUrl, migration.sourceUrl)
                val target = Source.from(migration.endpoint).toString()
                store.writeMigration(dir, metadata, 10, old, target)
                store.write(dir, metadata.copy(bundleId = 101, version = "v2"))
                val gitLab = ExternalGraphqlPatchBundle("Remote", 10, null, null, null, null, null,
                    dir, target, false, true, null, true, requireNotNull(store.read(dir)))
                val gitHub = JsonPatchBundle("Remote", 20, null, null, null, null, null,
                    dir.resolve("github"), discoveryRegistryUrl(prerelease = channel), false, true, null, true)
                for (remotes in listOf(listOf(gitLab), listOf(gitHub, gitLab))) {
                    val sources = remotes.associateBy { it.uid }
                    val global = sources.mapValues { (uid, _) -> PatchBundleInfo.Global("Bundle", null, uid,
                        PatchBundleType.MORPHE, true, listOf(patch)) }
                    val scoped = global.mapValues { it.value.forPackage("test.app", null) }
                    assertEquals(10, ProfileSourceIndex(sources).resolveForEdit(saved))
                    val (recorded, applied) = payload.resolveSavedSelection(
                        mapOf(10 to setOf("Stored")), remotes, emptyMap())
                    assertEquals(saved, recorded.bundles.single())
                    assertEquals(mapOf(10 to setOf("Ads", "Stored")), applied)
                    for (snapshot in listOf(payload, recorded)) {
                        val config = snapshot.toConfiguration(scoped, sources)
                        assertEquals(emptySet(), config.missingBundles)
                        assertEquals(mapOf(10 to setOf("Ads")), config.selection)
                        assertEquals(mapOf(10 to mapOf("Ads" to mapOf("color" to "blue"))), config.options)
                    }
                }
            }
        } finally {
            store.clear(dir)
            dir.deleteRecursively()
        }
    }

    @Test fun switchingGitLabChannelsDoesNotMoveLegacySelectionsOrOptionsToGitHub() {
        val dir = Files.createTempDirectory("profile-discovery-channel").toFile()
        val store = ExternalBundleMetadataStore
        try {
            val stable = gitLabMetadata(false)
            fun endpoint(prerelease: Boolean) = Source.from(requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
                ExternalBundlesEndpoints.REGISTRY_HOST, requireNotNull(stable.sourceUrl), prerelease))).toString()
            fun reload(prerelease: Boolean): ExternalGraphqlPatchBundle {
                store.write(dir, gitLabMetadata(prerelease))
                val file = dir.resolve("external_bundle.json")
                val persisted = file.readBytes()
                store.clear(dir)
                file.writeBytes(persisted)
                return ExternalGraphqlPatchBundle("GitLab", 10, null, null, null, null, null,
                    dir, endpoint(prerelease), false, true, null, true, requireNotNull(store.read(dir)))
            }
            val gitHub = JsonPatchBundle("GitHub", 20, null, null, null, null, null,
                dir.resolve("github"), discoveryRegistryUrl(), false, true, null, true)
            val patch = PatchInfo.fromMorpheMetadata(mapOf("name" to "Ads", "options" to
                listOf(mapOf("key" to "color", "type" to "kotlin.String"))))
            val scoped = listOf(10, 20).associateWith { uid ->
                PatchBundleInfo.Global("Bundle", null, uid, PatchBundleType.MORPHE, true, listOf(patch))
                    .forPackage("test.app", null)
            }
            for (old in listOf(
                "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/crimera/piko/latest",
                "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v2/bundle/crimera/piko/latest?channel=stable"
            )) {
                val saved = bundle(10, old, listOf("Ads")).copy(options = mapOf("Ads" to
                    mapOf("color" to Option.SerializedValue.fromValue("blue"))))
                val payload = PatchProfilePayload(listOf(saved))
                store.writeMigration(dir, stable, 10, old, endpoint(false))
                val changed = mapOf(10 to reload(true), 20 to gitHub)
                assertEquals(null, ProfileSourceIndex(changed).resolveForEdit(saved))
                val (recorded, applied) = payload.resolveSavedSelection(
                    mapOf(10 to setOf("Stored")), changed.values.toList(), emptyMap())
                assertEquals(saved, recorded.bundles.single())
                assertEquals(emptyMap(), applied)
                val missing = payload.toConfiguration(scoped, changed)
                assertEquals(setOf(10), missing.missingBundles)
                assertEquals(emptyMap(), missing.selection)
                assertEquals(emptyMap(), missing.options)

                val restored = mapOf(10 to reload(false), 20 to gitHub)
                val config = recorded.toConfiguration(scoped, restored)
                assertEquals(mapOf(10 to setOf("Ads")), config.selection)
                assertEquals(mapOf(10 to mapOf("Ads" to mapOf("color" to "blue"))), config.options)
            }
        } finally {
            store.clear(dir)
            dir.deleteRecursively()
        }
    }

    @Test fun profileExportRemovesOldGitLabCredentialsEvenIfTheSourceIsMissing() {
        val raw = "https://git.example/group/repo/-/raw/v1/patches.json?ref_type=tags"
        val row = bundle(3, "$raw&signature=temporary", listOf("Ads"))
        val exported = ProfileSourceIndex(emptyMap()).forExport(PatchProfilePayload(listOf(row)))
        assertEquals(row.copy(sourceEndpoint = raw), exported.bundles.single())
    }

    @Test fun reopeningProfileAfterCleanSourceRemovalKeepsTheSignedSiblingSeparate() {
        val dir = Files.createTempDirectory("profile-literal-siblings").toFile()
        try {
            val raw = "https://git.example/team/repo/-/raw/main/patches.json"
            fun remote(uid: Int, url: String) = JsonPatchBundle("Remote", uid, null, null, null, null, null,
                dir.resolve("source-$uid"), url, false, true, null, true)
            val signed = remote(41, "$raw?signature=old")
            val clean = remote(42, raw)
            fun row(uid: Int, url: String, color: String, vararg patches: String) =
                bundle(uid, url, patches.toList()).copy(options = mapOf("Ads" to
                    mapOf("color" to Option.SerializedValue.fromValue(color))))
            val first = row(10, signed.endpoint, "blue", "Ads")
            val second = row(11, clean.endpoint, "red", "Ads", "Other")
            val info = PatchBundleInfo.Global("Bundle", null, signed.uid, PatchBundleType.MORPHE, true,
                BundleMetadata(PatchBundleType.MORPHE, listOf(mapOf("name" to "Ads", "options" to
                    listOf(mapOf("key" to "color", "type" to "kotlin.String"))), mapOf("name" to "Other")))
                    .patches).forPackage("test.app", null)
            for (rows in listOf(listOf(first, second), listOf(second, first))) {
                val imported = PatchProfilePayload(rows).remapLocalBundles(listOf(signed, clean))
                val stored = Json.decodeFromString<PatchProfilePayload>(Json.encodeToString(imported))
                assertEquals(rows.map { if (it == first) 41 else 42 }, stored.bundles.map { it.bundleUid })
                val remaining = listOf(signed)
                val reopened = stored.remapLocalBundles(remaining)
                assertEquals(stored, reopened)
                val config = reopened.toConfiguration(mapOf(41 to info), mapOf(41 to signed))
                assertEquals(setOf(42), config.missingBundles)
                assertEquals(mapOf(41 to setOf("Ads")), config.selection)
                assertEquals(mapOf(41 to mapOf("Ads" to mapOf("color" to "blue"))), config.options)
                val selection = mapOf(41 to setOf("Ads"), 42 to setOf("Ads", "Other"))
                val (saved, applied) = stored.resolveSavedSelection(selection, remaining, emptyMap())
                assertEquals(stored, saved)
                assertEquals(setOf("Ads"), applied[41])
                val (live, fallback) = stored.resolveBatchSourceRows(selection, remaining, emptyMap())
                assertEquals(listOf(first.copy(bundleUid = 41)), live.bundles)
                assertEquals(mapOf(41 to setOf("Ads")), fallback)
                val batch = BatchConfiguration(selection, restoredRequest = stored).forCurrentSources(mapOf(41 to signed))
                assertEquals(fallback, batch.selection)
                assertEquals(mapOf(42 to setOf("Ads", "Other")), batch.missingSources)
                val index = ProfileSourceIndex(mapOf(41 to signed))
                val missing = reopened.bundles.mapIndexed(index::profileBundleRow).single { !it.isAvailable }
                assertEquals(42, missing.uid)
                val target = remote(43, "https://other.example/replacement.json")
                val repaired = requireNotNull(reopened.replaceProfileBundle(missing, target, remaining + target))
                assertEquals(43, repaired.bundles[missing.index].bundleUid)
                assertEquals(reopened.bundles.map { it.options }, repaired.bundles.map { it.options })
                val displaced = stored.recordedSourceRows(remaining + remote(42, "https://other.example/list.json"))
                assertEquals(listOf(second.copy(bundleUid = 42)), displaced.displaced)
                assertEquals(first.copy(bundleUid = 41), displaced.byId[41])
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun exportedGitLabProfileFindsOnlyAnUnambiguousInstalledSource() {
        val dir = Files.createTempDirectory("profile-gitlab-export").toFile()
        try {
            val raw = "https://git.example/group/repo/-/raw/v1/patches.json?ref_type=tags"
            fun remote(uid: Int, url: String) = JsonPatchBundle("Remote", uid, null, null, null, null, null,
                dir.resolve("source-$uid"), url, false, true, null, true)
            val installed = remote(3, "$raw&signature=temporary")
            val index = ProfileSourceIndex(mapOf(3 to installed))
            val original = bundle(3, installed.endpoint, listOf("Ads"))
            val saved = index.forExport(PatchProfilePayload(listOf(original))).bundles.single()
            assertEquals(raw, saved.sourceEndpoint)
            val aliases = mapOf(installed.endpoint to installed).withBundleExportAliases()
            for (uid in listOf(3, 77)) {
                val payload = PatchProfilePayload(listOf(saved.copy(bundleUid = uid)))
                val bound = payload.bindImportedBundleAliases(aliases).remapLocalBundles(listOf(installed))
                assertEquals(original, bound.bundles.single())
                assertEquals(3, index.sourceFor(bound.bundles.single())?.uid)
                assertEquals(saved, index.forExport(bound).bundles.single())
                val replacement = remote(5, raw)
                assertEquals(bound, bound.remapLocalBundles(listOf(replacement)))
                assertEquals(null, ProfileSourceIndex(mapOf(5 to replacement)).sourceFor(bound.bundles.single()))
            }
            assertEquals(null, index.sourceFor(saved.copy(sourceEndpoint = raw.replace("tags", "heads"))))
            val sibling = remote(4, "$raw&signature=other")
            val both = ProfileSourceIndex(mapOf(3 to installed, 4 to sibling))
            assertEquals(null, both.sourceFor(saved))
            assertEquals(3, both.sourceFor(original)?.uid)
            val exact = ProfileSourceIndex(mapOf(5 to remote(5, raw), 3 to installed))
            assertEquals(5, exact.sourceFor(saved)?.uid)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun exportedMigrationKeepsTheVerifiedHostWhenEverythingReassignsBundleIds() {
        val dir = Files.createTempDirectory("profile-discovery-export").toFile()
        val store = ExternalBundleMetadataStore
        try {
            val metadata = gitLabMetadata(false)
            val target = Source.from(requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
                ExternalBundlesEndpoints.REGISTRY_HOST, requireNotNull(metadata.sourceUrl), false))).toString()
            fun remote(uid: Int, url: String) = JsonPatchBundle("Remote", uid, null, null, null, null, null,
                dir.resolve("restored-$uid"), url, false, true, null, true)
            val patch = PatchInfo.fromMorpheMetadata(mapOf("name" to "Ads", "options" to
                listOf(mapOf("key" to "color", "type" to "kotlin.String"))))
            val scoped = listOf(10, 30).associateWith { uid ->
                PatchBundleInfo.Global("Remote", null, uid, PatchBundleType.MORPHE, true, listOf(patch))
                    .forPackage("test.app", null)
            }
            for (old in listOf(
                "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/crimera/piko/latest",
                "https://${ExternalBundlesEndpoints.DEV_HOST}/api/v2/bundle/crimera/piko/latest?channel=stable",
                "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/42"
            )) {
                val saved = bundle(10, old, listOf("Ads")).copy(options = mapOf("Ads" to
                    mapOf("color" to Option.SerializedValue.fromValue("blue"))))
                val payload = PatchProfilePayload(listOf(saved))
                store.writeMigration(dir, metadata, 10, old, target)
                val original = ExternalGraphqlPatchBundle("GitLab", 10, null, null, null, null, null,
                    dir, target, false, true, null, true, requireNotNull(store.read(dir)))
                val exported = ProfileSourceIndex(mapOf(10 to original)).forExport(payload)
                assertEquals(saved.copy(sourceEndpoint = target), exported.bundles.single())
                val profiles = PatchProfileExportFile(listOf(PatchProfileExportEntry("Saved", "test.app", null,
                    createdAt = null, payload = exported)))
                val backup = EverythingExportFile(
                    patchBundles = PatchBundleExportFile(listOf(PatchBundleSnapshot(discoveryRegistryUrl(), "GitHub"),
                        PatchBundleSnapshot(target, "GitLab"))),
                    patchProfiles = profiles,
                    managerSettings = ManagerSettingsExportFile(settings = PreferencesManager.SettingsSnapshot()),
                    patchSelection = PatchSelectionExportFile(bundles = emptyList())
                )
                store.clear(dir)
                val decoded = Json.decodeFromString<EverythingExportFile>(Json.encodeToString(backup))
                val sources = decoded.patchBundles.bundles.zip(listOf(10, 30)).associate { (row, uid) ->
                    uid to remote(uid, row.endpoint)
                }
                for (file in listOf(decoded.patchProfiles, Json.decodeFromString<PatchProfileExportFile>(Json.encodeToString(profiles)))) {
                    val restored = file.profiles.single().payload.remapLocalBundles(sources.values.toList())
                    assertEquals(saved.copy(bundleUid = 30, sourceEndpoint = target), restored.bundles.single())
                    val config = restored.toConfiguration(scoped, sources)
                    assertEquals(mapOf(30 to setOf("Ads")), config.selection)
                    assertEquals(mapOf(30 to mapOf("Ads" to mapOf("color" to "blue"))), config.options)
                }
                assertEquals(payload, ProfileSourceIndex(mapOf(10 to original)).forExport(payload))
                assertEquals(null, ProfileSourceIndex(sources).sourceFor(saved))
                assertEquals(null, ProfileSourceIndex(sources).sourceFor(saved.copy(bundleUid = 90)))
                assertEquals(emptyMap(), payload.toConfiguration(scoped, sources).options)
                assertEquals(emptyMap(), exported.toConfiguration(scoped, sources - 30).selection)
            }
        } finally {
            store.clear(dir)
            dir.deleteRecursively()
        }
    }

    @Test fun gitLabDiscoveryPathProofIsBoundToItsUidAndExactEndpoints() {
        val dir = Files.createTempDirectory("profile-discovery-path-reuse").toFile()
        val store = ExternalBundleMetadataStore
        try {
            val old = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/crimera/piko/latest"
            val saved = bundle(10, old, listOf("Ads"))
            val metadata = gitLabMetadata(false)
            val target = Source.from(requireNotNull(ExternalBundlesEndpoints.latestBundleUrl(
                ExternalBundlesEndpoints.REGISTRY_HOST, requireNotNull(metadata.sourceUrl), false))).toString()
            fun remote(uid: Int = 10, endpoint: String = target) = ExternalGraphqlPatchBundle(
                "Remote", uid, null, null, null, null, null, dir, endpoint, false, true, null, true,
                requireNotNull(store.read(dir)))
            store.write(dir, metadata)
            assertEquals(null, ProfileSourceIndex(mapOf(10 to remote())).resolve(saved))
            store.writeMigration(dir, metadata, 10, old, target)
            val index = ProfileSourceIndex(mapOf(10 to remote()))
            assertEquals(10, index.resolve(saved))
            for (other in listOf(old.replace("piko", "other"), "$old?prerelease=true",
                old.replace(ExternalBundlesEndpoints.STABLE_HOST, ExternalBundlesEndpoints.DEV_HOST),
                old.replace("crimera/piko/latest", "42"))) {
                assertEquals(null, index.resolve(saved.copy(sourceEndpoint = other)), other)
            }
            assertEquals(null, ProfileSourceIndex(mapOf(20 to remote(20))).resolve(saved.copy(bundleUid = 20)))
            val gitHub = JsonPatchBundle("Remote", 20, null, null, null, null, null,
                dir.resolve("github"), discoveryRegistryUrl(), false, true, null, true)
            for (other in listOf(discoveryRegistryUrl(), target.replace("stable", "prerelease"),
                target.replace("piko", "other"), target.replace("version=latest", "version=v1"),
                target.replace(ExternalBundlesEndpoints.REGISTRY_HOST, "other.example"))) {
                val sources = mapOf(10 to remote(endpoint = other), 20 to gitHub)
                assertEquals(null, ProfileSourceIndex(sources).resolve(saved), other)
            }
            store.clear(dir)
            store.write(dir, metadata)
            assertEquals(null, ProfileSourceIndex(mapOf(10 to remote())).resolve(saved))
        } finally {
            store.clear(dir)
            dir.deleteRecursively()
        }
    }

    @Test fun onlyTheVerifiedNumericDiscoveryMigrationRestoresSavedSelectionsAndOptions() {
        val dir = Files.createTempDirectory("profile-discovery-id").toFile()
        val store = ExternalBundleMetadataStore
        try {
            val old = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle/42"
            val saved = bundle(10, old, listOf("Ads")).copy(options = mapOf("Ads" to
                mapOf("color" to Option.SerializedValue.fromValue("blue"))))
            val payload = PatchProfilePayload(listOf(saved))
            val target = Source.from(discoveryRegistryUrl()).toString()
            val metadata = ExternalBundleMetadata(bundleId = 42, version = "v1", downloadUrl = "https://example.test/piko.rvp",
                apiHost = ExternalBundlesEndpoints.REGISTRY_HOST, sourceUrl = "https://github.com/crimera/piko", isPrerelease = false)
            fun remote(uid: Int = 10, endpoint: String = target) = ExternalGraphqlPatchBundle(
                "Remote", uid, null, null, null, null, null, dir, endpoint, false, true, null, true,
                requireNotNull(store.read(dir)))
            store.write(dir, metadata)
            // Even an identical registry release number at the same UID is not evidence of migration.
            assertEquals(null, ProfileSourceIndex(mapOf(10 to remote())).resolve(saved))
            store.writeMigration(dir, metadata, 10, old, target)
            store.write(dir, metadata.copy(bundleId = 101, version = "v2"))
            val source = remote()
            val sources = mapOf(10 to source)
            val index = ProfileSourceIndex(sources)
            assertEquals(10, index.resolveForEdit(saved))
            val patch = PatchInfo.fromMorpheMetadata(mapOf("name" to "Ads", "options" to
                listOf(mapOf("key" to "color", "type" to "kotlin.String"))))
            val global = mapOf(10 to PatchBundleInfo.Global("Bundle", null, 10, PatchBundleType.MORPHE, true, listOf(patch)))
            val scoped = global.mapValues { it.value.forPackage("test.app", null) }
            assertEquals(ProfileLaunchAvailability(1, true), payload.launchAvailability(sources, scoped, global))
            val (_, selection) = payload.resolveSavedSelection(mapOf(10 to setOf("Stored")), listOf(source), emptyMap())
            assertEquals(mapOf(10 to setOf("Ads", "Stored")), selection)
            assertEquals(mapOf(10 to mapOf("Ads" to mapOf("color" to "blue"))), payload.toConfiguration(scoped, sources).options)

            for (other in listOf(old.replace("42", "43"), old.replace(ExternalBundlesEndpoints.STABLE_HOST,
                ExternalBundlesEndpoints.DEV_HOST), "$old?channel=prerelease")) {
                assertEquals(null, index.resolve(saved.copy(sourceEndpoint = other)), other)
            }
            for (other in listOf(discoveryRegistryUrl(prerelease = true), discoveryRegistryUrl(prerelease = null),
                discoveryRegistryUrl("crimera/other"), target.replace("version=latest", "version=v2"),
                target.replace(ExternalBundlesEndpoints.REGISTRY_HOST, "other.example"))) {
                assertEquals(null, ProfileSourceIndex(mapOf(10 to remote(endpoint = other))).resolve(saved), other)
            }
            assertEquals(null, ProfileSourceIndex(mapOf(20 to remote(20))).sourceFor(saved))
            assertEquals(null, ProfileSourceIndex(mapOf(20 to remote(20))).resolve(saved.copy(bundleUid = 20)))
            store.clear(dir)
            store.write(dir, metadata)
            val reused = remote()
            assertEquals(null, ProfileSourceIndex(mapOf(10 to reused)).resolve(saved))
            assertEquals(emptyMap(), payload.resolveSavedSelection(mapOf(10 to setOf("Stored")), listOf(reused), emptyMap()).second)
        } finally {
            store.clear(dir)
            dir.deleteRecursively()
        }
    }

    @Test fun legacyDiscoveryMigrationRejectsUnrelatedAndAmbiguousRegistrySources() {
        val dir = Files.createTempDirectory("profile-discovery-mismatch").toFile()
        try {
            val api = "https://${ExternalBundlesEndpoints.STABLE_HOST}/api/v1/bundle"
            val saved = bundle(10, "$api/crimera/piko/latest", listOf("Ads"))
            val payload = PatchProfilePayload(listOf(saved))
            fun remote(uid: Int, url: String) = JsonPatchBundle("Remote", uid, null, null, null, null, null,
                dir, url, false, true, null, true)
            val stable = discoveryRegistryUrl()
            for (url in listOf(discoveryRegistryUrl(prerelease = true), discoveryRegistryUrl(prerelease = null),
                discoveryRegistryUrl("crimera/other"), stable.replace("version=latest", "version=v1"),
                stable.replace(ExternalBundlesEndpoints.REGISTRY_HOST, "other.example"), "$stable&channel=prerelease")) {
                val source = remote(10, url)
                assertEquals(null, ProfileSourceIndex(mapOf(10 to source)).resolve(saved), url)
                val (_, applied) = payload.resolveSavedSelection(mapOf(10 to setOf("Stored")), listOf(source), emptyMap())
                assertEquals(emptyMap(), applied, url)
            }
            val current = ProfileSourceIndex(mapOf(10 to remote(10, stable)))
            assertEquals(null, current.resolve(saved.copy(sourceEndpoint = "$api/42")))
            val duplicates = ProfileSourceIndex(mapOf(20 to remote(20, stable), 30 to remote(30, stable)))
            assertEquals(null, duplicates.sourceFor(saved))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `recorded remote origin wins over a recycled UID for selections and options`() {
        val dir = Files.createTempDirectory("profile-reused-uid").toFile()
        try {
            val origin = "https://example.test/original"
            fun remote(uid: Int, url: String) = JsonPatchBundle("Remote", uid, null, null, null, null, null,
                dir, url, false, true, null, true)
            fun info(uid: Int) = PatchBundleInfo.Global("Bundle", null, uid, PatchBundleType.MORPHE, true,
                BundleMetadata(PatchBundleType.MORPHE, listOf(mapOf("name" to "Ads", "options" to
                    listOf(mapOf("key" to "color", "type" to "kotlin.String"))))).patches).forPackage("test.app", null)
            val saved = bundle(10, origin, listOf("Ads")).copy(options = mapOf("Ads" to
                mapOf("color" to Option.SerializedValue.fromValue("blue"))))
            val payload = PatchProfilePayload(listOf(saved))
            for (reused in listOf(localSource(10, dir), remote(10, "https://example.test/unrelated"))) {
                val matching = remote(20, "$origin/")
                for (sources in listOf(listOf(reused, matching), listOf(reused))) {
                    val found = sources.size == 2
                    val sourceMap = sources.associateBy { it.uid }
                    val infos = sourceMap.mapValues { info(it.key) }
                    val (remapped, selected) = payload.remapAndExtractSelection(sources, emptyMap())
                    assertEquals(origin, remapped.bundles.single().sourceEndpoint)
                    for (p in listOf(payload, remapped)) {
                        val config = p.toConfiguration(infos, sourceMap)
                        assertEquals(if (found) emptySet() else setOf(10), config.missingBundles)
                        assertEquals(if (found) mapOf(20 to setOf("Ads")) else emptyMap(), config.selection)
                        assertEquals(if (found) mapOf(20 to mapOf("Ads" to mapOf("color" to "blue"))) else emptyMap(), config.options)
                    }
                    assertEquals(if (found) mapOf(20 to setOf("Ads")) else emptyMap(), selected)
                    val merged = mapOf(10 to setOf("Stored")).mergeWithRemappedSelection(payload, remapped, selected, sources)
                    assertEquals(if (found) mapOf(20 to setOf("Ads", "Stored")) else emptyMap(), merged)
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `two remote bundles that swap IDs stay distinct after reopening`() {
        val dir = Files.createTempDirectory("profile-swapped-uids").toFile()
        try {
            val a = "https://example.test/a"
            val b = "https://example.test/b"
            fun remote(uid: Int, url: String) = JsonPatchBundle("Remote", uid, null, null, null, null, null,
                dir, url, false, true, null, true)
            val sources = listOf(remote(10, b), remote(20, a))
            var payload = PatchProfilePayload(listOf(bundle(10, a, listOf("A")), bundle(20, b, listOf("B"))))
            var stored = mapOf(10 to setOf("old A"), 20 to setOf("old B"))
            repeat(2) {
                val (resolved, selected) = payload.remapAndExtractSelection(sources, emptyMap())
                stored = stored.mergeWithRemappedSelection(payload, resolved, selected, sources)
                assertEquals(mapOf(20 to setOf("A", "old A"), 10 to setOf("B", "old B")), stored)
                payload = resolved.retainRecordedRemoteOrigins(payload)
                assertEquals(listOf(20 to a, 10 to b), payload.bundles.map { it.bundleUid to it.sourceEndpoint })
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun reusedDisplayLabelCannotMoveAProfileBetweenLocalReleasesOfTheSameBundle() {
        val dir = Files.createTempDirectory("profile-local-releases").toFile()
        try {
            fun local(uid: Int, label: String, name: String = "Shared") =
                LocalPatchBundle(name, uid, label, null, null, null, dir, true)
            val first = local(10, "Custom")
            val payload = requireNotNull(mapOf(10 to setOf("Ads")).toPayload(listOf(first), emptyMap()))
            val saved = payload.bundles.single()
            val renamed = local(10, "Renamed")
            val second = local(20, "Custom")
            for (sources in listOf(listOf(renamed, second), listOf(second, renamed))) {
                val index = ProfileSourceIndex(sources.associateBy { it.uid })
                assertEquals(10, index.resolve(saved))
                assertEquals(10, index.resolveForEdit(saved))
                val (mapped, selection) = payload.remapAndExtractSelection(sources, emptyMap())
                assertEquals(saved.copy(displayName = "Renamed"), mapped.bundles.single())
                assertEquals(mapOf(10 to setOf("Ads")), selection)
                assertEquals(mapped, mapped.remapLocalBundles(sources))
            }
            val recycled = local(10, "Unrelated", "Different")
            val imported = ProfileSourceIndex(mapOf(10 to recycled, 20 to second))
            assertEquals(20, imported.resolve(saved))
            assertEquals(20, imported.resolveForEdit(saved))
            assertEquals(null, ProfileSourceIndex(mapOf(10 to recycled)).resolveForEdit(saved))
        } finally { dir.deleteRecursively() }
    }

    @Test fun localBundlesWithSwappedIdsKeepTheirOwnOptionsAfterReopening() {
        val dir = Files.createTempDirectory("local-swapped-uids").toFile()
        try {
            fun local(uid: Int, name: String) = LocalPatchBundle(name, uid, null, null, null, null, dir, true)
            val sources = listOf(local(10, "B"), local(20, "A"))
            val byId = sources.associateBy { it.uid }
            val infos = byId.mapValues { (id, source) ->
                PatchBundleInfo.Global(source.name, null, id, PatchBundleType.MORPHE, true,
                    BundleMetadata(PatchBundleType.MORPHE, listOf(mapOf("name" to "Ads", "options" to
                        listOf(mapOf("key" to "color", "type" to "kotlin.String"))))).patches).forPackage("test.app", null)
            }
            fun saved(id: Int, name: String, color: String) = bundle(id, patches = listOf("Ads")).copy(
                sourceName = name, options = mapOf("Ads" to mapOf("color" to Option.SerializedValue.fromValue(color))))
            var payload = PatchProfilePayload(listOf(saved(10, "A", "red"), saved(20, "B", "blue")))
            val expected = mapOf(20 to mapOf("Ads" to mapOf("color" to "red")),
                10 to mapOf("Ads" to mapOf("color" to "blue")))
            repeat(2) {
                assertEquals(expected, payload.toConfiguration(infos, byId).options)
                val (mapped, stored) = payload.resolveBatchSourceRows(mapOf(10 to setOf("Ads"), 20 to setOf("Ads")), sources, emptyMap())
                assertEquals(setOf(10, 20), stored.keys)
                assertEquals(listOf(20 to "A", 10 to "B"), mapped.bundles.map { it.bundleUid to it.sourceName })
                payload = mapped
            }
            val renamed = PatchProfilePayload(listOf(saved(10, "Old name", "red")))
            assertEquals("B", renamed.remapLocalBundles(sources).bundles.single().sourceName)
        } finally { dir.deleteRecursively() }
    }

    @Test fun recordedLocalBundleDoesNotFollowItsIdToARemoteRepository() {
        val dir = Files.createTempDirectory("local-source-reused").toFile()
        try {
            val remote = JsonPatchBundle("Remote", 10, null, null, null, null, null,
                dir, "https://example.test/replacement", false, true, null, true)
            val local = localSource(20, dir)
            val patch = "Theme"
            val saved = bundle(10, patches = listOf(patch)).copy(sourceName = local.name,
                options = mapOf(patch to mapOf("color" to Option.SerializedValue.fromValue("blue"))))
            val payload = PatchProfilePayload(listOf(saved))
            fun metadata(id: Int) = PatchBundleInfo.Global("Same patches", null, id, PatchBundleType.MORPHE, true,
                BundleMetadata(PatchBundleType.MORPHE, listOf(mapOf("name" to patch, "options" to
                    listOf(mapOf("key" to "color", "type" to "kotlin.String"))))).patches).forPackage("test.app", null)
            for (sources in listOf(listOf(remote), listOf(remote, local))) {
                val byId = sources.associateBy { it.uid }
                val infos = byId.keys.associateWith(::metadata)
                val (mapped, selection) = payload.remapAndExtractSelection(sources, emptyMap())
                val resolved = local.uid in byId
                val (tracked, fallback) = payload.resolveBatchSourceRows(mapOf(10 to setOf(patch)), sources, emptyMap())
                assertEquals(if (resolved) listOf(20) else emptyList(), tracked.bundles.map { it.bundleUid })
                assertEquals(if (resolved) setOf(20) else emptySet(), fallback.keys)
                val expected = if (resolved) mapOf(20 to setOf(patch)) else emptyMap()
                assertEquals(expected, selection, "A local selection must never run the remote patch at ID 10")
                for (p in listOf(payload, mapped)) {
                    val config = p.toConfiguration(infos, byId)
                    assertEquals(expected, config.selection)
                    assertEquals(expected, config.selectionForLaunch, "A displaced request must not open on defaults")
                    assertEquals(if (resolved) setOf(20) else emptySet(), config.options.keys)
                    assertEquals(if (resolved) emptySet() else setOf(10), config.missingBundles)
                }
                assertEquals(if (resolved) mapOf(20 to setOf(patch, "Stored")) else emptyMap(),
                    mapOf(10 to setOf("Stored")).mergeWithRemappedSelection(payload, mapped, selection, sources))
            }
            // A legacy row with no recorded source identity can only be looked up by UID.
            assertEquals(mapOf(10 to setOf(patch)), PatchProfilePayload(listOf(saved.copy(sourceName = null)))
                .toConfiguration(mapOf(10 to metadata(10)), mapOf(10 to remote)).selection)
        } finally { dir.deleteRecursively() }
    }

    @Test fun profileLaunchChecksUniversalPatchesOnlyOnResolvedSources() {
        val dir = Files.createTempDirectory("profile-universal-source").toFile()
        try {
            fun remote(uid: Int, name: String) = JsonPatchBundle(name, uid, null, null, null, null, null,
                dir, "https://example.test/$name", false, true, null, true)
            val valid = remote(10, "valid")
            val reused = remote(20, "unrelated")
            val sources = listOf(valid, reused).associateBy { it.uid }
            val specific = PatchInfo.fromMorpheMetadata(mapOf("name" to "Ads",
                "compatiblePackages" to listOf(mapOf("packageName" to "test.app"))))
            val universal = PatchInfo.fromMorpheMetadata(mapOf("name" to "Ads"))
            val global = sources.mapValues { (uid, source) ->
                PatchBundleInfo.Global(source.name, null, uid, PatchBundleType.MORPHE, true,
                    listOf(if (uid == valid.uid) specific else universal))
            }
            val scoped = global.mapValues { it.value.forPackage("test.app", null) }
            val good = bundle(10, valid.endpoint, listOf("Ads"))
            val missing = bundle(20, "https://example.test/gone", listOf("Ads"))
            val payload = PatchProfilePayload(listOf(good, missing))
            val config = payload.toConfiguration(scoped, sources)
            assertEquals(ProfileLaunchAvailability(1, false), payload.launchAvailability(sources, scoped, global))
            assertEquals(setOf(20), config.missingBundles)
            assertEquals(mapOf(10 to setOf("Ads")), config.selectionForLaunch)

            val onlyMissing = PatchProfilePayload(listOf(missing))
            assertEquals(ProfileLaunchAvailability(0, false), onlyMissing.launchAvailability(sources, scoped, global))
            assertEquals(emptyMap(), onlyMissing.toConfiguration(scoped, sources).selectionForLaunch)
            // A genuine universal request must still be blocked even if its source moved to a new ID.
            val moved = PatchProfilePayload(listOf(good, bundle(99, reused.endpoint, listOf("Ads"))))
            assertEquals(ProfileLaunchAvailability(2, true), moved.launchAvailability(sources, scoped, global))
        } finally { dir.deleteRecursively() }
    }

    @Test fun emptyProfileWithoutRecordedBundlesStillUsesDefaults() {
        val config = PatchProfilePayload(emptyList()).toConfiguration(emptyMap(), emptyMap())
        assertEquals(null, config.selectionForLaunch)
    }

    @Test fun savedAppDetailsDistinguishUidOnlyRowsFromDisplacedLocalRecords() {
        val dir = Files.createTempDirectory("legacy-applied-source").toFile()
        try {
            val remote = JsonPatchBundle("Remote", 10, null, null, null, null, null,
                dir, "https://example.test/live", false, true, null, true)
            val legacy = bundle(10, patches = listOf("Remote patch"))
            val local = legacy.copy(sourceName = "Gone", patches = listOf("Local patch"))
            fun rows(vararg recorded: PatchProfilePayload.Bundle) =
                PatchProfilePayload(recorded.toList()).recordedSourceRows(listOf(remote))
            assertEquals(remote, rows().sourcesForAppliedRows[10])
            assertEquals(remote, rows(legacy).sourcesForAppliedRows[10])
            assertEquals(null, rows(local).sourcesForAppliedRows[10])
            for (records in listOf(listOf(local, legacy), listOf(legacy, local))) {
                val sources = rows(*records.toTypedArray())
                assertEquals(remote, sources.sourcesForAppliedRows[10])
                assertEquals(legacy, sources.byId[10])
                assertEquals(listOf(local), sources.displaced)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun missingRemoteRowKeepsItsLabelAndRepairNeverReplacesTheLiveSibling() {
        val dir = Files.createTempDirectory("profile-remote-row").toFile()
        try {
            fun remote(id: Int, name: String) = JsonPatchBundle(name, id, null, null, null, null, null,
                dir, "https://example.test/$name", false, true, null, true)
            val live = remote(10, "Live")
            val target = remote(30, "Replacement")
            val saved = bundle(10, "https://example.test/gone", listOf("Ads")).copy(displayName = "Recorded")
            val sibling = bundle(10, live.endpoint + "/", listOf("Ads"))
            val sources = listOf(live, target)
            val index = ProfileSourceIndex(sources.associateBy { it.uid })
            for (records in listOf(listOf(saved, sibling), listOf(sibling, saved))) {
                val payload = PatchProfilePayload(records)
                val rows = records.mapIndexed(index::profileBundleRow)
                val missing = rows[records.indexOf(saved)]
                assertEquals(false, missing.isAvailable)
                assertEquals(null, missing.liveUid)
                assertEquals(BundleSourceType.Remote, missing.type)
                assertEquals("Recorded", missing.label)
                assertEquals(live.uid, rows[records.indexOf(sibling)].liveUid)
                val repaired = requireNotNull(payload.replaceProfileBundle(missing, target, sources))
                assertEquals(sibling, repaired.bundles[records.indexOf(sibling)])
                assertEquals(target.endpoint, repaired.bundles[missing.index].sourceEndpoint)
                assertEquals(null, repaired.replaceProfileBundle(missing, live, sources))
                assertEquals(null, PatchProfilePayload(records.reversed()).replaceProfileBundle(missing, target, sources))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun repairingDisplacedSourceKeepsSwappedIdsAndRecordedMetadataOnReopen() {
        val dir = Files.createTempDirectory("repair-swapped-sources").toFile()
        try {
            fun remote(uid: Int, name: String) = JsonPatchBundle(name, uid, null, null, null, null, null,
                dir, "https://example.test/$name", false, true, null, true)
            val liveA = remote(20, "a")
            val liveB = remote(10, "b")
            val target = remote(40, "replacement")
            val sources = listOf(liveA, liveB, remote(30, "unrelated"), target)
            val a = bundle(10, liveA.endpoint + "/", listOf("A")).copy(displayName = "Recorded A", version = "1")
            val b = bundle(20, liveB.endpoint, listOf("B")).copy(archiveSha256 = "recorded hash")
            val c = bundle(30, "https://example.test/gone", listOf("C")).copy(
                options = mapOf("C" to mapOf("color" to Option.SerializedValue.fromValue("blue"))),
                patchDisplayInfo = mapOf("C" to PatchProfilePayload.PatchDisplayInfo("Recorded C")))
            val sibling = bundle(30, "https://example.test/also-gone", listOf("D"))
            val original = PatchProfilePayload(listOf(a, c, b, sibling),
                PatchProfilePayload.SignatureWorkflow(enabled = true, remembered = true), patchedAt = 123L)
            val stored = mapOf(10 to setOf("Stored A"), 20 to setOf("Stored B"), 30 to setOf("C"))
            val loaded = original.resolveSavedSelection(stored, sources, emptyMap())
            val expected = mapOf(20 to setOf("A", "Stored A"), 10 to setOf("B", "Stored B"))
            val recorded = original.copy(bundles = listOf(a.copy(bundleUid = 20), c, b.copy(bundleUid = 10), sibling))
            assertEquals(recorded to expected, loaded)

            // Repair must work from the original pair or an already-remapped saved pair.
            for ((snapshot, applied) in listOf(original to stored, loaded)) {
                val (payload, selected) = snapshot.resolveSavedSelection(applied, sources, emptyMap())
                val repaired = requireNotNull(payload.repairDisplacedSource(c, target, sources))
                val replacement = c.copy(bundleUid = target.uid, sourceEndpoint = target.endpoint,
                    sourceName = target.name, displayName = target.displayTitle)
                assertEquals(recorded.copy(bundles = listOf(a.copy(bundleUid = 20), replacement,
                    b.copy(bundleUid = 10), sibling)), repaired)
                assertEquals(listOf(sibling), repaired.recordedSourceRows(sources).displaced)
                val saved = selected + (target.uid to c.patches.toSet())
                val reopened = repaired.resolveSavedSelection(saved, sources, emptyMap())
                assertEquals(repaired to (expected + (40 to setOf("C"))), reopened)
                assertEquals(reopened, reopened.first.resolveSavedSelection(reopened.second, sources, emptyMap()))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun liveAppliedKeysSurviveADisplacedSiblingWithoutRevivingItsPatches() {
        val dir = Files.createTempDirectory("saved-shared-uid").toFile()
        try {
            val live = JsonPatchBundle("Live", 7, null, null, null, null, null,
                dir, "https://example.test/live", false, true, null, true)
            val target = localSource(30, dir)
            val sources = listOf(live, target)
            val saved = bundle(7, live.endpoint, listOf("Regular", "Shared"))
            val gone = bundle(7, "https://example.test/gone", listOf("Gone", "Shared"))
            val stored = mapOf(7 to setOf("Regular", "former-id", " Gone ", "Shared"))
            val expected = mapOf(7 to setOf("Regular", "former-id", "Shared"))
            for (rows in listOf(listOf(saved, gone), listOf(gone, saved))) {
                val original = PatchProfilePayload(rows,
                    PatchProfilePayload.SignatureWorkflow(enabled = true, remembered = true), patchedAt = 123L)
                val loaded = original.resolveSavedSelection(stored, sources, emptyMap())
                assertEquals(original to expected, loaded)
                assertEquals(loaded, loaded.first.resolveSavedSelection(loaded.second, sources, emptyMap()))
                assertEquals(expected, original.resolveBatchSourceRows(stored, sources, emptyMap()).second)
                val repaired = requireNotNull(loaded.first.repairDisplacedSource(gone, target, sources))
                val updated = expected + (target.uid to gone.patches.toSet())
                assertEquals(repaired to updated, repaired.resolveSavedSelection(updated, sources, emptyMap()))
            }
            val missing = PatchProfilePayload(listOf(gone))
            assertEquals(emptyMap(), missing.resolveSavedSelection(stored, sources, emptyMap()).second)
            assertEquals(emptyMap(), missing.resolveBatchSourceRows(stored, sources, emptyMap()).second)
        } finally { dir.deleteRecursively() }
    }

    @Test fun ambiguousStoredKeysCannotFollowOneOfSeveralHistoricalOrigins() {
        val dir = Files.createTempDirectory("saved-ambiguous-uid").toFile()
        try {
            fun source(uid: Int) = JsonPatchBundle("Bundle $uid", uid, null, null, null, null, null,
                dir, "https://example.test/$uid", false, true, null, true)
            val sources = listOf(source(7), source(8), source(9))
            val first = bundle(7, sources[1].endpoint, listOf("First"))
            val second = bundle(7, sources[2].endpoint, listOf("Second"))
            val gone = bundle(7, "https://example.test/gone", listOf("Gone"))
            val stored = mapOf(7 to setOf("Unknown", "Gone"))
            for (rows in listOf(listOf(first, gone), listOf(gone, first))) {
                val payload = PatchProfilePayload(rows)
                assertEquals(mapOf(8 to setOf("First")), payload.resolveSavedSelection(stored, sources, emptyMap()).second)
                assertEquals(emptyMap(), payload.resolveBatchSourceRows(stored, sources, emptyMap()).second)
            }
            val payload = PatchProfilePayload(listOf(first, second, gone))
            assertEquals(mapOf(8 to setOf("First"), 9 to setOf("Second")),
                payload.resolveSavedSelection(stored, sources, emptyMap()).second)
            assertEquals(emptyMap(), payload.resolveBatchSourceRows(stored, sources, emptyMap()).second)
        } finally { dir.deleteRecursively() }
    }

    @Test fun repairingAnUnavailableAppliedSourceLeavesItsDisplacedSiblingAlone() {
        val dir = Files.createTempDirectory("repair-applied-source").toFile()
        try {
            val source = JsonPatchBundle("Unavailable", 10, null, null, null, null, null,
                dir, "https://example.test/live", false, true, null, true)
            val target = localSource(30, dir)
            val displaced = bundle(10, "https://example.test/gone", listOf("Unrelated"))
            val applied = bundle(10, source.endpoint, listOf("Applied")).copy(options = mapOf(
                "Applied" to mapOf("color" to Option.SerializedValue.fromValue("blue"))))
            val sources = listOf(source, target)
            for (rows in listOf(listOf(displaced, applied), listOf(applied, displaced))) {
                val repaired = PatchProfilePayload(rows).repairAppliedSource(10, target, sources)
                assertEquals(displaced, repaired.bundles[rows.indexOf(displaced)])
                assertEquals(30, repaired.bundles[rows.indexOf(applied)].bundleUid)
                assertEquals(applied.options, repaired.bundles[rows.indexOf(applied)].options)
                assertEquals(mapOf(30 to setOf("Applied")), repaired.remapAndExtractSelection(sources, emptyMap()).second)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun vacantHistoricalUidDoesNotMergeMissingOrigins() {
        val dir = Files.createTempDirectory("repair-vacant-slot").toFile()
        try {
            fun remote(id: Int) = JsonPatchBundle("Replacement $id", id, null, null, null, null, null,
                dir, "https://example.test/replacement/$id", false, true, null, true)
            fun saved(name: String) = bundle(30, "https://example.test/$name", listOf(name, "Shared")).copy(
                displayName = name, options = mapOf("Shared" to mapOf("value" to Option.SerializedValue.fromValue(name))))
            val left = saved("Left")
            val right = saved("Right")
            val a = remote(40)
            val b = remote(41)
            val sources = listOf(a, b)
            val applied = mapOf(30 to setOf("Left", "Right", "Shared"))
            for (rows in listOf(listOf(left, right), listOf(right, left))) {
                val original = PatchProfilePayload(rows)
                val (loaded, selection) = original.resolveSavedSelection(applied, sources, emptyMap())
                assertEquals(emptyMap(), selection)
                assertEquals(rows, loaded.recordedSourceRows(sources).displaced)
                assertEquals(emptyMap(), loaded.recordedSourceRows(sources).byId)
                assertEquals(original, loaded.repairAppliedSource(30, a, sources))
                val repaired = requireNotNull(loaded.repairDisplacedSource(left, a, sources))
                assertEquals(right, repaired.bundles[rows.indexOf(right)])
                val stored = mapOf(a.uid to left.patches.toSet())
                val (reopened, remaining) = repaired.resolveSavedSelection(stored, sources, emptyMap())
                assertEquals(stored + (30 to right.patches.toSet()), remaining)
                val finished = reopened.repairAppliedSource(30, b, sources)
                val both = stored + (b.uid to right.patches.toSet())
                assertEquals(finished to both, finished.resolveSavedSelection(both, sources, emptyMap()))
                assertEquals(left.options, finished.bundles.single { it.bundleUid == a.uid }.options)
                assertEquals(right.options, finished.bundles.single { it.bundleUid == b.uid }.options)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun repairingAMergedSelectionMovesEveryContributingRecord() {
        val dir = Files.createTempDirectory("repair-merged-source").toFile()
        try {
            val target = localSource(30, dir)
            val payload = PatchProfilePayload(listOf(bundle(10, "https://example.test/old", listOf("First")),
                bundle(10, "https://example.test/old", listOf("Second"))))
            val repaired = payload.repairAppliedSource(10, target, listOf(target))
            assertEquals(mapOf(30 to setOf("First", "Second")), repaired.remapAndExtractSelection(listOf(target), emptyMap()).second)
        } finally { dir.deleteRecursively() }
    }

    @Test fun repairTargetsTheMissingRecordNotTheLiveSiblingWithTheSameId() {
        val dir = Files.createTempDirectory("repair-displaced-source").toFile()
        try {
            val live = JsonPatchBundle("Remote", 10, null, null, null, null, null,
                dir, "https://example.test/live", false, true, null, true)
            val target = localSource(30, dir)
            val saved = bundle(10, patches = listOf("Local patch")).copy(sourceName = "Gone")
            val sibling = bundle(10, live.endpoint, listOf("Remote patch"))
            for (records in listOf(listOf(saved, sibling), listOf(sibling, saved))) {
                val payload = PatchProfilePayload(records)
                val rows = payload.recordedSourceRows(listOf(live, target))
                assertEquals(mapOf(10 to sibling), rows.byId)
                assertEquals(listOf(saved), rows.displaced)
                val repaired = requireNotNull(payload.repairDisplacedSource(saved, target, listOf(live, target)))
                assertEquals(mapOf(10 to setOf("Remote patch"), 30 to setOf("Local patch")),
                    repaired.remapAndExtractSelection(listOf(live, target), emptyMap()).second)
                assertEquals(null, repaired.repairDisplacedSource(saved, target, listOf(live, target)))
            }
        } finally { dir.deleteRecursively() }
    }

    private fun localSource(uid: Int, dir: java.io.File) =
        LocalPatchBundle("Local-$uid", uid, null, null, null, null, dir, true)

    private fun signature(uid: Int, vararg patches: Pair<String, String>) =
        PatchBundleInfo.Global("Local-$uid", null, uid, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, patches.map { (name, id) ->
                mapOf("name" to name, "selectionId" to id)
            }).patches)

    @Test
    fun `shared historical name cannot choose a source by counting unselected patches`() {
        val dir = Files.createTempDirectory("ambiguous-profile-source").toFile()
        try {
            val small = localSource(20, dir)
            val large = localSource(30, dir)
            val infos = mapOf(20 to signature(20, "Ads" to "phone-small", "Ads" to "tv-small"),
                30 to signature(30, "Ads" to "phone-large", "Theme" to "theme-large"))
            val payload = PatchProfilePayload(listOf(bundle(10, patches = listOf("Ads"))))
            for (sources in listOf(listOf(small, large), listOf(large, small))) {
                assertEquals(payload, payload.remapLocalBundles(sources, infos.toSignatureMap()))
            }
            assertEquals(30, payload.remapLocalBundles(listOf(large), infos.toSignatureMap()).bundles.single().bundleUid)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `missing remote source is not rewritten to a local historical name match`() {
        val dir = Files.createTempDirectory("remote-profile-source").toFile()
        try {
            val source = localSource(20, dir)
            val info = signature(20, "Ads" to "phone")
            val payload = PatchProfilePayload(listOf(bundle(10, "https://example.com/missing-bundle", listOf("Ads"))))
            val (remapped, selection) = payload.remapAndExtractSelection(listOf(source), mapOf(20 to info).toSignatureMap())
            assertEquals(payload, remapped)
            assertEquals(mapOf(10 to setOf("Ads")), selection)
        } finally { dir.deleteRecursively() }
    }

    private fun bundle(
        uid: Int,
        endpoint: String? = null,
        patches: List<String>
    ) = PatchProfilePayload.Bundle(
        bundleUid = uid,
        patches = patches,
        options = emptyMap(),
        sourceEndpoint = endpoint
    )

    @Test
    fun `withoutRevision clears marker flags and revision without dropping provenance`() {
        for (repatch in listOf(false, true)) for (applied in listOf(false, true)) {
            val row = PatchProfilePayload.Bundle(
                bundleUid = 9,
                patches = listOf("Regular"),
                options = mapOf("Regular" to mapOf("color" to Option.SerializedValue.fromValue("blue"))),
                displayName = "Saved title",
                sourceEndpoint = "https://example.test/9",
                sourceName = "Saved source",
                version = "1.2.3",
                optionDisplayInfo = mapOf("Regular" to mapOf(
                    "color" to PatchProfilePayload.OptionDisplayInfo("Color", "Blue"))),
                patchDisplayInfo = mapOf("Regular" to PatchProfilePayload.PatchDisplayInfo("Regular label", "Description")),
                archiveSha256 = "old-sha",
                releaseTag = "v1.2.3",
                revisionFromOtherSource = true,
                repatchOnly = repatch,
                appliedOnly = applied,
            )
            val normalized = row.withoutRevision()
            assertEquals(row.copy(
                version = null, archiveSha256 = null, releaseTag = null, revisionFromOtherSource = false,
                repatchOnly = false, appliedOnly = false,
            ), normalized)
            assertFalse(normalized.repatchOnly)
            assertFalse(normalized.appliedOnly)
            assertNull(normalized.version)
            assertNull(normalized.archiveSha256)
            assertNull(normalized.releaseTag)
            assertFalse(normalized.revisionFromOtherSource)
            assertEquals("https://example.test/9", normalized.sourceEndpoint)
            assertEquals("Saved source", normalized.sourceName)
            assertEquals("Saved title", normalized.displayName)
            assertEquals(row.options, normalized.options)
            assertEquals(row.patchDisplayInfo, normalized.patchDisplayInfo)
            assertEquals(row.optionDisplayInfo, normalized.optionDisplayInfo)
        }
    }

    @Test
    fun `output fallback normalizes marker combinations and preserves input before apply`() {
        val dir = Files.createTempDirectory("output-fallback").toFile()
        try {
            val output = dir.resolve("patched.apk").apply {
                writeText("apk")
                setLastModified(123456L)
            }
            val rows = listOf(
                PatchProfilePayload.Bundle(
                    bundleUid = 9, patches = listOf("Clean"),
                    options = mapOf("Clean" to mapOf("color" to Option.SerializedValue.fromValue("blue"))),
                    displayName = "Bundle", sourceEndpoint = "https://example.test/9", sourceName = "Bundle",
                    version = "1.0", archiveSha256 = "old", releaseTag = "v1", revisionFromOtherSource = true,
                    patchDisplayInfo = mapOf("Clean" to PatchProfilePayload.PatchDisplayInfo("Clean label")),
                ),
                PatchProfilePayload.Bundle(9, listOf("Repatch"), emptyMap(), displayName = "Bundle",
                    sourceEndpoint = "https://example.test/9", sourceName = "Bundle", repatchOnly = true),
                PatchProfilePayload.Bundle(9, listOf("Applied"), emptyMap(), displayName = "Bundle",
                    sourceEndpoint = "https://example.test/9", sourceName = "Bundle", appliedOnly = true),
                PatchProfilePayload.Bundle(9, listOf("Both"), emptyMap(), displayName = "Bundle",
                    sourceEndpoint = "https://example.test/9", sourceName = "Bundle", repatchOnly = true, appliedOnly = true),
            )
            val workflow = PatchProfilePayload.SignatureWorkflow(enabled = true, remembered = true, injected = true)
            val payload = PatchProfilePayload(rows, workflow, patchedAt = 5L)
            val normalized = payload.forOutputWithoutRevisionRecord(output)
            assertEquals(rows, payload.bundles)
            assertEquals(workflow, payload.signatureWorkflow)
            assertEquals(5L, payload.patchedAt)
            assertEquals(123456L, normalized.patchedAt)
            assertEquals(workflow, normalized.signatureWorkflow)
            assertEquals(rows.size, normalized.bundles.size)
            normalized.bundles.forEachIndexed { index, bundle ->
                assertFalse(bundle.repatchOnly, "repatchOnly row $index")
                assertFalse(bundle.appliedOnly, "appliedOnly row $index")
                assertEquals(rows[index].copy(
                    version = null, archiveSha256 = null, releaseTag = null, revisionFromOtherSource = false,
                    repatchOnly = false, appliedOnly = false,
                ), bundle)
            }
            val clean = normalized.bundles.first()
            assertEquals("https://example.test/9", clean.sourceEndpoint)
            assertEquals("Bundle", clean.sourceName)
            assertEquals("Bundle", clean.displayName)
            assertEquals(rows.first().options, clean.options)
            assertEquals("Clean label", clean.patchDisplayInfo?.get("Clean")?.label)
            assertEquals("1.0", payload.bundles.first().version)
            assertEquals("old", payload.bundles.first().archiveSha256)
            assertEquals("v1", payload.bundles.first().releaseTag)
            assertTrue(payload.bundles.first().revisionFromOtherSource)
            assertEquals(listOf(false, true, true, true), payload.bundles.map { it.repatchOnly || it.appliedOnly })
        } finally { dir.deleteRecursively() }
    }
}
