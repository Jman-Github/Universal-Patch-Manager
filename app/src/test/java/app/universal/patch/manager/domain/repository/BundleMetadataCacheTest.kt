package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleType
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BundleMetadataCacheTest {
    @get:Rule val temp = TemporaryFolder()

    private val signer = "a".repeat(64)
    private val runtime = BundleMetadataCache.RuntimeIdentity("reseam", "test", "1.0", "/runtime.apk", 100L, 2L, "runtime-hash")
    private val key = BundleMetadataCache.Key("bundle-hash", 10, 36, "en", listOf(runtime), "RESEAM", "21", signer)
    private val entries = listOf(mapOf(
        "name" to "Patch [id]",
        "displayName" to "Display name",
        "category" to "Category",
        "use" to true,
        "compatiblePackages" to listOf(mapOf(
            "packageName" to "example.app",
            "versions" to listOf("1.0"),
            "versionCodes" to mapOf("1.0" to listOf(Long.MAX_VALUE)),
            "formFactor" to "TV"
        )),
        "options" to listOf(
            mapOf("key" to "number", "type" to "kotlin.Double", "default" to 0.123456789123, "required" to true),
            mapOf(
                "key" to "theme", "type" to "kotlin.String", "allowsCustom" to false,
                "presets" to linkedMapOf("OLED" to "#000000", "Light" to "#ffffff")
            )
        )
    ))
    private val metadata = BundleMetadata(PatchBundleType.RESEAM, entries, "Test catalog")

    @Test fun fullMetadataRoundTripsWithOptionsAndCompatibility() {
        val dir = temp.newFolder()
        assertFalse(BundleMetadataCache.hasSnapshot(dir))
        BundleMetadataCache.write(dir, key, metadata)

        assertTrue(BundleMetadataCache.hasSnapshot(dir))
        val cached = checkNotNull(BundleMetadataCache.read(dir, key))
        assertEquals("Test catalog", cached.catalogName)
        assertEquals(entries, cached.entries)
        val patch = cached.patches.single()
        assertEquals("Patch [id]", patch.name)
        assertEquals("Display name", patch.displayName)
        assertEquals("Category", patch.category)
        assertTrue(patch.supports("example.app", "1.0", Long.MAX_VALUE))
        assertEquals("TV", patch.compatiblePackages!!.single().formFactor)
        val options = patch.options!!
        assertEquals(0.123456789123, options[0].default)
        assertTrue(options[0].required)
        assertFalse(options[1].allowsCustom)
        assertEquals(listOf("OLED", "Light"), options[1].presets!!.keys.toList())
    }

    @Test fun cacheMissesAfterBundleRuntimeOrTrustChanges() {
        val dir = temp.newFolder()
        BundleMetadataCache.write(dir, key, metadata)

        val mismatches = listOf(
            key.copy(sha256 = "new-bundle"),
            key.copy(runtimes = listOf(runtime.copy(sha256 = "new-runtime"))),
            key.copy(runtimes = emptyList()),
            key.copy(managerVersion = 11),
            key.copy(androidVersion = 37),
            key.copy(language = "de"),
            key.copy(declaredType = "REVANCED"),
            key.copy(revancedPatcher = "22"),
            key.copy(reseamSigner = null),
            key.copy(reseamSigner = "b".repeat(64))
        )
        mismatches.forEach { assertNull(BundleMetadataCache.read(dir, it)) }

        val unpinnedDir = temp.newFolder()
        BundleMetadataCache.write(unpinnedDir, key.copy(reseamSigner = null), metadata)
        assertFalse(unpinnedDir.resolve("patch-metadata.json").exists())
    }

    @Test fun rejectsCorruptionAndUnsupportedSchemas() {
        val dir = temp.newFolder()
        BundleMetadataCache.write(dir, key, metadata)
        val file = dir.resolve("patch-metadata.json")
        val original = file.readText()
        file.writeText(original.replace("Display name", "Corrupted patch"))
        assertNull(BundleMetadataCache.read(dir, key))
        file.writeText(original.replace("\"schema\":1", "\"schema\":999"))
        assertNull(BundleMetadataCache.read(dir, key))
        file.writeText("{")
        assertNull(BundleMetadataCache.read(dir, key))
    }

    @Test fun failedReloadInvalidatesBothSnapshotsForTheSameArchive() {
        val dir = temp.newFolder()
        val stamp = BundleFileStamp(100L, 200L)
        val info = PatchBundleInfo.Global("Bundle", "v1", 1, PatchBundleType.RESEAM, true, metadata.patches)
        PatchableAppCache.write(dir, stamp, info)
        BundleMetadataCache.write(dir, key, metadata)
        assertNotNull(PatchableAppCache.read(dir, stamp, 1, "Bundle", true))
        assertNotNull(BundleMetadataCache.read(dir, key))

        PatchableAppCache.invalidate(dir)
        BundleMetadataCache.invalidate(dir)

        assertNull(PatchableAppCache.read(dir, stamp, 1, "Bundle", true))
        assertNull(BundleMetadataCache.read(dir, key))
    }

    @Test fun previewRetainsMorpheBuildsAndReadsOlderSnapshots() {
        val dir = temp.newFolder()
        val stamp = BundleFileStamp(100L, 200L)
        val tv = metadata.patches.single()
        val phone = tv.copy(
            name = "Phone patch",
            compatiblePackages = persistentListOf(tv.compatiblePackages!!.single().copy(formFactor = "MOBILE"))
        )
        val info = PatchBundleInfo.Global("Bundle", null, 1, PatchBundleType.MORPHE, true, listOf(tv, phone))
        PatchableAppCache.write(dir, stamp, info)

        fun readPreview() = checkNotNull(PatchableAppCache.read(dir, stamp, 1, "Bundle", true))
        val preview = readPreview()
        assertEquals(setOf("example.app"), preview.splitBuildPackages)
        assertEquals(listOf(tv.name), preview.forPackage("example.app", "1.0", apkFormFactor = "TV").patches.map { it.name })

        val file = dir.resolve("patchable-apps.json")
        file.writeText(file.readText().replace(Regex(",\"formFactor\":\"(?:TV|MOBILE)\""), ""))
        assertTrue(readPreview().splitBuildPackages.isEmpty())
        PatchableAppCache.write(dir, stamp, info)
        assertEquals(setOf("example.app"), readPreview().splitBuildPackages)
    }

    @Test fun previewRejectsAnOldStampAndDoesNotRewriteUnchangedData() {
        val dir = temp.newFolder()
        val stamp = BundleFileStamp(100L, 200L)
        val info = PatchBundleInfo.Global("Bundle", "v1", 1, PatchBundleType.RESEAM, true, metadata.patches)
        PatchableAppCache.write(dir, stamp, info)
        val preview = checkNotNull(PatchableAppCache.read(dir, stamp, 1, "Renamed", true))
        assertEquals("Renamed", preview.name)
        assertEquals("v1", preview.version)
        assertNull(PatchableAppCache.read(dir, stamp.copy(lastModified = 201L), 1, "Bundle", true))

        val file = dir.resolve("patchable-apps.json")
        assertTrue(file.setLastModified(123000L))
        val timestamp = file.lastModified()
        PatchableAppCache.write(dir, stamp, info)
        assertEquals(timestamp, file.lastModified())
        assertEquals(listOf(file), dir.listFiles()!!.toList())
    }
}
