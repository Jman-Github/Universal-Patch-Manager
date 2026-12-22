package app.universal.patch.manager.patcher.split

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object SplitApkInspector {
    suspend fun extractRepresentativeApk(
        source: File,
        workspace: File,
        maxExtractedBytes: Long = Long.MAX_VALUE,
        maxArchiveEntries: Int = SplitApkPreparer.MAX_ARCHIVE_ENTRIES,
        validateEntryName: (String) -> Unit = {},
        validateEntry: (ZipEntry) -> Unit = {},
        requireBase: Boolean = true,
        checkTotalSize: Boolean = false,
        checkCancelled: () -> Unit = {}
    ): ExtractedApk? {
        require(maxExtractedBytes >= 0L) { "Invalid extracted APK size limit." }
        require(maxArchiveEntries >= 0) { "Invalid archive entry limit." }
        val selectedEntries = withContext(Dispatchers.IO) {
            try {
                SplitApkPreparer.splitApkEntryNames(source, maxArchiveEntries, checkCancelled = checkCancelled)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Exception) {
                emptySet()
            }
        }
        if (selectedEntries.isEmpty()) return null

        val temp = File(
            workspace,
            "inspect-${UUID.randomUUID()}.apk"
        )

        return try {
            withContext(Dispatchers.IO) {
                checkCancelled()
                var verifiedBaseEntry: String? = null
                try {
                    ZipFile(source).use { zip ->
                        validateArchiveEntries(
                            entries = zip.entries().asSequence(),
                            checkTotalSize = checkTotalSize,
                            selectedEntries = selectedEntries,
                            maxArchiveEntries = maxArchiveEntries,
                            validateEntryName = validateEntryName,
                            validateEntry = validateEntry,
                            checkCancelled = checkCancelled
                        )
                        val entry = if (requireBase) {
                            val baseName = SplitManifestInspector.archiveOrder(zip, selectedEntries, checkCancelled).first()
                            val entryName = selectedEntries.single { it.substringAfterLast('/') == baseName }
                            verifiedBaseEntry = entryName
                            zip.getEntry(entryName)
                        } else {
                            selectBestEntry(zip, selectedEntries)
                        } ?: throw IOException("Split archive does not contain any APK entries.")
                        zip.getInputStream(entry).use { input ->
                            Files.newOutputStream(temp.toPath()).use { output ->
                                input.copyToBounded(
                                    output = output,
                                    maxBytes = maxExtractedBytes,
                                    checkCancelled = checkCancelled
                                )
                            }
                        }
                    }
                } catch (error: IOException) {
                    if (!error.isZipDeviceUnavailable()) {
                        throw error
                    }
                    extractWithStream(
                        source = source,
                        temp = temp,
                        selectedEntries = verifiedBaseEntry?.let { setOf(it) } ?: selectedEntries,
                        inspectManifests = requireBase && verifiedBaseEntry == null,
                        maxExtractedBytes = maxExtractedBytes,
                        maxArchiveEntries = maxArchiveEntries,
                        validateEntryName = validateEntryName,
                        validateEntry = validateEntry,
                        checkCancelled = checkCancelled
                    )
                }
            }
            checkCancelled()
            ExtractedApk(temp) { temp.delete() }
        } catch (error: Throwable) {
            temp.delete()
            throw error
        }
    }

    private fun selectBestEntry(
        zip: ZipFile,
        selectedEntries: Set<String>
    ): ZipEntry? {
        val entries = zip.entries().asSequence()
            .filterNot { it.isDirectory }
            .filter { it.name in selectedEntries }
            .toList()
        if (entries.isEmpty()) return null

        val lowered = entries.associateWith { it.name.lowercase(Locale.ROOT) }
        val baseEntry = lowered.entries.firstOrNull { (_, name) ->
            SplitApkPreparer.isExplicitBaseApkEntryName(name)
        }?.key
        if (baseEntry != null) return baseEntry

        val nonConfig = lowered.entries.filter { (_, name) ->
            !isConfigApkEntryName(name)
        }.map { it.key }
        val largestNonConfig = nonConfig
            .filter { it.size >= 0 }
            .maxByOrNull { it.size }
        if (largestNonConfig != null) return largestNonConfig

        return entries.minWithOrNull(
            compareBy<ZipEntry> { entry ->
                val lower = entry.name.lowercase(Locale.ROOT)
                when {
                    SplitApkPreparer.isExplicitBaseApkEntryName(lower) -> 0
                    isConfigApkEntryName(lower) -> 99
                    else -> 2
                }
            }.thenBy { it.name.length }
        )
    }

    private fun extractWithStream(
        source: File,
        temp: File,
        maxExtractedBytes: Long,
        maxArchiveEntries: Int,
        validateEntryName: (String) -> Unit,
        validateEntry: (ZipEntry) -> Unit,
        checkCancelled: () -> Unit,
        selectedEntries: Set<String>,
        inspectManifests: Boolean,
    ) {
        val entryName = selectBestEntryName(
            inspectManifests = inspectManifests,
            checkCancelled = checkCancelled,
            maxArchiveEntries = maxArchiveEntries,
            source = source,
            selectedEntries = selectedEntries,
            validateEntryName = validateEntryName,
            validateEntry = validateEntry
        )
            ?: throw IOException("Split archive does not contain any APK entries.")
        BoundedSplitZipStream(source, checkCancelled).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                checkCancelled()
                if (!entry.isDirectory && entry.name == entryName) {

                    Files.newOutputStream(temp.toPath()).use { output ->
                        zip.copyToBounded(
                            output = output,
                            maxBytes = maxExtractedBytes,
                            checkCancelled = checkCancelled
                        )
                    }
                    return
                }
                entry = zip.nextEntry
            }
        }
        throw IOException("Split archive entry not found: $entryName")
    }

    internal fun selectBestEntryName(
        inspectManifests: Boolean,
        maxArchiveEntries: Int,
        validateEntryName: (String) -> Unit,
        validateEntry: (ZipEntry) -> Unit,
        checkCancelled: () -> Unit,
        source: File,
        selectedEntries: Set<String>
    ): String? {
        val exactNames = HashSet<String>()
        val apkNames = HashSet<String>()
        var baseEntry: ZipEntry? = null
        val unchecked = if (inspectManifests) selectedEntries.toMutableSet() else null
        var largestNonConfig: ZipEntry? = null
        var bestFallback: ZipEntry? = null
        var entryCount = 0

        fun updateFallback(entry: ZipEntry) {
            if (bestFallback == null) {
                bestFallback = entry
                return
            }
            val current = bestFallback ?: return
            val nextName = entry.name.lowercase(Locale.ROOT)
            val currentName = current.name.lowercase(Locale.ROOT)
            val nextScore = when {
                SplitApkPreparer.isExplicitBaseApkEntryName(nextName) -> 0
                isConfigApkEntryName(nextName) -> 99
                else -> 2
            }
            val currentScore = when {
                SplitApkPreparer.isExplicitBaseApkEntryName(currentName) -> 0
                isConfigApkEntryName(currentName) -> 99
                else -> 2
            }
            if (nextScore < currentScore || (nextScore == currentScore && entry.name.length < current.name.length)) {
                bestFallback = entry
            }
        }

        BoundedSplitZipStream(source, checkCancelled).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                checkCancelled()
                entryCount++
                require(entryCount <= maxArchiveEntries) {
                    "Archive contains more than $maxArchiveEntries ZIP entries."
                }
                validateEntryName(entry.name)
                val sizeInDescriptor = entry.size < 0 || entry.compressedSize < 0
                if (!sizeInDescriptor) validateEntry(entry)
                require(exactNames.add(entry.name)) {
                    "Duplicate ZIP entry: ${entry.name}"
                }
                if (!entry.isDirectory && entry.name in selectedEntries) {
                    require(apkNames.add(entry.name.substringAfterLast('/').uppercase(Locale.ROOT))) {
                        "Duplicate APK entry: ${entry.name}"
                    }
                }
                if (!entry.isDirectory && entry.name in selectedEntries && inspectManifests) {
                    unchecked?.remove(entry.name)
                    if (!SplitManifestInspector.isSplitApk(zip, entry.name, checkCancelled)) {
                        require(baseEntry == null) { "Split archive must contain exactly one base APK." }
                        baseEntry = entry
                    }
                } else if (!entry.isDirectory && entry.name in selectedEntries) {
                    val lower = entry.name.lowercase(Locale.ROOT)
                    if (baseEntry == null && SplitApkPreparer.isExplicitBaseApkEntryName(lower)) {
                        baseEntry = entry
                    }
                    if (!isConfigApkEntryName(lower)) {
                        if (entry.size >= 0 && (largestNonConfig == null || entry.size > (largestNonConfig?.size ?: -1))) {
                            largestNonConfig = entry
                        }
                    }
                    updateFallback(entry)
                }
                if (sizeInDescriptor) {
                    zip.closeEntry() // Populate the actual ZIP sizes before invoking the caller's validator.
                    validateEntry(entry)
                }
                entry = zip.nextEntry
            }
        }

        if (inspectManifests) {
            require(unchecked.isNullOrEmpty()) { "Missing split APK entries." }
            return baseEntry?.name
        }
        return baseEntry?.name
            ?: largestNonConfig?.name
            ?: bestFallback?.name
    }

    private fun isConfigApkEntryName(entryName: String): Boolean {
        val fileName = entryName.replace('\\', '/').substringAfterLast('/')
            .lowercase(Locale.ROOT)
        return fileName.startsWith("config") ||
            fileName.contains("split_config") ||
            fileName.contains("config.")
    }

    private fun validateArchiveEntries(
        entries: Sequence<ZipEntry>,
        checkTotalSize: Boolean,
        selectedEntries: Set<String>,
        maxArchiveEntries: Int,
        validateEntryName: (String) -> Unit,
        validateEntry: (ZipEntry) -> Unit,
        checkCancelled: () -> Unit
    ) {
        val exactNames = HashSet<String>()
        val apkNames = HashSet<String>()
        var entryCount = 0
        var totalBytes = 0L
        entries.forEach { entry ->
            checkCancelled()
            entryCount++
            require(entryCount <= maxArchiveEntries) {
                "Archive contains more than $maxArchiveEntries ZIP entries."
            }
            validateEntryName(entry.name)
            validateEntry(entry)
            require(exactNames.add(entry.name)) {
                "Duplicate ZIP entry: ${entry.name}"
            }
            if (!entry.isDirectory && entry.name in selectedEntries) {
                // Count only modules the worker will extract, not standalone alternatives.
                // The streaming fallback enforces its own byte limit in BoundedSplitZipStream.
                if (checkTotalSize) totalBytes = SplitApkPreparer.checkedSplitTotal(totalBytes, entry)
                require(apkNames.add(entry.name.substringAfterLast('/').uppercase(Locale.ROOT))) {
                    "Duplicate APK entry: ${entry.name}"
                }
            }
        }
    }

    data class ExtractedApk(
        val file: File,
        val cleanup: () -> Unit = {}
    )
}

private fun java.io.InputStream.copyToBounded(
    output: java.io.OutputStream,
    maxBytes: Long,
    checkCancelled: () -> Unit
) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var copied = 0L
    while (true) {
        checkCancelled()
        val count = read(buffer)
        if (count < 0) break
        copied = Math.addExact(copied, count.toLong())
        require(copied <= maxBytes) {
            "Extracted APK exceeds the supported size limit."
        }
        output.write(buffer, 0, count)
    }
}
