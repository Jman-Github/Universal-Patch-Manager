package app.universal.patch.manager.patcher.split

import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.domain.repository.DownloadedAppFiles
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import org.junit.Assert.*
import org.junit.Test

class SplitArchiveDetectionTest {
    @Test
    fun nestedApkResourcesAreNotSplitArchives() = withDirectory { directory ->
        for (extension in listOf("apk", "zip", "apks", "apkm", "xapk")) {
            val archive = directory.resolve("resources.$extension")
            writeArchive(archive, "res/raw/base.apk", "assets/split_config.en.apk")
            assertFalse(extension, SplitApkPreparer.isSplitArchive(archive))
        }
    }

    @Test
    fun splitArchiveSelectionIgnoresNestedResources() = withDirectory { directory ->
        val archive = directory.resolve("bundle.apkm")
        writeArchive(archive, "base.APK", "split_config.en.apk", "res/raw/extra.apk")
        assertEquals(
            setOf("base.APK", "split_config.en.apk"),
            SplitApkPreparer.splitApkEntryNames(archive)
        )
    }

    @Test
    fun streamOnlyStorageStillRecognizesTheSplitSetButNotAnInstalledCarrier() = withDirectory { dir ->
        val source = dir.resolve("pooled.apk")
        fun names(limit: Int = 10) = SplitApkPreparer.splitApkEntryNames(source, maxArchiveEntries = limit,
            openArchive = { throw java.io.IOException("open failed: ENODEV (No such device)") })
        writeArchive(source, "splits/release.apk", "splits/config.en.apk", "standalones/alt.apk")
        assertEquals(setOf("splits/release.apk", "splits/config.en.apk"), names())
        assertThrows(IllegalArgumentException::class.java) { names(2) }
        writeArchive(source, "base.apk", "split_config.en.apk", "AndroidManifest.xml")
        assertTrue(names().isEmpty())
    }

    @Test
    fun apksKeepsDirectBundletoolModules() = withDirectory { directory ->
        val archive = directory.resolve("bundle.apks")
        writeArchive(
            archive, "splits/base.apk", "splits/split_config.en.apk",
            "res/raw/base.apk", "splits/assets/nested.apk"
        )
        assertEquals(
            setOf("splits/base.apk", "splits/split_config.en.apk"),
            SplitApkPreparer.splitApkEntryNames(archive)
        )
    }

    @Test
    fun standaloneAlternativesAreNotMergedWithTheSplitVariant() = withDirectory { dir ->
        val base = "splits/base-master.apk"
        val config = "splits/base-en.apk"
        val standalone = "standalones/standalone-arm64_v8a.apk"
        for (extension in listOf("apks", "apk")) {
            val file = dir.resolve("download.$extension")
            writeArchive(file, standalone, config, base)
            assertEquals(setOf(base, config), SplitApkPreparer.splitApkEntryNames(file))
            val renamedBase = "splits/release.apk"
            writeArchive(file, standalone, config, renamedBase)
            assertEquals(setOf(renamedBase, config), SplitApkPreparer.splitApkEntryNames(file))
            writeArchive(file, standalone)
            assertEquals(setOf(standalone), SplitApkPreparer.splitApkEntryNames(file))
        }
    }

    @Test
    fun pooledSingleModuleIsRecognizedWithoutTreatingAnEmbeddedAppAsItsBase() = withDirectory { directory ->
        for (name in listOf("original.apks", "pooled.apk")) {
            val archive = directory.resolve(name)
            writeArchive(archive, "assets/base.apk", "splits/base-master.apk", "splits/assets/extra.apk")
            assertEquals(setOf("splits/base-master.apk"), SplitApkPreparer.splitApkEntryNames(archive))
        }
        val installed = directory.resolve("ordinary.apk")
        writeArchive(installed, "AndroidManifest.xml", "splits/base-master.apk", "assets/base.apk")
        assertFalse(SplitApkPreparer.isSplitArchive(installed))
    }

    @Test
    fun downloadedContainerNamedApkDoesNotParseComponentPayloads() = withDirectory { directory ->
        val archive = directory.resolve("base.apk")
        // Invalid payloads are intentional: identification must only inspect the outer
        // ZIP directory. Package validation and extraction still validate actual APKs.
        writeArchive(archive, "base.apk", "split_config.en.apk", "feature_chat.apk", "assets/extra.apk")
        assertTrue(SplitApkPreparer.isSplitArchive(archive))
        assertEquals(
            setOf("base.apk", "split_config.en.apk", "feature_chat.apk"),
            SplitApkPreparer.splitApkEntryNames(archive)
        )
    }

    @Test
    fun installableApkDoesNotUseContainerFastPath() = withDirectory { directory ->
        val archive = directory.resolve("app.apk")
        writeArchive(archive, "AndroidManifest.xml", "base.apk", "split_config.en.apk")
        assertFalse(SplitApkPreparer.isSplitArchive(archive))
    }

    @Test
    fun retainedArchiveKeepsItsFormatWithoutUnwrappingAnIdenticalCarrier() = withDirectory { dir ->
        val owners = dir.resolve("owners").apply { mkdirs() }
        val roots = listOf(owners)
        val modules = mapOf("base.apk" to module("inner.app"), "split_config.en.apk" to module("inner.app", "config.en"))
        val carrier = dir.resolve("carrier.apk").apply { writeBytes(module("outer.app", files = modules)) }
        val installed = owners.resolve("installed.apk")
        SharedApkFiles.copy(carrier, installed, roots)

        for (extension in listOf("APKS", "apkm", "xapk", "zip")) {
            val source = carrier.copyTo(dir.resolve("bundle.$extension"))
            assertEquals(modules.keys, SplitApkPreparer.splitApkEntryNames(source))
            val staging = owners.resolve("staging.tmp")
            SharedApkFiles.copy(source, staging, roots)
            val retained = owners.resolve("repatch.$extension")
            SharedApkFiles.copy(staging, retained, roots)
            val pooled = SharedApkFiles.resolve(retained)
            assertEquals(extension.lowercase(), pooled.extension)
            assertEquals(SharedApkFiles.resolve(staging), pooled)
            assertEquals(modules.keys, SplitApkPreparer.splitApkEntryNames(pooled))
        }
        assertFalse(SplitApkPreparer.isSplitArchive(SharedApkFiles.resolve(installed)))
    }

    @Test
    fun ordinaryApksStillDeduplicateAcrossNamesWithoutPoolingUnrelatedZips() = withDirectory { dir ->
        val downloads = dir.resolve("downloads").apply { mkdirs() }
        val apk = downloads.resolve("plain.apk").apply { writeBytes(module("plain.app")) }
        val alias = apk.copyTo(downloads.resolve("alias.apks"))
        val other = downloads.resolve("unrelated.zip").apply { writeArchive(this, "metadata.json") }
        SharedApkFiles.deduplicate(emptyList(), downloads)
        val pooled = SharedApkFiles.resolve(apk)
        assertNotEquals(apk, pooled)
        assertEquals(pooled, SharedApkFiles.resolve(alias))
        assertEquals(other, SharedApkFiles.resolve(other))
    }

    @Test
    fun idleDeduplicationRestoresLegacyArchiveReferencesWithoutMovingTheCarrier() = withDirectory { dir ->
        val downloads = dir.resolve("downloads").apply { mkdirs() }
        val owners = dir.resolve("owners").apply { mkdirs() }
        val source = dir.resolve("carrier.apk")
        writeArchive(source, "AndroidManifest.xml", "base.apk", "split_config.en.apk")
        val carrier = owners.resolve("carrier.apk")
        SharedApkFiles.copy(source, carrier, listOf(downloads, owners))
        val original = SharedApkFiles.resolve(carrier)
        val legacy = owners.resolve("legacy.apks").apply { writeText("UPM_SHARED_APK_V1\n${original.canonicalPath}") }
        SharedApkFiles.deduplicate(listOf(owners), downloads) { false }
        assertEquals(original, SharedApkFiles.resolve(legacy))

        val download = source.copyTo(downloads.resolve("base.apks"))
        SharedApkFiles.deduplicate(listOf(owners), downloads)
        val archive = SharedApkFiles.resolve(legacy)
        assertEquals("apks", archive.extension)
        assertEquals(SharedApkFiles.resolve(download), archive)
        assertEquals(original, SharedApkFiles.resolve(carrier))
        assertTrue(download.delete())
        assertTrue(legacy.delete())
        SharedApkFiles.deduplicate(listOf(owners), downloads)
        assertFalse(archive.exists())
        assertTrue(original.isFile)
    }

    @Test fun localWrapperUsesTheVerifiedArchiveForBothPreviewAndProcessing() = withDirectory { dir ->
        val source = dir.resolve("local.apk")
        val sibling = dir.resolve("local.apks").apply { writeText("unrelated") }
        val modules = mapOf(
            "splits/base.apk" to module("inner.app", "config.en"),
            "splits/release.apk" to module("inner.app")
        )
        writeArchive(source, modules + mapOf(
            "AndroidManifest.xml" to byteArrayOf(1, 2, 3),
            "standalones/other.apk" to module("other.app")
        ))
        val original = source.readBytes()
        val workspace = dir.resolve("staging").apply { mkdir() }
        for (owned in listOf(false, true)) {
            val input = if (owned) source.copyTo(workspace.resolve("input.apk")) else source
            val prepared = requireNotNull(SplitApkPreparer.prepareLocalInput<String>(input, workspace, {}, owned) {
                assertEquals(input, it)
                null
            })
            assertNull(prepared.standalonePackage)
            val archive = prepared.file
            assertEquals(workspace, archive.parentFile)
            assertEquals("apks", archive.extension)
            assertEquals(!owned, input.exists())
            assertArrayEquals(original, archive.readBytes())
            assertEquals(modules.keys, SplitApkPreparer.splitApkEntryNames(archive))
            val base = kotlinx.coroutines.runBlocking {
                requireNotNull(SplitApkInspector.extractRepresentativeApk(archive, workspace))
            }
            try {
                assertArrayEquals(modules.getValue("splits/release.apk"), base.file.readBytes())
            } finally {
                base.cleanup()
            }
            val processed = kotlinx.coroutines.runBlocking {
                SplitApkPreparer.extractForInstall(archive, dir.resolve("processed-$owned"))
            }
            assertEquals(listOf("release.apk", "base.apk"), processed.map(File::getName))
            assertTrue(archive.delete())
            assertArrayEquals(original, source.readBytes())
            assertEquals("unrelated", sibling.readText())
            assertTrue(workspace.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun localCarrierWinsIfEitherPackageReaderCanIdentifyIt() = withDirectory { dir ->
        val modules = mapOf("base.apk" to module("inner.app"), "config.en.apk" to module("inner.app", "config.en"))
        val carrier = dir.resolve("carrier.apk").apply { writeBytes(module("outer.app", files = modules)) }
        val original = carrier.readBytes()
        assertNull(SplitApkPreparer.prepareLocalInput<String>(carrier, dir, {}) { null })
        assertArrayEquals(original, carrier.readBytes())

        // Simulate a platform-readable carrier that the library's binary XML reader cannot decode.
        writeArchive(carrier, modules + ("AndroidManifest.xml" to byteArrayOf(1, 2, 3)))
        val platformOnly = carrier.readBytes()
        val result = requireNotNull(SplitApkPreparer.prepareLocalInput(carrier, dir, {}) { "outer.app" })
        assertEquals(carrier, result.file)
        assertEquals("outer.app", result.standalonePackage)
        assertArrayEquals(platformOnly, carrier.readBytes())
        assertEquals(listOf(carrier), dir.listFiles().orEmpty().toList())
    }

    @Test fun localWrapperRejectsAmbiguousBasesAndCleansUpCancelledCopies() = withDirectory { dir ->
        val source = dir.resolve("wrapper.apk")
        val workspace = dir.resolve("workspace").apply { mkdir() }
        val entries = mapOf("AndroidManifest.xml" to byteArrayOf(1, 2, 3), "base.apk" to module("inner.app"))
        writeArchive(source, entries)
        assertNull(SplitApkPreparer.prepareLocalInput<String>(source, workspace, {}) { null })
        writeArchive(source, entries + ("config.en.apk" to module("inner.app")))
        assertThrows(IllegalArgumentException::class.java) {
            SplitApkPreparer.prepareLocalInput<String>(source, workspace, {}) { null }
        }
        assertTrue(workspace.listFiles().orEmpty().isEmpty())

        writeArchive(source, entries + ("config.en.apk" to module("inner.app", "config.en")))
        val original = source.readBytes()
        val cancelled = kotlinx.coroutines.CancellationException("cancelled during copy")
        assertSame(cancelled, assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            SplitApkPreparer.prepareLocalInput<String>(source, workspace, checkCancelled = {
                if (workspace.listFiles().orEmpty().isNotEmpty()) throw cancelled
            }) { null }
        })
        assertArrayEquals(original, source.readBytes())
        assertTrue(workspace.listFiles().orEmpty().isEmpty())
    }

    @Test fun downloadRejectsAManifestReadableCarrierWhenAndroidReturnsNull() = withDirectory { dir ->
        val original = carrierWithSplitCompanion()
        val staged = dir.resolve("base.apk").apply { writeBytes(original) }
        val reads = mutableListOf<File>()
        val result = kotlinx.coroutines.runBlocking {
            DownloadedAppFiles.validateDownload(staged) {
                reads += it
                if (it == staged) null else "inner.app"
            }
        }
        assertNull(result)
        assertEquals(listOf(staged), reads)
        assertArrayEquals(original, staged.readBytes())
        assertEquals(listOf(staged), dir.listFiles().orEmpty().toList())
    }

    @Test fun mergeKeepsAManifestReadableCarrierWhenAndroidReturnsNull() = withDirectory { dir ->
        val original = carrierWithSplitCompanion()
        val staged = dir.resolve("plugin-input.apk").apply { writeBytes(original) }
        val input = DownloadedAppFiles.prepareSplitMergeInput(staged) {
            assertEquals(staged, it)
            null
        }
        assertEquals(staged, input)
        assertFalse(SplitApkPreparer.isSplitArchive(input))
        assertArrayEquals(original, staged.readBytes())
        assertEquals(listOf(staged), dir.listFiles().orEmpty().toList())
    }

    @Test fun downloadedWrapperFallsBackToVerifiedModulesOnlyWhenTheOuterApkIsUnreadable() = withDirectory { dir ->
        val modules = mapOf("base.apk" to module("inner.app"), "split_config.en.apk" to module("inner.app", "config.en"))
        val staged = dir.resolve("base.apk")
        staged.writeBytes(module("outer.app", files = modules))
        val carrier = kotlinx.coroutines.runBlocking {
            DownloadedAppFiles.validateDownload(staged) { file ->
                assertEquals(staged, file)
                "outer.app"
            }
        }
        assertEquals(staged to "outer.app", carrier)
        writeArchive(staged, modules + ("AndroidManifest.xml" to byteArrayOf(1, 2, 3)))
        val wrapper = kotlinx.coroutines.runBlocking {
            DownloadedAppFiles.validateDownload(staged) { file ->
                if (file == staged) null else java.util.zip.ZipFile(file).use { zip ->
                    zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use {
                        com.reandroid.arsc.chunk.xml.AndroidManifestBlock.load(it).packageName
                    }
                }
            }
        }
        val retained = dir.resolve("base.apks")
        assertEquals(retained to "inner.app", wrapper)
        assertEquals(modules.keys, SplitApkPreparer.splitApkEntryNames(retained))
        assertEquals(listOf(retained), dir.listFiles().orEmpty().toList())
    }

    @Test
    fun mergePluginInputOpensUnreadableWrappersButKeepsInstallableCarriers() = withDirectory { dir ->
        val modules = mapOf(
            "base.apk" to module("inner.app"),
            "split_config.en.apk" to module("inner.app", "config.en")
        )
        val other = dir.resolve("base.apks").apply { writeText("another download") }
        val carrier = dir.resolve("plugin-input-1.apk").apply { writeBytes(module("outer.app", files = modules)) }
        val standalone = DownloadedAppFiles.prepareSplitMergeInput(carrier) {
            assertEquals(carrier, it)
            "outer.app"
        }
        assertEquals(carrier, standalone)
        assertFalse(SplitApkPreparer.isSplitArchive(standalone))

        val staged = dir.resolve("plugin-input-2.apk")
        writeArchive(staged, modules + ("AndroidManifest.xml" to byteArrayOf(1, 2, 3)))
        assertFalse(SplitApkPreparer.isSplitArchive(staged))
        val input = DownloadedAppFiles.prepareSplitMergeInput(staged) {
            assertEquals(staged, it)
            null
        }
        assertEquals(dir.resolve("plugin-input-2.apks"), input)
        assertFalse(staged.exists())
        assertTrue(SplitApkPreparer.isSplitArchive(input))
        val entries = SplitApkPreparer.splitApkEntryNames(input)
        assertEquals(modules.keys.toList(), SplitManifestInspector.archiveOrder(input, entries))
        assertTrue(input.delete())
        assertTrue(carrier.isFile)
        assertEquals("another download", other.readText())
    }

    @Test
    fun mergePluginArchivesStillRequireExactlyOneBase() = withDirectory { dir ->
        val staged = dir.resolve("plugin-input-3.apk")
        writeArchive(staged, mapOf("base.apk" to module("inner.app"), "split_config.en.apk" to module("inner.app")))
        val input = DownloadedAppFiles.prepareSplitMergeInput(staged) { error("Unexpected outer package read") }
        assertTrue(SplitApkPreparer.isSplitArchive(input))
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { SplitApkPreparer.inspect(input) }
        }
    }

    @Test
    fun mergePluginInputPropagatesCancellationAndNeverReplacesAnotherArchive() = withDirectory { dir ->
        val staged = dir.resolve("plugin-input-4.apk")
        writeArchive(staged, "AndroidManifest.xml", "base.apk", "split_config.en.apk")
        val existing = dir.resolve("plugin-input-4.apks").apply { writeText("in use") }
        val cancelled = kotlinx.coroutines.CancellationException("cancelled")
        assertSame(cancelled, assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            DownloadedAppFiles.prepareSplitMergeInput(staged) { throw cancelled }
        })
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) {
            DownloadedAppFiles.prepareSplitMergeInput(staged) { null }
        }
        assertTrue(staged.isFile)
        assertEquals("in use", existing.readText())
    }

    @Test fun installableCarrierIsNotReplacedByItsValidCompanionSplitSet() = withDirectory { dir ->
        val companion = mapOf("base.apk" to module("inner.app"), "split_config.en.apk" to module("inner.app", "config.en"))
        val carrier = dir.resolve("outer.apk").apply { writeBytes(module("outer.app", files = companion)) }
        assertFalse(SplitApkPreparer.isSplitArchive(carrier))
        assertEquals(companion.keys, SplitApkPreparer.splitApkEntryNames(carrier, flattenRetry = true))

        val bundle = dir.resolve("download.apks")
        ZipOutputStream(bundle.outputStream()).use { zip ->
            for ((name, data) in mapOf("base.apk" to carrier.readBytes(), "split_config.en.apk" to module("outer.app", "config.en"))) {
                zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
            }
        }
        val prepared = kotlinx.coroutines.runBlocking { SplitApkPreparer.prepareIfNeeded(bundle, dir.resolve("workspace")) }
        try {
            java.util.zip.ZipFile(prepared.file).use { zip ->
                val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use {
                    com.reandroid.arsc.chunk.xml.AndroidManifestBlock.load(it)
                }
                assertEquals("outer.app", manifest.packageName)
                companion.forEach { (name, expected) ->
                    assertArrayEquals(expected, zip.getInputStream(zip.getEntry(name)).use { it.readBytes() })
                }
            }
        } finally { prepared.cleanup() }
        // Manual split selections list optional components; they cannot exclude the base.
        val manual = kotlinx.coroutines.runBlocking {
            SplitApkPreparer.prepareIfNeeded(bundle, dir.resolve("manual"), includedModules = setOf("split_config.en.apk"))
        }
        try {
            java.util.zip.ZipFile(manual.file).use { zip ->
                val pkg = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use {
                    com.reandroid.arsc.chunk.xml.AndroidManifestBlock.load(it).packageName
                }
                assertEquals("outer.app", pkg)
                assertNotNull(zip.getEntry("base.apk"))
            }
        } finally { manual.cleanup() }
    }

    private fun carrierWithSplitCompanion() = module(
        "outer.app", files = mapOf(
            "base.apk" to module("inner.app"),
            "split_config.en.apk" to module("inner.app", "config.en")
        )
    )

    private fun module(pkg: String, split: String? = null, files: Map<String, ByteArray> = emptyMap()): ByteArray {
        val manifest = com.reandroid.arsc.chunk.xml.AndroidManifestBlock().apply {
            packageName = pkg
            getOrCreateApplicationElement()
            if (split != null) setSplit(split, true)
            refreshFull()
        }
        val table = com.reandroid.arsc.chunk.TableBlock().apply { newPackage(0x7f, pkg); refreshFull() }
        return java.io.ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                for ((name, data) in files + mapOf("AndroidManifest.xml" to manifest.bytes, "resources.arsc" to table.bytes)) {
                    zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
                }
            }
        }.toByteArray()
    }

    private fun withDirectory(block: (File) -> Unit) {
        val directory = createTempDirectory("split-detection").toFile()
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun writeArchive(file: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
    }

    private fun writeArchive(file: File, vararg entries: String) {
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { name ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
            }
        }
    }
}
