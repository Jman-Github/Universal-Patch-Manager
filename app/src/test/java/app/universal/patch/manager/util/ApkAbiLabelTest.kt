package app.universal.patch.manager.util

import app.universal.patch.manager.patcher.split.SplitApkFiles
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import org.junit.Assert.*
import org.junit.Test

class ApkAbiLabelTest {
    @Test
    fun unchangedApkReusesAbisAndRewrittenApkIsRescanned() = withApk { apk ->
        writeApk(apk, "lib/arm64-v8a/libsample.so")
        val original = apk.savedApkAbisOrNull()
        assertEquals(setOf("arm64-v8a"), original)
        assertSame(original, apk.savedApkAbisOrNull())
        val timestamp = apk.lastModified()
        writeApk(apk, "lib/x86/libsample.so")
        assertTrue(apk.setLastModified(timestamp + 5_000))
        assertEquals(setOf("x86"), apk.savedApkAbisOrNull())
    }

    @Test
    fun apkWithoutNativeLibrariesIsCached() = withApk { apk ->
        writeApk(apk, "classes.dex")
        val abis = apk.savedApkAbisOrNull()
        assertEquals(emptySet<String>(), abis)
        assertSame(abis, apk.savedApkAbisOrNull())
    }

    @Test
    fun missingAndCorruptApksAreRetried() = withApk { apk ->
        assertNull(apk.savedApkAbisOrNull())
        apk.writeText("not an APK")
        assertNull(apk.savedApkAbisOrNull())
        writeApk(apk, "lib/armeabi-v7a/libsample.so")
        assertEquals(setOf("armeabi-v7a"), apk.savedApkAbisOrNull())
        assertTrue(apk.delete())
        assertNull(apk.savedApkAbisOrNull())
    }

    @Test
    fun splitArchiveReadsAllComponentsAndCleansTemporaryFiles() = withApk { archive ->
        val directory = requireNotNull(archive.parentFile)
        val base = directory.resolve("base.apk")
        val split = directory.resolve("config.arm64_v8a.apk")
        val otherSplit = directory.resolve("config.x86.apk")
        writeApk(base, "classes.dex")
        writeApk(split, "lib/arm64-v8a/libsample.so")
        writeApk(otherSplit, "lib/x86/libsample.so")
        SplitApkFiles.pack(listOf(base, split, otherSplit), archive)
        val abis = archive.savedApkAbisOrNull()
        assertEquals(setOf("arm64-v8a", "x86"), abis)
        assertSame(abis, archive.savedApkAbisOrNull())
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("split-abis-") })

        val stamp = archive.lastModified()
        writeApk(split, "classes.dex")
        SplitApkFiles.pack(listOf(base, split), archive)
        assertTrue(archive.setLastModified(stamp + 5_000))
        assertEquals(emptySet<String>(), archive.savedApkAbisOrNull())
    }

    @Test
    fun invalidSplitComponentIsRetriedAndTemporaryFilesAreRemoved() = withApk { archive ->
        val directory = requireNotNull(archive.parentFile)
        val base = directory.resolve("base.apk")
        val split = directory.resolve("config.en.apk")
        writeApk(base, "classes.dex")
        split.writeText("not an APK")
        SplitApkFiles.pack(listOf(base, split), archive)
        assertNull(archive.savedApkAbisOrNull())
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("split-abis-") })
        writeApk(split, "lib/arm64-v8a/libsample.so")
        SplitApkFiles.pack(listOf(base, split), archive)
        assertEquals(setOf("arm64-v8a"), archive.savedApkAbisOrNull())
    }

    @Test
    fun ignoresDirectoriesAndNonLibraries() = withApk { apk ->
        for (entry in listOf("lib/x86/", "lib/x86/README", "lib/x86/data/sample.so", "assets/lib/x86/libsample.so")) {
            writeApk(apk, entry)
            assertEquals(entry, emptySet<String>(), apk.savedApkAbisOrNull())
        }
    }

    @Test
    fun manualInputRequiresKnownDeviceAndNoMatchingAbi() = withApk { apk ->
        val cache = requireNotNull(apk.parentFile)
        writeApk(apk, "lib/armeabi-v7a/libsample.so")
        assertEquals(listOf("armeabi-v7a"), apk.foreignAbis(cache, listOf("arm64-v8a")))
        assertTrue(apk.foreignAbis(cache, listOf("arm64-v8a", "ARMEABI-V7A")).isEmpty())
        assertTrue(apk.foreignAbis(cache, emptyList()).isEmpty())
        assertTrue(apk.foreignAbis(cache, listOf("")).isEmpty())
        writeApk(apk, "classes.dex")
        assertTrue(apk.foreignAbis(cache, listOf("arm64-v8a")).isEmpty())
        apk.writeText("unreadable")
        assertTrue(apk.foreignAbis(cache, listOf("arm64-v8a")).isEmpty())
    }

    @Test
    fun manualInputReadsRealSplitLibrariesRatherThanQualifiers() = withApk { archive ->
        val cache = requireNotNull(archive.parentFile)
        val base = cache.resolve("base.apk")
        val split = cache.resolve("config.arm64_v8a.apk")
        val feature = cache.resolve("feature.apk")
        writeApk(base, "classes.dex")
        writeApk(split, "lib/x86/libsample.so")
        writeApk(feature, "lib/armeabi-v7a/libsample.so")
        val device = listOf("arm64-v8a")
        for (suffix in listOf("apk", "apks", "apkm", "xapk", "zip")) {
            val file = cache.resolve("manual.$suffix")
            SplitApkFiles.pack(listOf(base, split, feature), file)
            assertEquals(suffix, listOf("armeabi-v7a", "x86"), file.foreignAbis(cache, device))
            assertTrue(file.foreignAbis(cache, device + "x86").isEmpty())
        }
        writeApk(split, "resources.arsc")
        SplitApkFiles.pack(listOf(base, split), archive)
        assertTrue(archive.foreignAbis(cache, device).isEmpty())
        assertFalse(cache.listFiles().orEmpty().any { it.name.startsWith("split-abis-") })
    }

    @Test
    fun cancelledScanIsNotAnUnknownAbi() = withApk { apk ->
        val cancelled = CancellationException("stopped")
        val input = object : File(apk.path) {
            override fun exists(): Boolean = throw cancelled
        }
        val failure = runCatching {
            input.foreignAbis(requireNotNull(apk.parentFile), listOf("x86"))
        }.exceptionOrNull()
        assertSame(cancelled, failure)
    }

    @Test
    fun splitTotalIsValidatedBeforeCreatingWorkspace() = withApk { archive ->
        val cache = object : File(requireNotNull(archive.parent)) {
            var workspaces = 0
            override fun toPath() = super.toPath().also { workspaces++ }
        }
        val base = cache.resolve("base.apk")
        val feature = cache.resolve("feature.apk")
        val config = cache.resolve("config.x86.apk")
        for (file in listOf(base, feature, config)) writeApk(file, "lib/x86/libsample.so")
        SplitApkFiles.pack(listOf(base, feature, config), archive)
        assertEquals(listOf("x86"), archive.foreignAbis(cache, listOf("arm64-v8a")))
        assertTrue(cache.workspaces > 0)
        cache.workspaces = 0

        // Change only the central directory. Each module fits individually, but not together.
        val bytes = archive.readBytes()
        val zip = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = zip.getInt(bytes.size - 6)
        var count = 0
        while (zip.getInt(offset) == 0x02014b50) {
            val length = zip.getShort(offset + 28).toInt()
            if (String(bytes, offset + 46, length).endsWith(".apk")) {
                zip.putInt(offset + 20, 2 * 1024 * 1024)
                zip.putInt(offset + 24, 1536 * 1024 * 1024)
                count++
            }
            offset += 46 + length + zip.getShort(offset + 30) + zip.getShort(offset + 32)
        }
        assertEquals(3, count)
        archive.writeBytes(bytes)
        assertNull(archive.savedApkAbisOrNull(cache))
        assertEquals(0, cache.workspaces)
        assertFalse(cache.listFiles()!!.any { it.name.startsWith("split-abis-") })
    }

    @Test
    fun cancellationDuringSplitCopyAndNestedDirectoryReadCleansWorkspace() = withApk { archive ->
        val cache = requireNotNull(archive.parentFile)
        val base = cache.resolve("base.apk")
        val config = cache.resolve("config.x86.apk")
        writeApk(base, "classes.dex")
        ZipOutputStream(config.outputStream()).use { zip ->
            repeat(100) { index ->
                zip.putNextEntry(ZipEntry("assets/$index"))
                zip.write(index)
            }
            zip.putNextEntry(ZipEntry("lib/x86/libsample.so"))
            zip.write(1)
            zip.setComment("x".repeat(32_000))
        }
        SplitApkFiles.pack(listOf(base, config), archive)
        val device = listOf("arm64-v8a")
        for (duringCopy in listOf(true, false)) {
            var directoryChecks = 0
            val cancelled = CancellationException("cancel split scan")
            val failure = runCatching {
                archive.foreignAbis(cache, device) {
                    val workspace = cache.listFiles()!!.singleOrNull { it.name.startsWith("split-abis-") }
                    val files = workspace?.listFiles().orEmpty()
                    assertTrue(files.size <= 1)
                    val size = files.singleOrNull()?.length() ?: 0L
                    if (duringCopy && size > base.length() && size < config.length()) throw cancelled
                    if (!duringCopy && size == config.length() && ++directoryChecks == 20) throw cancelled
                }
            }.exceptionOrNull()
            assertSame("duringCopy=$duringCopy", cancelled, failure)
            assertFalse(cache.listFiles()!!.any { it.name.startsWith("split-abis-") })
            assertEquals(listOf("x86"), archive.foreignAbis(cache, device))
        }
    }

    private fun module(split: String?, abi: String): ByteArray {
        val manifest = AndroidManifestBlock().apply {
            getOrCreateElement("manifest")
            packageName = "test.abi"
            versionCode = 1
            if (split != null) setSplit(split, true)
            refreshFull()
        }.bytes
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("classes.dex"))
                zip.write(ByteArray(512 * 1024))
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zip.write(manifest)
                zip.putNextEntry(ZipEntry("lib/$abi/libsample.so"))
                zip.write(1)
            }
        }.toByteArray()
    }

    private fun File.writeEntries(vararg entries: Pair<String, ByteArray>) {
        ZipOutputStream(outputStream()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
            }
        }
    }

    @Test
    fun ambiguousZipSkipsPayloadsBeforeManifest() = withApk { input ->
        val archive = input.resolveSibling("modules.zip")
        archive.writeEntries("split_base.apk" to module(null, "x86"), "config.en.apk" to module("en", "x86_64"))
        val cache = requireNotNull(input.parentFile)
        var polls = 0
        val result = archive.foreignAbis(cache, listOf("arm64-v8a")) {
            // Draining the two 512 KiB DEX entries would take hundreds of additional reads.
            if (++polls > 200) throw CancellationException("drained unrelated module payloads")
        }
        assertEquals(listOf("x86", "x86_64"), result)
        assertTrue(polls > 0)
        assertFalse(cache.listFiles()!!.any { it.name.startsWith("split-abis-") })
    }

    @Test
    fun ambiguousZipRejectsAggregateBeforeDiscoveryReads() = withApk { input ->
        val archive = input.resolveSibling("oversized.zip")
        val config = module("en", "x86")
        archive.writeEntries(
            "split_base.apk" to module(null, "x86"), "config.en.apk" to config, "config.fr.apk" to config
        )
        // Leave the first module intact so an eager inspector can still inflate its DEX.
        val bytes = archive.readBytes()
        val zip = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = zip.getInt(bytes.size - 6)
        repeat(3) { index ->
            check(zip.getInt(offset) == 0x02014b50)
            if (index != 0) {
                zip.putInt(offset + 20, 3 * 1024 * 1024)
                zip.putInt(offset + 24, Int.MAX_VALUE)
            }
            offset += 46 + zip.getShort(offset + 28) + zip.getShort(offset + 30) + zip.getShort(offset + 32)
        }
        archive.writeBytes(bytes)
        val cache = object : File(requireNotNull(input.parent)) {
            override fun toPath(): java.nio.file.Path = throw AssertionError("created workspace")
        }
        var polls = 0
        assertTrue(archive.foreignAbis(cache, listOf("arm64-v8a")) {
            if (++polls > 50) throw CancellationException("read payload before checking total")
        }.isEmpty())
        assertNull(archive.savedApkAbisOrNull(cache))
    }

    @Test
    fun genericZipKeepsBaseAndStandaloneRules() = withApk { apk ->
        val cache = requireNotNull(apk.parentFile)
        val archive = apk.resolveSibling("generic.zip")
        val base = module(null, "x86")
        val config = module("en", "x86_64")
        val device = listOf("arm64-v8a")
        archive.writeEntries("config.en.apk" to config, "config.fr.apk" to config)
        assertTrue(archive.foreignAbis(cache, device).isEmpty())
        archive.writeEntries("split_a.apk" to base, "split_b.apk" to base)
        assertTrue(archive.foreignAbis(cache, device).isEmpty())
        archive.writeEntries("a.apk" to base, "b.apk" to config)
        assertTrue(archive.foreignAbis(cache, device).isEmpty())
        archive.writeEntries("a.apk" to base)
        assertEquals(listOf("x86"), archive.foreignAbis(cache, device))
        archive.writeEntries("feature.apk" to base, "config.en.apk" to config)
        assertEquals(listOf("x86", "x86_64"), archive.foreignAbis(cache, device))
        apk.writeEntries("AndroidManifest.xml" to byteArrayOf(1), "split_base.apk" to base,
            "config.en.apk" to config, "lib/armeabi-v7a/lib.so" to byteArrayOf(1))
        assertEquals(listOf("armeabi-v7a"), apk.foreignAbis(cache, device))
    }

    private fun withApk(block: (File) -> Unit) {
        val directory = createTempDirectory("abi-cache").toFile()
        try {
            block(directory.resolve("saved.apk"))
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun writeApk(apk: File, name: String) {
        ZipOutputStream(apk.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
        }
    }
}
