package app.universal.patch.manager.patcher.patch

import app.universal.patch.manager.ui.model.versionChoices
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.*
import org.junit.Test

class PatchInfoMetadataTest {
    @Test fun readableNamesPreserveSelectionAndOptionKeys() {
        val metadata = mapOf<String, Any?>(
            "name" to "Change package name [app.reseam.patches.universal.changePackageName]",
            "displayName" to "Change package name",
            "options" to listOf(mapOf("key" to "packageName", "type" to "kotlin.String"))
        )
        val patch = PatchInfo.fromMorpheMetadata(metadata, preserveDouble = true)
        assertEquals(metadata["name"], patch.name)
        assertEquals("Change package name", patch.displayName)
        assertEquals("packageName", patch.options!!.single().key)
    }

    @Test fun reseamThemeChoicesAndCustomValuePolicySurviveTheRuntimeBridge() {
        val presets = linkedMapOf("OLED" to "#000000", "Light" to "#ffffff")
        val metadata = mapOf(
            "key" to "theme",
            "type" to "kotlin.String",
            "default" to "#000000",
            "presets" to presets
        )
        val option = Option.fromMorpheMetadata(metadata + ("allowsCustom" to false), preserveDouble = true)

        assertEquals(presets, option.presets)
        assertEquals(presets.keys.toList(), option.presets!!.keys.toList())
        assertEquals("#000000", option.default)
        assertFalse(option.allowsCustom)
        assertTrue(Option.fromMorpheMetadata(metadata).allowsCustom)
    }

    @Test fun selectorUsesOneRowForEachBundlePatchKey() {
        val compatible = PatchInfo.fromMorpheMetadata(mapOf("name" to "Patch"))
        val duplicate = compatible.copy(description = "Duplicate metadata")
        val scoped = PatchBundleInfo.Scoped(
            "Bundle", null, 1, PatchBundleType.MORPHE, true,
            listOf(duplicate, compatible), listOf(compatible), listOf(duplicate), emptyList()
        )

        val selectorRows = scoped.forSelection()
        assertEquals(listOf(compatible), selectorRows.patches)
        assertEquals(listOf(compatible), selectorRows.compatible)
        assertTrue(selectorRows.incompatible.isEmpty())
        assertEquals(listOf(compatible), scoped.patchSequence(allowIncompatible = true).toList())
    }

    @Test fun selectorKeepsDifferentKeysWithTheSameReadableTitle() {
        val first = PatchInfo.fromMorpheMetadata(mapOf("name" to "first", "displayName" to "Patch"))
        val second = first.copy(name = "second")
        val scoped = PatchBundleInfo.Scoped(
            "Bundle", null, 1, PatchBundleType.RESEAM, true,
            listOf(first, second), emptyList(), emptyList(), listOf(first, second)
        ).forSelection()

        assertEquals(listOf(first, second), scoped.universal)
    }

    @Test fun bundleCategoryIsOptionalDisplayMetadata() {
        val metadata = mapOf("name" to "NewX: Remove ads")
        assertEquals(
            "NewX patches",
            PatchInfo.fromMorpheMetadata(metadata + ("category" to " NewX patches ")).category
        )
        assertNull(PatchInfo.fromMorpheMetadata(metadata + ("category" to " ")).category)
        assertNull(PatchInfo.fromMorpheMetadata(metadata).category)
    }

    @Test fun targetApkNarrowsOnlyBuildSpecificPatches() {
        fun patch(name: String, factor: String?) = PatchInfo.fromMorpheMetadata(mapOf(
            "name" to name, "compatiblePackages" to listOf(mapOf("packageName" to "test.app", "formFactor" to factor))
        ))
        val patches = listOf(patch("phone", "MOBILE"), patch("tv", "TV"), patch("shared", null))
        val bundle = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true, patches)
        val scoped = bundle.forPackage("test.app", null, apkFormFactor = "TV")
        assertEquals(listOf("tv", "shared"), scoped.patches.map { it.name })
        assertEquals(setOf("phone"), scoped.otherBuildPatches)
        assertEquals(patches, bundle.forPackage("test.app", null).patches)
    }

    @Test fun anyPackageBuildsAreScopedLikeNamedBuildsWithoutInventingAnApp() {
        fun target(pkg: String?, build: String?) = mapOf("packageName" to pkg, "formFactor" to build)
        fun patch(name: String, vararg targets: Map<String, String?>) = PatchInfo.fromMorpheMetadata(
            mapOf("name" to name, "compatiblePackages" to targets.toList()), morpheSelectionIds = true)
        val tv = patch("TV tools", target(null, "TV"))
        val mixed = patch("Tools", target(null, "MOBILE"), target("named.app", "TV"))
        val any = morpheBundle(1, tv, mixed)
        fun keys(pkg: String, build: String?) = any.forPackage(pkg, "1", apkFormFactor = build).patches.map { it.name }
        assertTrue(any.splitsBuildsOf("other.app"))
        assertEquals(listOf("TV tools", "Tools"), keys("other.app", null))
        assertEquals(listOf("TV tools"), keys("other.app", "TV"))
        assertEquals(listOf("Tools"), keys("other.app", "MOBILE"))
        assertEquals(listOf("TV tools", "Tools"), keys("named.app", "TV"))
        assertEquals(emptyList<String>(), keys("named.app", "WEARABLE"))
        val namedAndGeneric = morpheBundle(2, tv, targetPatch("phone", "MOBILE", "1", "named.app"))
        assertEquals(setOf("named.app"), namedAndGeneric.splitBuildPackages)
        assertFalse(namedAndGeneric.splitsBuildsOf("other.app"))
    }

    @Test fun versionChoicesKeepTheFallbackAndAllRecommendationsRegardlessOfRowOrder() {
        fun row(version: String?, code: Long? = null, experimental: Boolean = false, pkg: String = "app") = mapOf(
            "packageName" to pkg, "versions" to version?.let(::listOf),
            "versionCodes" to code?.let { mapOf(version to listOf(it)) },
            "experimentalVersions" to version?.takeIf { experimental }?.let(::listOf))
        val rows = listOf(row("2", 20, true), row(null), row("2", 21), row("1", 10, true), row("9", pkg = "other"))
        for (ordered in listOf(rows, rows.reversed())) {
            val patch = PatchInfo.fromMorpheMetadata(mapOf("name" to "Tools", "compatiblePackages" to ordered))
            val choices = patch.versionChoices("app")
            assertTrue(choices.supportsAllVersions)
            assertEquals(setOf("1", "2"), choices.listed.keys)
            assertEquals(setOf(20L, 21L), choices.listed.getValue("2").versionCodes)
            assertFalse(choices.listed.getValue("2").experimental)
            assertTrue(choices.listed.getValue("1").experimental)
            assertFalse(patch.versionChoices("other").supportsAllVersions)
        }
    }

    @Test fun onlyBundlesDeclaringMultipleBuildsAreNarrowed() {
        val phone = targetPatch("phone", "MOBILE", "1.0")
        val tv = targetPatch("tv", "TV", "2.0")
        val unmarked = targetPatch("unmarked", null, "2.0")
        val otherApp = targetPatch("other", "TV", "3.0", "other.app")
        val mixed = morpheBundle(1, phone, tv)
        val single = morpheBundle(2, phone, unmarked, otherApp)

        assertEquals(setOf("test.app"), mixed.splitBuildPackages)
        assertTrue(single.splitBuildPackages.isEmpty())

        val scoped = listOf(mixed, single).map { it.forPackage("test.app", "2.0", apkFormFactor = "TV") }
        assertEquals(listOf(tv), scoped[0].compatible)
        assertEquals(setOf("phone"), scoped[0].otherBuildPatches)
        assertEquals("TV", scoped[0].formFactor)
        assertEquals(listOf(unmarked), scoped[1].compatible)
        assertEquals(listOf(phone), scoped[1].incompatible)
        assertTrue(scoped[1].otherBuildPatches.isEmpty())
        assertNull(scoped[1].formFactor)
    }

    @Test fun scopedMetadataKeepsOnlyVersionsForTheMatchingBuild() {
        val phone = targetPatch("same patch", "MOBILE", "1.0")
        val tv = targetPatch("same patch", "TV", "2.0")
        val patch = phone.copy(compatiblePackages = (phone.compatiblePackages!! + tv.compatiblePackages!!).toImmutableList())
        val bundle = morpheBundle(1, patch)

        val mobile = bundle.forPackage("test.app", "1.0", apkFormFactor = "MOBILE")
        val television = bundle.forPackage("test.app", "1.0", apkFormFactor = "TV")
        assertEquals(setOf("1.0"), mobile.compatible.single().compatiblePackages!!.single().versions)
        assertEquals(setOf("2.0"), television.incompatible.single().compatiblePackages!!.single().versions)
    }

    @Test fun emptyBuildMessageRequiresAnActualBuildMismatch() {
        val phone = targetPatch("phone", "MOBILE", "1.0")
        val tv = targetPatch("tv", "TV", "2.0")
        val universal = PatchInfo.fromMorpheMetadata(mapOf("name" to "universal"))
        val otherBuilds = morpheBundle(1, phone, tv).forPackage("test.app", "1.0", apkFormFactor = "WEARABLE")
        val withFallback = morpheBundle(1, phone, tv, universal).forPackage("test.app", "1.0", apkFormFactor = "WEARABLE")
        assertEquals("WEARABLE", listOf(otherBuilds).missingBuild())
        assertNull(listOf(withFallback).missingBuild())

        val otherSource = morpheBundle(2, phone).forPackage("test.app", "1.0", apkFormFactor = "WEARABLE")
        assertNull(listOf(otherBuilds, otherSource).missingBuild())
        assertNull(emptyList<PatchBundleInfo.Scoped>().missingBuild())
        assertNull(listOf(morpheBundle(1, phone, tv).forPackage("test.app", "1.0")).missingBuild())
    }

    @Test fun versionsNamedForTwoBuildsOnlyCountEachPatchOnce() {
        val phone = targetPatch("both", "MOBILE", "1.0")
        val tv = targetPatch("both", "TV", "1.0")
        val shared = phone.copy(compatiblePackages = (phone.compatiblePackages!! + tv.compatiblePackages!!).toImmutableList())
        val newer = targetPatch("newer", "MOBILE", "2.0")

        assertEquals("2.0", suggestedMorpheVersions(listOf(shared, newer))["test.app"])
    }

    @Test fun aStableBuildWinsOverAnExperimentalDeclarationOfTheSameVersion() {
        val phone = targetPatch("both", "MOBILE", "1.0")
        val tv = targetPatch("both", "TV", "1.0")
        val experimental = tv.compatiblePackages!!.single().copy(experimentalVersions = persistentSetOf("1.0"))
        val shared = phone.copy(compatiblePackages = (listOf(experimental) + phone.compatiblePackages!!).toImmutableList())
        val newer = targetPatch("newer", "MOBILE", "2.0")
        val newerExperimental = newer.copy(compatiblePackages = persistentListOf(
            newer.compatiblePackages!!.single().copy(experimentalVersions = persistentSetOf("2.0"))
        ))

        assertEquals("1.0", suggestedMorpheVersions(listOf(shared, newerExperimental), "test.app")["test.app"])
    }

    private fun morpheBundle(uid: Int, vararg patches: PatchInfo) =
        PatchBundleInfo.Global("Bundle", null, uid, PatchBundleType.MORPHE, true, patches.toList())

    private fun targetPatch(name: String, build: String?, version: String, packageName: String = "test.app") =
        PatchInfo.fromMorpheMetadata(mapOf(
            "name" to name,
            "compatiblePackages" to listOf(mapOf("packageName" to packageName, "formFactor" to build, "versions" to listOf(version)))
        ))

    @Test fun existingRuntimesKeepTheirNames() {
        val patch = PatchInfo.fromMorpheMetadata(mapOf("name" to "GmsCore support"))
        assertEquals("GmsCore support", patch.name)
        assertEquals(patch.name, patch.displayName)
    }

    @Test fun blankReadableNameFallsBackToSelectionName() {
        val patch = PatchInfo.fromMorpheMetadata(mapOf("name" to "Patch", "displayName" to " "))
        assertEquals("Patch", patch.displayName)
    }
}
