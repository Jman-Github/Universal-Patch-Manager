package app.universal.patch.manager.util

import android.content.Context
import app.universal.patch.manager.R
import app.universal.patch.manager.patcher.split.SplitApkFiles
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

private const val MAX_ABI_MANIFEST_BYTES = 16 * 1024 * 1024
private const val APK_LIB_PREFIX = "lib/"
private val ABI_LABEL_ORDER = listOf("arm64-v8a", "armeabi-v7a", "armeabi", "x86_64", "x86")

// Code adapted from Morphe, see third-party/NOTICE for more information
// https://github.com/MorpheApp/morphe-manager/commit/e193dd1d4ef75c0328a8c4eb70b8a952a34c8b95
private data class ApkAbiFileStamp(val path: String, val size: Long, val lastModified: Long)

private val apkAbiCache = ConcurrentHashMap<String, Pair<ApkAbiFileStamp, Set<String>>>()

private fun File.abiFileStampOrNull(): ApkAbiFileStamp? =
    if (isFile) ApkAbiFileStamp(absolutePath, length(), lastModified()) else null

// Cache the ABI names rather than the translated label, so language changes still take effect.
internal fun File.savedApkAbisOrNull(): Set<String>? =
    absoluteFile.parentFile?.let { savedApkAbisOrNull(it) }

internal fun File.savedApkAbisOrNull(cacheDirectory: File): Set<String>? {
    val stamp = abiFileStampOrNull() ?: run {
        apkAbiCache.remove(absolutePath)
        return null
    }
    apkAbiCache[stamp.path]?.takeIf { it.first == stamp }?.let { return it.second }

    return readApkAbisOrNull(cacheDirectory)?.also { abis ->
        // A file replaced while scanning must be read again on the next request.
        if (abiFileStampOrNull() == stamp) apkAbiCache[stamp.path] = stamp to abis
    }
}

// Adapted from Morphe c9e9d61a979f24780043022b45f77937cc130de6. See third-party/NOTICE.
internal fun File.foreignAbis(
    cacheDirectory: File,
    supportedAbis: List<String>,
    checkCancelled: () -> Unit = ::checkScanInterrupted
): List<String> {
    checkCancelled()
    val device = supportedAbis.filter(String::isNotBlank).map { it.lowercase() }
    if (device.isEmpty()) return emptyList()
    // Manual picks can reuse the same staging path, timestamp and length. Bypass the label cache.
    val present = readApkAbisOrNull(cacheDirectory, checkCancelled)?.map { it.lowercase() }.orEmpty()
    return if (present.any { it in device }) emptyList() else present.distinct().sorted()
}

private fun checkScanInterrupted() {
    if (Thread.currentThread().isInterrupted) throw CancellationException("APK scan interrupted")
}

private fun File.readApkAbisOrNull(
    cacheDirectory: File,
    checkCancelled: () -> Unit = ::checkScanInterrupted
): Set<String>? = try {
    checkCancelled()
    if (extension.equals("zip", ignoreCase = true)) {
        ZipFile(this).use { it.genericZipAbis(cacheDirectory, checkCancelled) }
    } else {
        val names = SplitApkPreparer.splitApkEntryNames(this, checkCancelled = checkCancelled)
        checkCancelled()
        ZipFile(this).use { zip ->
            if (names.isEmpty()) zip.apkAbis(checkCancelled)
            else zip.splitAbis(names, cacheDirectory, checkCancelled)
        }
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    checkCancelled()
    null
}

// Generic ZIP discovery normally streams ambiguous modules to find the base. Defer that
// decision until the bounded copy lets us seek directly to each manifest instead.
private fun ZipFile.genericZipAbis(cacheDirectory: File, checkCancelled: () -> Unit): Set<String> {
    require(size() <= SplitApkPreparer.MAX_ARCHIVE_ENTRIES)
    val names = linkedSetOf<String>()
    var splitLike = false
    var probableBase = false
    for (entry in entries()) {
        checkCancelled()
        if (entry.isDirectory || !SplitApkFiles.isSplitModuleEntry(entry.name, "zip")) continue
        require(names.add(entry.name))
        val likelySplit = SplitApkPreparer.isLikelySplitApkEntryName(entry.name)
        if (likelySplit) splitLike = true
        if (!likelySplit || SplitApkPreparer.isExplicitBaseApkEntryName(entry.name)) probableBase = true
    }
    if (names.size != 1 && !splitLike) return apkAbis(checkCancelled)
    return splitAbis(names, cacheDirectory, checkCancelled, verifyBase = names.size > 1 && !probableBase)
}

private fun ZipFile.splitAbis(
    names: Set<String>,
    cacheDirectory: File,
    checkCancelled: () -> Unit,
    verifyBase: Boolean = false
): Set<String> {
    // Validate the whole selection before inflating the first module. Never use archive paths on disk.
    require(size() <= SplitApkPreparer.MAX_ARCHIVE_ENTRIES)
    val selected = linkedMapOf<String, ZipEntry>()
    var declared = 0L
    for (entry in entries()) {
        checkCancelled()
        if (entry.name !in names) continue
        SplitApkPreparer.requireSafeArchiveEntryName(entry.name)
        SplitApkPreparer.requireSupportedSplitEntry(entry)
        require(selected.put(entry.name, entry) == null)
        declared = SplitApkPreparer.checkedSplitTotal(declared, entry)
    }
    require(selected.size == names.size)
    checkCancelled()
    if (verifyBase && names.mapTo(hashSetOf()) { it.lowercase() }.size != names.size) {
        return apkAbis(checkCancelled)
    }
    val directory = Files.createTempDirectory(cacheDirectory.toPath(), "split-abis-").toFile()
    try {
        val component = directory.resolve("component.apk")
        val found = linkedSetOf<String>()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var bases = 0
        var manifestBytes = 0L
        var total = 0L
        for (entry in selected.values) {
            checkCancelled()
            getInputStream(entry).use { input ->
                component.outputStream().use { output ->
                    var copied = 0L
                    while (true) {
                        checkCancelled()
                        val count = input.read(buffer)
                        checkCancelled()
                        if (count < 0) break
                        copied += count
                        total += count
                        require(copied <= entry.size && total <= SplitApkPreparer.MAX_TOTAL_EXTRACTED_BYTES)
                        output.write(buffer, 0, count)
                    }
                    require(copied == entry.size)
                }
            }
            checkCancelled()
            ZipFile(component).use { apk ->
                require(apk.size() <= SplitApkPreparer.MAX_ARCHIVE_ENTRIES)
                if (verifyBase) {
                    val manifest = apk.getEntry("AndroidManifest.xml") ?: return apkAbis(checkCancelled)
                    require(manifest.size in 1L..MAX_ABI_MANIFEST_BYTES.toLong())
                    // Bound manifest inflation separately so a full set of modules can still be identified.
                    manifestBytes = SplitApkPreparer.checkedSplitTotal(manifestBytes, manifest)
                    val split = apk.manifestIsSplit(manifest, checkCancelled) ?: return apkAbis(checkCancelled)
                    if (!split && ++bases > 1) return apkAbis(checkCancelled)
                }
                found += apk.apkAbis(checkCancelled)
            }
            check(component.delete())
        }
        return if (verifyBase && bases != 1) apkAbis(checkCancelled) else found
    } finally {
        directory.deleteRecursively()
    }
}

private fun ZipFile.manifestIsSplit(entry: ZipEntry, checkCancelled: () -> Unit): Boolean? {
    checkCancelled()
    val bytes = ByteArray(entry.size.toInt())
    getInputStream(entry).use { input ->
        var position = 0
        while (position < bytes.size) {
            checkCancelled()
            val count = input.read(bytes, position, minOf(DEFAULT_BUFFER_SIZE, bytes.size - position))
            require(count > 0)
            position += count
        }
        checkCancelled()
        require(input.read() == -1)
    }
    checkCancelled()
    val manifest = try {
        AndroidManifestBlock.load(bytes.inputStream())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    }
    if (manifest.manifestElement == null || manifest.packageName.isNullOrBlank()) return null
    return manifest.isSplit
}

private fun ZipFile.apkAbis(checkCancelled: () -> Unit): Set<String> {
    checkCancelled()
    require(size() <= SplitApkPreparer.MAX_ARCHIVE_ENTRIES)
    val found = linkedSetOf<String>()
    val entries = entries()
    while (entries.hasMoreElements()) {
        checkCancelled()
        val name = entries.nextElement().name
        if (!name.startsWith(APK_LIB_PREFIX) || !name.endsWith(".so")) continue
        val path = name.removePrefix(APK_LIB_PREFIX)
        val library = path.substringAfter('/', missingDelimiterValue = "")
        if (library.length <= 3 || '/' in library) continue
        val abi = path.substringBefore('/')
        if (abi.isNotBlank()) found += abi
    }
    return found
}

fun File.savedApkAbiLabel(context: Context): String? {
    val abis = savedApkAbisOrNull(context.cacheDir) ?: return null
    if (abis.isEmpty()) {
        return context.getString(R.string.saved_app_abi_none)
    }

    val orderedAbis = ABI_LABEL_ORDER.filterTo(mutableListOf()) { it in abis }
    orderedAbis += abis.filterNot { it in orderedAbis }.sorted()

    return if (orderedAbis.size > 1) {
        context.getString(R.string.saved_app_abi_universal)
    } else {
        when (orderedAbis.single()) {
            "arm64-v8a" -> context.getString(R.string.saved_app_abi_arm64)
            "armeabi-v7a" -> context.getString(R.string.saved_app_abi_armv7)
            "armeabi" -> context.getString(R.string.saved_app_abi_arm)
            "x86" -> context.getString(R.string.saved_app_abi_x86)
            "x86_64" -> context.getString(R.string.saved_app_abi_x86_64)
            else -> orderedAbis.single()
        }
    }
}
