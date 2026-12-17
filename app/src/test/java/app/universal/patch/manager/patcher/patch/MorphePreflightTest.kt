package app.universal.patch.manager.patcher.patch

import app.universal.patch.manager.data.room.options.Option
import app.universal.patch.manager.data.room.profile.PatchProfilePayload
import app.universal.patch.manager.domain.repository.toConfiguration
import app.universal.patch.manager.ui.model.DownloadPatchScope
import app.universal.patch.manager.ui.model.forPreflight
import app.universal.patch.manager.ui.model.missingDownloadOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MorphePreflightTest {
    private fun row(id: String, build: String, vararg former: String, name: String = "Ads") = mapOf(
        "name" to name, "selectionId" to id, "formerSelectionIds" to former.toList(),
        "compatiblePackages" to listOf(mapOf("packageName" to "pkg", "formFactor" to build, "versions" to listOf("1"))),
        "options" to listOf("color", "size").map { mapOf("key" to it, "type" to "kotlin.String") }
    )

    private fun bundle(vararg rows: Map<String, Any?>) = PatchBundleInfo.Global(
        "Bundle", null, 1, PatchBundleType.MORPHE, true, BundleMetadata(PatchBundleType.MORPHE, rows.toList()).patches
    )

    @Test fun preflightCanonicalizesKnownKeysOnBothWarningChoicesAndKeepsExplicitIncompatiblePatches() {
        val source = bundle(row("tv", "TV", "previous-tv", "previous-tv"), row("phone", "MOBILE"))
        val scope = source.forPackage("pkg", "2", apkFormFactor = "TV")
        assertEquals(listOf("tv"), scope.incompatible.map { it.name })
        val known = mapOf(1 to setOf("Ads", "previous-tv", "tv"))
        val clean = known.resolveForPreflight(mapOf(1 to scope))
        assertTrue(clean.missing.isEmpty())
        assertEquals(mapOf(1 to setOf("tv")), clean.available)
        val mixed = mapOf(1 to (known.getValue(1) + "deleted"), 2 to setOf("previous-tv"))
            .resolveForPreflight(mapOf(1 to scope))
        assertEquals(setOf("deleted", "previous-tv"), mixed.missing)
        assertEquals(clean.available, mixed.available) // Remove missing
        assertEquals(mapOf(1 to setOf("tv", "deleted"), 2 to setOf("previous-tv")), mixed.requested) // Keep the original request for review
    }

    @Test fun aDownloadedBuildCannotTurnAnEligibleTargetIntoAnImplicitOverride() {
        val mixed = row("mixed", "TV") + ("compatiblePackages" to listOf(
            mapOf("packageName" to null, "formFactor" to "MOBILE"),
            mapOf("packageName" to "pkg", "formFactor" to "TV", "versions" to listOf("2"))
        ))
        val source = bundle(mixed)
        val selection = mapOf(1 to setOf("mixed"))
        assertEquals("mixed", source.forPackage("pkg", "1").compatible.single().name)
        fun resolve(build: String, incompatible: Boolean, universal: Boolean): PreflightPatchSelection {
            val scoped = source.forPackage("pkg", "1", apkFormFactor = build)
                .forPreflight(universal, downloadScope = null, checkDownloadedVersion = !incompatible)
            return selection.resolveForPreflight(mapOf(1 to scoped))
        }
        for (blocked in listOf(resolve("TV", false, true), resolve("MOBILE", true, false))) {
            assertEquals(false, blocked.canProceed)
            assertTrue(blocked.available.isEmpty())
            assertEquals(setOf("mixed"), blocked.missing)
        }
        assertEquals(selection, resolve("TV", true, false).available)
        assertEquals(selection, resolve("MOBILE", false, true).available)
    }

    @Test fun attachedTvCannotRequireAHiddenWildcardOrReassignItsAliases() {
        val mixed = row("mixed", "MOBILE", "shared") + mapOf(
            "compatiblePackages" to listOf(
                mapOf("packageName" to "pkg", "formFactor" to "MOBILE"),
                mapOf("packageName" to null, "formFactor" to "TV"),
            ),
            "availability" to mapOf("STANDARD" to "REQUIRED"),
        )
        val source = bundle(row("visible", "TV", "shared"), mixed)
        val tv = source.forPackage("pkg", "1", apkFormFactor = "TV")
        assertEquals("mixed", tv.universal.single().name)
        val request = mapOf(1 to setOf("visible"))
        fun run(allowUniversal: Boolean, scope: DownloadPatchScope?): Map<Int, Set<String>> {
            val eligible = tv.forPreflight(allowUniversal, scope)
            val resolved = request.resolveForPreflight(mapOf(1 to eligible))
            return resolved.available.applyAvailability(PatchInstallerType.STANDARD,
                mapOf(1 to eligible.patchSequence(false).associateBy { it.name }))
        }
        assertEquals(request, run(false, null))
        assertEquals(request, run(false, DownloadPatchScope(allowUniversal = true)))
        assertEquals(request, run(true, DownloadPatchScope(allowUniversal = false)))
        assertEquals(mapOf(1 to setOf("visible", "mixed")), run(true, null))
        val hidden = tv.forPreflight(false, null)
        val aliases = mapOf(1 to setOf("Ads", "shared", "mixed")).resolveForPreflight(mapOf(1 to hidden))
        assertEquals(setOf("Ads", "shared", "mixed"), aliases.missing)
        assertEquals(false, aliases.canProceed)
        val mobile = source.forPackage("pkg", "1", apkFormFactor = "MOBILE").forPreflight(false, null)
        assertEquals("mixed", mobile.compatible.single().name)

        // Explicit version overrides on local/installed inputs are independent of wildcard visibility.
        val override = source.forPackage("pkg", "2", apkFormFactor = "TV").forPreflight(false, null)
        assertEquals(request, request.resolveForPreflight(mapOf(1 to override)).available)
        val unscoped = bundle(mapOf("name" to "Universal")).forPackage("pkg", "1")
        assertTrue(unscoped.forPreflight(false, null).patches.isEmpty())
    }

    @Test fun defaultsRestoredForTheDownloadedApkRequireTheirOwnOptions() {
        val tvRow = row("tv", "TV") + ("options" to listOf(
            mapOf("key" to "color", "type" to "kotlin.String", "required" to true)
        ))
        val tv = bundle(tvRow, row("phone", "MOBILE")).forPackage("pkg", "1", apkFormFactor = "TV")
        val scope = mapOf(1 to tv)
        val request = DownloadPatchScope(editedBuilds = mapOf(1 to setOf("TV")))
        val actual = request.resolve(mapOf(1 to setOf("phone")), scope) { mapOf(1 to setOf("tv")) }
        assertEquals(mapOf(1 to setOf("tv")), actual)
        assertEquals(listOf(tv.patches.single().displayName), actual.missingDownloadOptions(scope, emptyMap()))
        val set = mapOf(1 to mapOf("tv" to mapOf("color" to "blue")))
        assertTrue(actual.missingDownloadOptions(scope, set).isEmpty())
    }

    @Test fun missingMorpheKeysCannotBeSentToTheStrictRuntime() {
        val mobile = bundle(row("phone", "MOBILE", name = "Mobile ads"), row("tv", "TV", name = "TV ads"))
            .forPackage("pkg", "1", apkFormFactor = "MOBILE")
        val keys = mobile.narrowDownloadedVariants(setOf("phone", "tv"))
        val plan = mapOf(1 to keys).resolveForPreflight(mapOf(1 to mobile))
        assertEquals(setOf("tv"), plan.missing)
        assertEquals(mapOf(1 to setOf("phone")), plan.available)
        assertEquals(false, plan.canProceed)
        assertTrue(plan.available.resolveForPreflight(mapOf(1 to mobile)).canProceed)
    }

    @Test fun aMissingKeyInAnotherEngineDoesNotBlockProceedForKnownMorpheKeys() {
        val mobile = bundle(row("phone", "MOBILE")).forPackage("pkg", "1")
        val legacy = mobile.copy(uid = 2, bundleType = PatchBundleType.REVANCED)
        val plan = mapOf(1 to setOf("phone"), 2 to setOf("removed"))
            .resolveForPreflight(mapOf(1 to mobile, 2 to legacy))
        assertEquals(setOf("removed"), plan.missing)
        assertTrue(plan.canProceed)
    }

    @Test fun ambiguousOldKeysNeverBindToOneVariantOrAcquireItsOptions() {
        val unknownBuild = bundle(row("tv", "TV", "shared"), row("phone", "MOBILE", "shared"))
            .forPackage("pkg", "1")
        val saved = mapOf(1 to setOf("Ads", "shared", "tv"))
        val plan = saved.resolveForPreflight(mapOf(1 to unknownBuild))
        assertEquals(setOf("Ads", "shared"), plan.missing)
        assertEquals(mapOf(1 to setOf("tv")), plan.available)
        assertEquals(saved, plan.requested)
        assertEquals(false, plan.canProceed)
        val values = mapOf("size" to "x")
        assertTrue(unknownBuild.resolveStoredOptions(mapOf("Ads" to values, "shared" to values)).isEmpty())
    }

    @Test fun submittedOptionsUseOnlyScopedIdsAndCurrentKeysWinIncludingNull() {
        val tv = bundle(row("tv", "TV", "previous-tv"), row("phone", "MOBILE", "previous-phone"))
            .forPackage("pkg", "1", apkFormFactor = "TV")
        val values = listOf(
            "Ads" to mapOf("color" to "red"),
            "previous-tv" to mapOf("size" to "large", "obsolete" to 9),
            "tv" to mapOf("color" to null),
            "previous-phone" to mapOf("size" to "wrong build"),
            "deleted" to mapOf("color" to "missing patch")
        )
        for (order in listOf(values, values.reversed())) {
            assertEquals(mapOf("tv" to mapOf("color" to null, "size" to "large")), tv.resolveStoredOptions(order.toMap()))
        }
    }

    @Test fun conflictingHistoricalOptionsMatchRuntimeOrderInProfilesAndPicker() {
        val tv = bundle(row("tv", "TV", "old-tv"), row("phone", "MOBILE"))
            .forPackage("pkg", "1", apkFormFactor = "TV")
        val named = "Ads" to mapOf("color" to "blue")
        val former = "old-tv" to mapOf("color" to "red")
        val expected = mapOf("tv" to mapOf("color" to "red"))
        for (options in listOf(mapOf(named, former), mapOf(former, named))) {
            assertEquals(expected, tv.resolveStoredOptions(options))
            val serialized = options.mapValues { (_, values) -> values.mapValues { Option.SerializedValue.fromValue(it.value) } }
            val profile = PatchProfilePayload(listOf(PatchProfilePayload.Bundle(1, listOf("tv"), serialized)))
            assertEquals(expected, profile.toConfiguration(mapOf(1 to tv), emptyMap()).options[1])
        }
    }

    @Test fun setupDoesNotSilentlyPatchOnlyTheCommonPartOfAWrongBuildRequest() {
        val global = bundle(row("tv", "TV"), row("phone", "MOBILE", "old-phone"), mapOf("name" to "Common"))
        val tv = listOf(global.forPackage("pkg", "1", apkFormFactor = "TV"))
        fun blocked(vararg keys: String) = mapOf(1 to keys.toSet()).needsMatchingMorpheBuild(tv)
        assertTrue(blocked("old-phone", "Common"))
        assertTrue(blocked("phone", "Common"))
        assertEquals(false, blocked("tv", "phone", "Common")) // Both siblings requested; this APK identifies one.
        assertEquals(false, blocked("Ads", "Common")) // The former plain name now uniquely identifies the TV row.
        assertEquals(false, blocked("Common"))
    }

    @Test fun downloadedBuildNarrowsOnlyProvenSiblingsIncludingTheirFormerIds() {
        val source = bundle(
            row("tv", "TV", "old-tv"), row("phone", "MOBILE", "old-phone", "shared-hidden"),
            row("other", "MOBILE", "old-other", "shared-hidden", name = "Other")
        )
        val tv = source.forPackage("pkg", "1", apkFormFactor = "TV")
        fun narrow(vararg keys: String) = tv.narrowDownloadedVariants(keys.toSet())
        assertEquals(setOf("old-tv"), narrow("old-tv", "old-phone", "phone"))
        assertEquals(setOf("Ads"), narrow("Ads", "old-phone"))
        assertEquals(setOf("old-phone"), narrow("old-phone"))
        assertEquals(setOf("tv", "old-other", "shared-hidden", "deleted"), narrow("tv", "old-other", "shared-hidden", "deleted"))
    }
}
