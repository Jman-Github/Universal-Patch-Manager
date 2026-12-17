package app.universal.patch.manager.patcher.split

import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SplitManifestInspectorTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun apk(split: String? = null, dexFirst: Boolean = false, comment: String = ""): ByteArray {
        val manifest = AndroidManifestBlock().apply {
            getOrCreateElement("manifest")
            packageName = "test.splits"
            versionCode = 1
            if (split != null) setSplit(split, true)
            refreshFull()
        }.bytes
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.setComment(comment)
                val entries = linkedMapOf<String, ByteArray>()
                if (dexFirst) entries["classes.dex"] = ByteArray(1024 * 1024)
                entries["AndroidManifest.xml"] = manifest
                // Inspection must never load this deliberately invalid resource table.
                entries["resources.arsc"] = byteArrayOf(1, 2, 3)
                entries.forEach { (name, data) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    private fun archive(vararg entries: Pair<String, ByteArray>): File =
        temporary.newFile("bundle.apks").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                entries.forEach { (name, data) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
                }
            }
        }

    @Test fun genericZipWithOnlySplitLikeNamesUsesTheActualBase() {
        val zip = archive("split_base.apk" to apk(), "split_config.en.apk" to apk("config.en"))
            .renameToZip()
        val expected = setOf("split_base.apk", "split_config.en.apk")
        assertEquals(expected, SplitApkPreparer.splitApkEntryNames(zip))
        assertEquals(expected, SplitApkPreparer.splitApkEntryNames(zip,
            openArchive = { throw java.io.IOException("open failed: ENODEV (No such device)") }))
    }

    @Test fun genericZipWithOnlyConfigurationSplitsIsNotAnInstallSet() {
        val zip = archive("split_config.fr.apk" to apk("config.fr"), "split_config.en.apk" to apk("config.en"))
            .renameToZip()
        assertTrue(SplitApkPreparer.splitApkEntryNames(zip).isEmpty())
        assertTrue(SplitApkPreparer.splitApkEntryNames(zip,
            openArchive = { throw java.io.IOException("open failed: ENODEV (No such device)") }).isEmpty())
    }

    private fun File.renameToZip() = resolveSibling("input.zip").also { check(renameTo(it)) }

    @Test fun defaultBaseExtractionIgnoresEmbeddedHelperAndStandaloneAlternatives() {
        val actual = apk()
        val zip = archive("splits/test.apk" to actual, "splits/base.apk" to apk("chat"),
            "standalones/alt.apk" to apk(comment = "standalone"), "assets/helper.apk" to apk(comment = "helper"))
        assertArrayEquals(actual, SplitApkFiles.baseApk(zip, temporary.newFolder()).readBytes())
    }

    @Test fun selectsBaseByManifestInsteadOfFilenameAndDoesNotLoadResources() {
        val directory = temporary.newFolder()
        directory.resolve("base.apk").writeBytes(apk("feature"))
        directory.resolve("app.apk").writeBytes(apk())
        assertEquals(listOf("app.apk", "base.apk"), SplitManifestInspector.directoryOrder(directory))
    }

    @Test fun installExtractionUsesTheManifestEvenWhenASplitIsNamedBase() = kotlinx.coroutines.runBlocking {
        val source = archive("splits/base.apk" to apk("feature"), "splits/test.splits.apk" to apk())
        val target = temporary.newFolder()
        val files = SplitApkPreparer.extractForInstall(source, target)
        assertEquals(listOf("test.splits.apk", "base.apk"), files.map(File::getName))
    }

    @Test fun installFiltersOnlyApplyToOptionalModules() = kotlinx.coroutines.runBlocking {
        val source = archive("splits/base.apk" to apk("feature"), "splits/release.apk" to apk(),
            "splits/config.apk" to apk("config.en"))
        val baseOnly = SplitApkPreparer.extractForInstall(source, temporary.newFolder(), emptySet())
        assertEquals(listOf("release.apk"), baseOnly.map(File::getName))
        val selected = SplitApkPreparer.extractForInstall(source, temporary.newFolder(), setOf("BASE"))
        assertEquals(listOf("release.apk", "base.apk"), selected.map(File::getName))
    }

    @Test fun installExtractionKeepsTheBaseAheadOfConfigsAndSkipsStandaloneAlternatives() = kotlinx.coroutines.runBlocking {
        val source = archive("splits/base-en.apk" to apk("config.en"), "splits/base-master.apk" to apk(),
            "standalones/standalone-arm64_v8a.apk" to apk())
        val files = SplitApkPreparer.extractForInstall(source, temporary.newFolder())
        assertEquals(listOf("base-master.apk", "base-en.apk"), files.map(File::getName))
    }

    @Test fun inspectsNestedManifestsWithoutExtractingFullComponents() {
        val source = archive("splits/config.en.apk" to apk("config.en"), "splits/app.apk" to apk())
        val before = temporary.root.listFiles()!!.map { it.name }.toSet()
        assertEquals(listOf("app.apk", "config.en.apk"),
            SplitManifestInspector.archiveOrder(source, linkedSetOf("splits/config.en.apk", "splits/app.apk")))
        assertEquals(before, temporary.root.listFiles()!!.map { it.name }.toSet())
    }

    @Test fun cachedAndPickedMetadataUseTheRealBaseEvenWhenAFeatureIsCalledBase() = kotlinx.coroutines.runBlocking {
        val realBase = apk()
        val source = archive("splits/base.apk" to apk("feature"), "splits/main.apk" to realBase)
        val cache = temporary.newFolder()
        assertArrayEquals(realBase, SplitApkFiles.baseApk(source, cache).readBytes())
        val picked = requireNotNull(SplitApkInspector.extractRepresentativeApk(source, temporary.newFolder()))
        try { assertArrayEquals(realBase, picked.file.readBytes()) } finally { picked.cleanup() }
    }

    @Test fun unrelatedApkBasenamesDoNotCollideWithSelectedModules() = kotlinx.coroutines.runBlocking {
        val base = apk()
        val source = archive("assets/base.apk" to byteArrayOf(1), "splits/base.apk" to base,
            "splits/chat.apk" to apk("chat"), "standalones/base.apk" to apk())
        val selected = SplitApkPreparer.splitApkEntryNames(source)
        val picked = requireNotNull(SplitApkInspector.extractRepresentativeApk(source, temporary.newFolder()))
        try { assertArrayEquals(base, picked.file.readBytes()) } finally { picked.cleanup() }
        assertEquals("splits/base.apk", SplitApkInspector.selectBestEntryName(true, 10, {}, {}, {}, source, selected))
    }

    @Test fun streamingMetadataUsesManifestsAndRejectsMultipleBases() {
        val base = apk()
        val source = archive("base.apk" to apk("feature", dexFirst = true), "real.apk" to base, "other.apk" to base)
        fun select(vararg entries: String) = SplitApkInspector.selectBestEntryName(
            true, 10, {}, SplitApkPreparer::requireSupportedSplitEntry, {}, source, entries.toSet()
        )
        assertEquals("real.apk", select("base.apk", "real.apk"))
        assertThrows(IllegalArgumentException::class.java) { select("base.apk", "real.apk", "other.apk") }
        assertThrows(IllegalArgumentException::class.java) { select("base.apk", "real.apk", "absent.apk") }
        assertNull(select("base.apk"))
    }

    @Test fun baseCacheUpdatesWhenArchiveChangesWithSameLengthAndTimestamp() {
        val source = temporary.newFile("original.apks")
        val cache = temporary.newFolder()
        fun replace(base: ByteArray) = ZipOutputStream(source.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("base.apk").apply {
                method = ZipEntry.STORED; size = base.size.toLong()
                crc = java.util.zip.CRC32().also { it.update(base) }.value
            })
            zip.write(base); zip.closeEntry()
        }
        val old = apk(comment = "first")
        val new = apk(comment = "other")
        replace(old)
        val length = source.length(); val time = source.lastModified()
        val first = SplitApkFiles.baseApk(source, cache)
        assertArrayEquals(old, first.readBytes())
        replace(new)
        assertEquals(length, source.length())
        assertTrue(source.setLastModified(time))
        val second = SplitApkFiles.baseApk(source, cache)
        assertEquals(first, second)
        assertArrayEquals(new, second.readBytes())
    }

    @Test fun displayPreviewLoadsTheManifestBaseBeforeDeviceConfigs() {
        val realBase = apk()
        val config = apk("config.en")
        val source = archive("splits/base.apk" to apk("feature"), "splits/config.en.apk" to config,
            "splits/release.apk" to realBase, "standalones/alternate.apk" to apk())
        val files = SplitArchiveDisplayResolver.extractRelevantApks(source, temporary.newFolder()) {
            setOf("splits/config.en.apk")
        }
        assertEquals(2, files.size)
        assertArrayEquals(realBase, files[0].readBytes())
        assertArrayEquals(config, files[1].readBytes())
    }

    @Test fun baseMetadataCacheSupportsNoncanonicalBaseNames() {
        val base = apk()
        val source = archive("app.apk" to base, "config.en.apk" to apk("config.en"))
        val original = source.readBytes()
        val cached = SplitApkFiles.baseApk(source, temporary.newFolder())
        assertArrayEquals(base, cached.readBytes())
        assertArrayEquals(original, source.readBytes())
    }

    @Test fun baseMetadataCacheIgnoresApkResourcesOutsideTheComponentSet() {
        val base = apk()
        val source = archive(
            "splits/app.apk" to base,
            "splits/config.en.apk" to apk("config.en"),
            "assets/base.apk" to byteArrayOf(1, 2, 3)
        )
        val cached = SplitApkFiles.baseApk(
            source,
            temporary.newFolder(),
            SplitApkPreparer.splitApkEntryNames(source)
        )
        assertArrayEquals(base, cached.readBytes())
    }

    @Test fun findsManifestAfterDexEntry() {
        val source = archive("base.apk" to apk(dexFirst = true))
        assertEquals(listOf("base.apk"), SplitManifestInspector.archiveOrder(source, setOf("base.apk")))
    }

    @Test fun cancellationWhileSkippingEarlierDexEntryPropagates() {
        val source = archive("base.apk" to apk(dexFirst = true))
        var checkpoints = 0
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            SplitManifestInspector.archiveOrder(source, setOf("base.apk")) {
                if (++checkpoints > 10) throw kotlinx.coroutines.CancellationException("cancelled")
            }
        }
        assertTrue(source.delete()) // All archive streams have been closed.
    }

    @Test fun rejectsAmbiguousBase() {
        val source = archive("base.apk" to apk(), "other.apk" to apk())
        assertThrows(IllegalArgumentException::class.java) {
            SplitManifestInspector.archiveOrder(source, setOf("base.apk", "other.apk"))
        }
    }

    @Test fun rejectsMissingBaseAndCollidingNames() {
        val source = archive("one/base.apk" to apk("one"), "two/BASE.apk" to apk("two"))
        assertThrows(IllegalArgumentException::class.java) {
            SplitManifestInspector.archiveOrder(source, setOf("one/base.apk", "two/BASE.apk"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SplitManifestInspector.archiveOrder(source, setOf("one/base.apk"))
        }
    }
}
