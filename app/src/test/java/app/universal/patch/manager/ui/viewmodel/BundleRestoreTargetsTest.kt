package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.profile.PatchProfileEntity
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.bundles.JsonPatchBundle
import app.universal.patch.manager.domain.bundles.bundleEndpointIdentity
import app.universal.patch.manager.domain.bundles.toLegacyAwareBundleIndex
import app.universal.patch.manager.domain.manager.mergedSectionOverrides
import app.universal.patch.manager.domain.manager.patchSectionKey
import app.universal.patch.manager.domain.repository.PatchProfileExportEntry
import app.universal.patch.manager.domain.repository.ProfileSourceIndex
import app.universal.patch.manager.domain.repository.remapLocalBundles
import app.universal.patch.manager.domain.repository.toExportEntries
import app.universal.patch.manager.network.service.bundleEndpointForExport
import app.universal.patch.manager.network.service.withBundleExportAliases
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BundleRestoreTargetsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val clean = "https://git.example/group/patches/-/raw/main/patches.json?ref_type=tags"
    private val signed = "$clean&signature=fixture"
    private val branch = clean.replace("tags", "heads")

    private fun selection(uid: Int, url: String, patch: String) = PatchSelectionBundleExport(
        bundleUid = uid, name = "Patches", displayName = null, source = url.bundleEndpointForExport(),
        selection = mapOf("test.app" to listOf(patch)),
        options = mapOf("test.app" to mapOf(patch to mapOf("label" to Option.SerializedValue.fromValue(patch))))
    )

    @Test fun conflictingSelectionsNeverResetTheSameTargetEvenWhenOneSourceIsExact() {
        val first = selection(10, clean, "One")
        val second = selection(11, signed, "Two")
        val independent = selection(12, branch, "Branch")
        val installed = listOf(clean to 10, signed to 11, branch to 90)
        for (sources in listOf(installed, installed.reversed())) {
            val index = sources.toLegacyAwareBundleIndex().withBundleExportAliases()
            for (rows in listOf(listOf(first, second), listOf(second, first))) {
                val json = Json.encodeToString(PatchSelectionExportFile(bundles = rows + independent))
                assertFalse(json.contains("signature="))
                val backup = Json.decodeFromString<PatchSelectionExportFile>(json)
                val targets = backup.selectionRestoreTargets { index[bundleEndpointIdentity(requireNotNull(it.source))] }
                assertEquals(listOf(90), targets.map { it.first })
                assertEquals(independent, targets.single().second)
                assertEquals(2, backup.bundles.size - targets.size)
            }
        }
    }

    @Test fun sparseSelectionExportRetainsEvidenceOfAConflictingSource() {
        val empty = selection(10, clean, "One").copy(selection = emptyMap(), options = emptyMap())
        val active = selection(11, signed, "Two")
        val unused = empty.copy(bundleUid = 12, source = branch)
        val sources = mapOf(clean to 10, signed to 11, branch to 12).withBundleExportAliases()
        val rows = listOf(empty, active, unused).savedSelectionRows()
        assertEquals(listOf(10, 11), rows.map { it.bundleUid })
        val targets = PatchSelectionExportFile(bundles = rows).selectionRestoreTargets { sources[it.source] }
        assertTrue(targets.isEmpty())
        assertTrue(listOf(empty, unused).savedSelectionRows().isEmpty())
        assertEquals(listOf(active), listOf(active, unused).savedSelectionRows())
        val older = PatchSelectionExportFile(bundles = listOf(active))
        assertTrue(older.selectionRestoreTargets(setOf(clean)) { sources[it.source] }.isEmpty())
        val local = active.copy(source = null)
        assertEquals(listOf(local), listOf(empty.copy(source = null), local).savedSelectionRows())
    }

    @Test fun ambiguousBundleSnapshotsCannotChangeSettingsOrCreateAMissingSource() {
        val exact = PatchBundleSnapshot(clean, "Clean", enabled = true)
        val legacy = PatchBundleSnapshot(signed, "Other", enabled = false)
        val redacted = legacy.withoutSignedGitLabLinks()
        val other = PatchBundleSnapshot(branch, "Branch")
        val installed = mapOf(clean to clean, signed to signed).withBundleExportAliases()
        for (rows in listOf(listOf(exact, redacted, other), listOf(other, redacted, exact))) {
            assertEquals(setOf(clean), rows.conflictingBundleEndpoints { installed[it] })
            assertEquals(setOf(clean), rows.conflictingBundleEndpoints { null })
        }
        val original = listOf(exact, legacy)
        assertTrue(original.conflictingBundleEndpoints { installed[it] }.isEmpty())
        val onlySigned = mapOf(signed to signed).withBundleExportAliases()
        assertTrue(original.conflictingBundleEndpoints { onlySigned[it] }.size == 2)
    }

    @Test fun legacyAndRegistrySnapshotsOfOneSourceConflict() {
        val legacy = "https://revanced-external-bundles-dev.brosssh.com/api/v1/bundle/group/patches/latest"
        val registry = "https://patch-bundles.api.jmancentral.com/api/v3/bundle" +
            "?source_url=https%3A%2F%2Fgithub.com%2Fgroup%2Fpatches&version=latest&channel=stable"
        val legacySnapshot = PatchBundleSnapshot(legacy, "Bundle")
        val registrySnapshot = PatchBundleSnapshot(registry, "Bundle")
        val installed = mapOf(legacy to legacy, registry to legacy)
        assertEquals(setOf(legacy, registry),
            listOf(legacySnapshot, registrySnapshot).conflictingBundleEndpoints { installed[it] })
    }

    @Test fun standaloneSelectionRefusesACollisionBeforeEitherSiblingIsRemoved() {
        val selected = remote(11, signed)
        val other = remote(12, branch)
        for (alias in listOf(clean, "$clean&signature=other")) {
            val sibling = remote(10, alias)
            val installed = listOf(sibling, selected, other)
            for (order in listOf(installed, installed.reversed())) {
                assertFalse(selected.canExportSelection(order))
                assertFalse(sibling.canExportSelection(order))
                assertTrue(other.canExportSelection(order))
            }
            assertFalse(selected.canExportSelection(listOf(sibling)))
            assertFalse(selected.canExportSelection(listOf(remote(11, alias))))
        }
        assertTrue(selected.canExportSelection(listOf(selected, other)))
    }

    @Test fun standaloneSelectionCannotResetTheCleanSiblingOfARedactedSource() {
        val row = selection(11, signed, "One")
        val installed = mapOf(clean to 10, signed to 11).forBackupRestore()
        assertFalse(row.matchesRemoteSelection(clean, installed[row.source] == 10))
        val unique = mapOf(signed to 42).forBackupRestore()
        assertTrue(row.matchesRemoteSelection(signed, unique[row.source] == 42))
        assertTrue(row.copy(source = signed).matchesRemoteSelection(signed, installed[signed] == 11))
    }

    @Test fun settingsAndSparseBackupsCannotMistakeACleanSiblingForTheOriginal() {
        val state = PatchSectionStateExport("test.app", "category:Ad", "Patches",
            bundleSource = signed.bundleEndpointForExport())
        for (entries in listOf(mapOf(clean to 10, signed to 11), mapOf(signed to 11, clean to 10))) {
            val installed = entries.forBackupRestore()
            assertTrue(installed.containsKey(clean))
            assertNull(installed[state.bundleSource])
            assertEquals(11, installed[signed])
            val sparse = PatchSelectionExportFile(bundles = listOf(selection(11, signed, "One")))
            assertTrue(sparse.selectionRestoreTargets { installed[it.source] }.isEmpty())
        }
        assertEquals(88, mapOf(signed to 88).forBackupRestore()[state.bundleSource])
    }

    @Test fun unresolvedOrShadowedAliasCannotOverwriteAnExistingProfile() {
        fun profile(source: String) = PatchProfileExportEntry("Saved", "test.app", null, createdAt = null,
            payload = PatchProfilePayload(listOf(
                PatchProfilePayload.Bundle(11, listOf("One"), emptyMap(), sourceEndpoint = source),
                PatchProfilePayload.Bundle(12, listOf("Two"), emptyMap(), sourceEndpoint = branch))))
        val saved = profile(signed.bundleEndpointForExport())
        val twoSigned = mapOf(signed to 20, "$clean&signature=other" to 21)
        assertFalse(saved.canRestoreProfile(twoSigned, emptySet()))
        val shadowed = mapOf(clean to 20, signed to 21)
        assertFalse(saved.canRestoreProfile(shadowed, emptySet()))
        assertTrue(profile(signed).canRestoreProfile(shadowed, emptySet()))
        assertTrue(saved.canRestoreProfile(mapOf(signed to 21), emptySet()))
        assertTrue(saved.canRestoreProfile(emptyMap<String, Int>(), emptySet()))
        assertFalse(saved.canRestoreProfile(emptyMap<String, Int>(), setOf(branch)))
    }

    private fun remote(uid: Int, url: String) = JsonPatchBundle("Remote", uid, null, null, null, null, null,
        temporary.newFolder(), url, false, true, null, true)

    @Test fun aLocalCleanRowNeverFollowsItsRemovedSourcesSignedSibling() {
        val sibling = remote(41, signed)
        val literal = remote(42, clean)
        val row = PatchProfilePayload.Bundle(42, listOf("Ads"), emptyMap(), sourceEndpoint = clean)
        val saved = PatchProfilePayload(listOf(row)).remapLocalBundles(listOf(sibling, literal))
        val reopened = saved.remapLocalBundles(listOf(sibling))
        assertEquals(saved, reopened)
        assertNull(ProfileSourceIndex(mapOf(41 to sibling)).sourceFor(row))
        assertNull(ProfileSourceIndex(mapOf(42 to remote(42, signed))).sourceFor(row))
        assertEquals(70, saved.remapLocalBundles(listOf(sibling, remote(70, clean))).bundles.single().bundleUid)
    }

    @Test fun standaloneProfileRetainsAnUnrecordedSiblingsConflict() {
        val installed = listOf(remote(10, signed), remote(11, clean), remote(12, branch))
        for (order in listOf(installed, installed.reversed())) {
            for (source in installed) {
                val row = PatchProfilePayload.Bundle(source.uid, listOf("Ads"), emptyMap(), sourceEndpoint = source.endpoint)
                val profile = PatchProfileEntity(1, "test.app", null, null, null, null, false, false, null, false,
                    "Saved", PatchProfilePayload(listOf(row)), 1L, 0)
                val json = Json.encodeToString(PatchProfileExportFile(listOf(profile).toExportEntries(order)))
                assertFalse(json.contains("signature="))
                val entry = Json.decodeFromString<PatchProfileExportFile>(json).profiles.single()
                assertEquals(source.endpoint == branch, entry.canRestoreProfile(mapOf(clean to 42, branch to 43), emptySet()))
                assertEquals(source.endpoint != branch, entry.hasConflictingSources == true)
            }
        }
    }

    @Test fun literalLegacyProfileRequiresSeparateDestinationsInEitherOrder() {
        val cleanSource = remote(40, clean)
        val signedSource = remote(41, signed)
        val rows = listOf(clean, signed).mapIndexed { i, source ->
            PatchProfilePayload.Bundle(10 + i, listOf("Patch$i"),
                mapOf("Ads" to mapOf("label" to Option.SerializedValue.fromValue("value-$i"))), sourceEndpoint = source)
        }
        for (order in listOf(rows, rows.reversed())) {
            val entry = PatchProfileExportEntry("Saved", "test.app", null, createdAt = null,
                payload = PatchProfilePayload(order))
            assertNull(entry.hasConflictingSources)
            assertFalse(entry.canRestoreProfile(mapOf(signed to 41), emptySet()))
            val sources = listOf(cleanSource, signedSource)
            assertTrue(entry.canRestoreProfile(sources.associate { it.endpoint to it.uid }, emptySet()))
            val mapped = entry.payload.remapLocalBundles(sources)
            assertEquals(order.map { it.copy(bundleUid = if (it.sourceEndpoint == clean) 40 else 41) }, mapped.bundles)
            assertFalse(entry.copy(payload = PatchProfilePayload(listOf(rows.first())))
                .canRestoreProfile(sources.associate { it.endpoint to it.uid }, emptySet()))
        }
    }

    @Test fun standaloneSectionsPreserveDestinationOverridesForSparseAndFullCollisions() {
        val a = remote(10, signed)
        val other = remote(12, branch)
        val current = setOf("test.app:42:existing", "test.app:43:old")
        for (sibling in listOf(clean, "$clean&signature=other")) {
            val b = remote(11, sibling)
            for (sources in listOf(listOf(a, b, other), listOf(other, b, a))) {
                for (keys in listOf(setOf("test.app:10:a"), setOf("test.app:11:b"), setOf("test.app:10:a", "test.app:11:b"))) {
                    val json = Json.encodeToString(sectionStatesForBackup(sources, keys + "test.app:12:valid"))
                    assertFalse(json.contains("signature"))
                    val states = Json.decodeFromString<List<PatchSectionStateExport>>(json)
                    val installed = mapOf(clean to 42, branch to 43).forRecordRestore(states.mapNotNull { it.bundleSource })
                    val restored = states.map { state ->
                        val uid = requireNotNull(installed[state.bundleSource])
                        uid to patchSectionKey(state.packageName, uid, state.sectionId)
                    }
                    assertEquals(setOf("test.app:42:existing", "test.app:43:valid"), mergedSectionOverrides(
                        current, restored.map { it.second }.toSet(), restored.map { it.first }.toSet()))
                }
            }
        }
        val legacy = listOf(signed, clean, clean, branch)
        val onlySigned = mapOf(signed to 42, branch to 43).forRecordRestore(legacy)
        assertNull(onlySigned[clean])
        assertNull(onlySigned[signed])
        assertEquals(43, onlySigned[branch])
        val both = mapOf(signed to 42, clean to 44).forRecordRestore(legacy)
        assertEquals(42, both[signed])
        assertEquals(44, both[clean])
        val unique = sectionStatesForBackup(listOf(a), setOf("test.app:10:a", "test.app:10:b"))
        assertEquals(listOf(clean, clean), unique.map { it.bundleSource })
    }

    private fun savedProfile(uid: Int, endpoint: String) = PatchProfileEntity(
        uid, "test.app", null, null, null, null, false, false, null, false, "Saved$uid",
        PatchProfilePayload(listOf(PatchProfilePayload.Bundle(uid, listOf("Ads"),
            mapOf("Ads" to mapOf("label" to Option.SerializedValue.fromValue("value-$uid"))),
            sourceEndpoint = endpoint))), 1L, 0
    )

    @Test fun removedSourcesInSeparateProfilesStayDistinctAcrossBackup() {
        val first = savedProfile(10, signed)
        val control = savedProfile(12, branch)
        for (sibling in listOf(clean, "$clean&signature=other", signed)) {
            val profiles = listOf(first, savedProfile(11, sibling), control)
            for (order in listOf(profiles, profiles.reversed())) {
                val backup = PatchProfileExportFile(order.toExportEntries(emptyList()))
                val json = Json.encodeToString(backup)
                assertFalse(json.contains("signature"))
                val entries = Json.decodeFromString<PatchProfileExportFile>(json).profiles
                assertEquals(order.map { it.name }, entries.map { it.name })
                val expected = if (sibling == signed) order else listOf(control)
                for (installed in listOf(emptyMap(), mapOf(clean to 42, branch to 43))) {
                    val accepted = entries.restorableProfiles(installed, emptySet())
                    assertEquals(expected.map { it.name }, accepted.map { it.name })
                    assertEquals(expected.map { it.payload.bundles.single().options },
                        accepted.map { it.payload.bundles.single().options })
                }
                assertTrue(entries.all { (it.hasConflictingSources == true) == (sibling != signed && it.name != control.name) })
            }
        }
    }

    @Test fun distinctLegacyProfilesCannotShareOneRestoreDestination() {
        val entries = listOf(signed, clean, branch).mapIndexed { i, endpoint ->
            val saved = savedProfile(10 + i, endpoint)
            PatchProfileExportEntry(saved.name, saved.packageName, null, createdAt = null, payload = saved.payload)
        }
        for (order in listOf(entries, entries.reversed())) {
            val installed = mapOf(signed to 41, branch to 43)
            assertEquals(listOf(entries.last()), order.restorableProfiles(installed, emptySet()))
            // Another profile cannot make an ambiguous alias safe. The exact signed match is still valid.
            assertEquals(order.filterNot { it == entries[1] },
                order.restorableProfiles(installed + (clean to 42), emptySet()))
            assertEquals(order, order.restorableProfiles(emptyMap(), emptySet()))
        }
    }

    @Test fun standaloneProfileCannotMergeSourcesThatCollideDuringRedaction() {
        fun row(uid: Int, endpoint: String) = PatchProfilePayload.Bundle(
            uid, listOf("Ads"), mapOf("Ads" to mapOf("label" to Option.SerializedValue.fromValue("value-$uid"))),
            sourceEndpoint = endpoint
        )
        val existing = PatchProfileEntity(1, "test.app", null, null, null, null, false, false, null, false,
            "Saved", PatchProfilePayload(listOf(row(42, clean))), 1L, 0)
        val installed = mapOf(clean to 42)
        fun roundTrip(rows: List<PatchProfilePayload.Bundle>): PatchProfileExportEntry {
            val profiles = listOf(existing.copy(payload = PatchProfilePayload(rows)))
            val json = Json.encodeToString(PatchProfileExportFile(profiles.toExportEntries(emptyList())))
            assertFalse(json.contains("signature"))
            return Json.decodeFromString<PatchProfileExportFile>(json).profiles.single()
        }
        for (sibling in listOf(clean, "$clean&signature=other")) {
            val rows = listOf(row(10, signed), row(11, sibling))
            for (order in listOf(rows, rows.reversed())) {
                val imported = roundTrip(order)
                assertEquals(listOf(clean, clean), imported.payload.bundles.map { it.sourceEndpoint })
                val matching = listOf(imported).filter { it.canRestoreProfile(installed, emptySet()) }
                    .singleOrNull { it.name == existing.name && it.packageName == existing.packageName }
                assertEquals(existing.payload, matching?.payload ?: existing.payload)
                assertFalse(imported.canRestoreProfile(emptyMap<String, Int>(), emptySet()))
            }
        }
        // Multiple historical IDs for one literal source are still a valid merge.
        for (address in listOf(clean, signed)) {
            assertTrue(roundTrip(listOf(row(10, address), row(11, address))).canRestoreProfile(installed, emptySet()))
        }
        assertTrue(roundTrip(listOf(row(10, signed), row(11, branch))).canRestoreProfile(installed, emptySet()))
    }

    @Test fun distinctLegacyRowsUseTheirLiteralSourceAndAnUnambiguousAliasRemaps() {
        val exact = selection(10, clean, "One")
        val original = selection(11, signed, "Two").copy(source = signed)
        val legacy = PatchSelectionExportFile(bundles = listOf(exact, original))
        val sources = mapOf(clean to 40, signed to 41).forBackupRestore(legacy.bundles.mapNotNull { it.source }.toSet())
        assertEquals(listOf(40, 41), legacy.selectionRestoreTargets { sources[it.source] }.map { it.first })
        val alias = mapOf(signed to 51).withBundleExportAliases()
        val single = PatchSelectionExportFile(bundles = listOf(exact))
        assertEquals(51, single.selectionRestoreTargets { alias[it.source] }.single().first)
        assertTrue(legacy.selectionRestoreTargets { alias[it.source] }.isEmpty())
    }
}
