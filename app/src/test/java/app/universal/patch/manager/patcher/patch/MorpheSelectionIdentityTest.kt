package app.universal.patch.manager.patcher.patch

import app.universal.patch.manager.data.room.options.Option.SerializedValue
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.toConfiguration
import app.universal.patch.manager.ui.viewmodel.forCurrentBuild
import app.universal.patch.manager.ui.viewmodel.recommendationSelection
import org.junit.Assert.*
import org.junit.Test

class MorpheSelectionIdentityTest {
    private fun row(id: String, factor: String) = mapOf(
        "name" to "Ads", "selectionId" to id,
        "compatiblePackages" to listOf(mapOf("packageName" to "test.app", "formFactor" to factor))
    )

    @Test fun morpheDoubleOptionsKeepPrecisionAcrossMetadataAndSavedProfile() {
        val value = 1.0000000000000002
        val schemas = listOf(mapOf("key" to "scale", "type" to "kotlin.Double", "default" to value),
            mapOf("key" to "scales", "type" to "kotlin.collections.List<kotlin.Double>", "default" to listOf(value)))
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, listOf(mapOf("name" to "Scale", "options" to schemas))).patches)
        val values = mapOf("scale" to value, "scales" to listOf(value))
        assertEquals(values, bundle.patches.single().options!!.associate { it.key to it.default })
        val profile = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, listOf("Scale"),
            mapOf("Scale" to values.mapValues { SerializedValue.fromValue(it.value) }))))
        assertEquals(values, profile.toConfiguration(mapOf(1 to bundle.forPackage("test.app", null)), emptyMap())
            .options[1]?.get("Scale"))
    }

    @Test fun sameNameRowsKeepRuntimeIdsAcrossReorderingAndFiltering() {
        val phone = row("phone-id", "MOBILE")
        val tv = row("tv-id", "TV")
        for (order in listOf(listOf(phone, tv), listOf(tv, phone))) {
            val metadata = BundleMetadata(PatchBundleType.MORPHE, order)
            val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true, metadata.patches)
            val unknown = bundle.forPackage("test.app", null)
            assertEquals(setOf("phone-id", "tv-id"), unknown.forSelection().patches.map { it.name }.toSet())
            assertNull(unknown.storedPatchIndex["Ads"])
            val selected = bundle.forPackage("test.app", null, apkFormFactor = "TV")
            assertEquals("Ads", selected.forSelection().patches.single().displayName)
            assertEquals("tv-id", selected.storedPatchIndex.getValue("Ads").name)
            assertEquals("tv-id", selected.storedPatchIndex.getValue("tv-id").name)
            assertNull(selected.storedPatchIndex["phone-id"])
            assertEquals(setOf("phone-id"), selected.otherBuildPatches)
            assertEquals(setOf("tv-id"), selected.narrowDownloadedVariants(setOf("tv-id", "phone-id")))
            // A TV download must not substitute its patch for a phone-only request.
            assertEquals(setOf("phone-id"), selected.narrowDownloadedVariants(setOf("phone-id")))
        }
    }

    @Test fun recommendationFallsBackToItsOwnDefaultsWhenOnlyAnotherBuildWasRemembered() {
        val metadata = BundleMetadata(PatchBundleType.MORPHE, listOf(
            row("phone", "MOBILE"), row("tv", "TV"), mapOf("name" to "Common", "use" to false)))
        val first = PatchBundleInfo.Global("A", null, 1, PatchBundleType.MORPHE, true, metadata.patches)
        val tv = first.forPackage("test.app", null, apkFormFactor = "TV")
        val other = first.copy(uid = 2).forPackage("test.app", null, apkFormFactor = "TV")
        val edited = mapOf(1 to setOf("TV"), 2 to setOf("TV"))
        val bundles = listOf(tv, other)
        fun recommend(keys: Set<String>) = tv.recommendationSelection(keys, false)
            .forCurrentBuild(bundles, edited).patches(bundles, false, PatchInstallerType.STANDARD, true, false)
        assertEquals(mapOf(1 to setOf("tv")), recommend(setOf("phone")))
        assertEquals(mapOf(1 to setOf("Common")), recommend(setOf("phone", "Common")))
        assertTrue(tv.recommendationSelection(setOf("phone"), false).patchSelection.needsMatchingMorpheBuild(bundles))
        val unknown = first.forPackage("test.app", null)
        assertEquals(setOf("Ads"), unknown.recommendationSelection(setOf("Ads"), false).patchSelection[1])
    }

    @Test fun savedProfilesMoveOptionsOnlyToTheSingleMatchingBuild() {
        val shape = "options" to listOf(mapOf("key" to "color", "type" to "kotlin.String"))
        val metadata = BundleMetadata(PatchBundleType.MORPHE, listOf(row("phone-id", "MOBILE") + shape, row("tv-id", "TV") + shape))
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true, metadata.patches)
        val profile = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, listOf("Ads"),
            mapOf("Ads" to mapOf("color" to SerializedValue.fromValue("blue"))))))
        fun restore(factor: String?) = profile.toConfiguration(mapOf(1 to bundle.forPackage("test.app", null, apkFormFactor = factor)), emptyMap())
        val known = restore("TV")
        assertEquals(setOf("tv-id"), known.selection[1])
        assertEquals(mapOf("tv-id" to mapOf("color" to "blue")), known.options[1])
        val unknown = restore(null)
        assertTrue(unknown.options.isEmpty())
        assertEquals(setOf(1), unknown.changedBundles)
        assertEquals(setOf("Ads"), unknown.selection[1]) // pending, not either canonical ID
        val tv = bundle.forPackage("test.app", null, apkFormFactor = "TV")
        assertEquals(known.options, unknown.pendingOptions!!.toConfiguration(mapOf(1 to tv), emptyMap()).options)
        assertEquals(setOf("tv-id"), tv.resolveStoredSelection(unknown.selection.getValue(1)))
        val mixed = mapOf(1 to setOf("Ads", "explicit-choice"))
        assertTrue(mixed.needsMatchingMorpheBuild(listOf(bundle.forPackage("test.app", null))))
        assertFalse(mixed.needsMatchingMorpheBuild(listOf(tv)))
    }

    @Test fun wrongBuildAndItsOldIdsRemainPendingInsteadOfFallingBackToDefaults() {
        val phone = row("phone-id", "MOBILE") + ("formerSelectionIds" to listOf("old-phone"))
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, listOf(phone, row("tv-id", "TV"))).patches)
        val tv = bundle.forPackage("test.app", null, apkFormFactor = "TV")
        val profile = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, listOf("old-phone"), emptyMap())))
        val saved = profile.toConfiguration(mapOf(1 to tv), emptyMap()).selection.getValue(1)
        assertEquals(setOf("old-phone"), saved)
        assertTrue(tv.resolveStoredSelection(saved).isEmpty())
        assertEquals(setOf("phone-id", "old-phone"), tv.otherBuildPatches)
        assertEquals(setOf("phone-id"), bundle.forPackage("test.app", null, apkFormFactor = "MOBILE").resolveStoredSelection(saved))
    }

    @Test fun canonicalOptionsWinOnlyForTheSameKeyIncludingExplicitNull() {
        val schema = "options" to listOf("color", "size").map { mapOf("key" to it, "type" to "kotlin.String") }
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true,
            BundleMetadata(PatchBundleType.MORPHE, listOf(row("tv-id", "TV") + schema, row("phone-id", "MOBILE"))).patches)
        val legacy = "Ads" to mapOf("color" to SerializedValue.fromValue("old"), "size" to SerializedValue.fromValue("large"))
        val canonical = "tv-id" to mapOf("color" to SerializedValue.fromValue(null))
        for (order in listOf(mapOf(legacy, canonical), mapOf(canonical, legacy))) {
            val profile = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, listOf("tv-id"), order)))
            val restored = profile.toConfiguration(mapOf(1 to bundle.forPackage("test.app", null, apkFormFactor = "TV")), emptyMap())
            assertEquals(mapOf("color" to null, "size" to "large"), restored.options[1]?.get("tv-id"))
        }
    }

    @Test fun legacyNamesCanRepeatOnlyAcrossDisjointPackages() {
        fun ads(vararg packages: String?) = mapOf("name" to "Ads",
            "compatiblePackages" to packages.map { mapOf("packageName" to it) })
        val first = ads("com.example.a", "com.example.a") + ("description" to "A")
        val second = ads("com.example.b") + ("description" to "B")
        for (order in listOf(listOf(first, second), listOf(second, first))) {
            val metadata = BundleMetadata(PatchBundleType.MORPHE, order + mapOf("name" to "Common"))
            val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true, metadata.patches)
            for ((pkg, expected) in listOf("com.example.a" to "A", "com.example.b" to "B")) {
                val scoped = bundle.forPackage(pkg, null)
                assertEquals(expected, scoped.storedPatchIndex.getValue("Ads").description)
                assertEquals(setOf("Ads"), scoped.resolveStoredSelection(setOf("Ads")))
            }
            assertEquals("Common", bundle.forPackage("other", null).patches.single().name)
        }
        val id = "selectionId" to "Ads"
        for (conflict in listOf(ads("com.example.b", "com.example.a"), ads(null, "com.example.b"),
            ads(), mapOf("name" to "Ads"), second + id)) {
            assertThrows(IllegalArgumentException::class.java) {
                BundleMetadata(PatchBundleType.MORPHE, listOf(first, conflict))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BundleMetadata(PatchBundleType.MORPHE, listOf(first + id, second + id))
        }
    }

    @Test fun oldRuntimeCanStillSupplyUniqueNamesButNotAmbiguousOnes() {
        val name = mapOf("name" to "Ads")
        assertEquals("Ads", BundleMetadata(PatchBundleType.MORPHE, listOf(name)).patches.single().name)
        assertThrows(IllegalArgumentException::class.java) { BundleMetadata(PatchBundleType.MORPHE, listOf(name, name)) }
    }
}
