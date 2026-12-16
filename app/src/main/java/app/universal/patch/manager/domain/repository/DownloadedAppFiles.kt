package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.patcher.split.SplitApkInspector
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.patcher.split.SplitManifestInspector
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** Saved downloads retain their original APK components, including when exported. */
internal object DownloadedAppFiles {
    fun source(directory: File): File = SharedApkFiles.resolve(
        listOf(directory.resolve("base.apks"), directory.resolve("base.apk"))
            .firstOrNull(File::isFile)
            ?: directory.listFiles()?.filter(File::isFile)?.singleOrNull()
            ?: error("Downloaded app file is missing or ambiguous: ${directory.absolutePath}"))

    fun extension(file: File): String =
        if (SplitApkPreparer.isSplitArchive(file)) "apks" else "apk"

    // Android can reject a carrier whose binary manifest still identifies the outer app.
    private fun hasReadableOuterManifest(file: File, checkCancelled: () -> Unit = {}): Boolean =
        ZipFile(file).use { zip ->
            val manifest = zip.getEntry("AndroidManifest.xml") ?: return@use false
            zip.getInputStream(manifest).use { SplitManifestInspector.hasReadableManifest(it, checkCancelled) }
        }

    /** Merge selection checks entry limits and module manifests before extracting any APK.
     * Keep the unique staging name because multiple downloads share the merge workspace. */
    fun prepareSplitMergeInput(file: File, readPackage: (File) -> Any?): File {
        if (!SplitApkPreparer.isSplitArchive(file)) {
            if (readPackage(file) != null || hasReadableOuterManifest(file)) return file
        }
        val archive = file.resolveSibling("${file.nameWithoutExtension}.apks")
        Files.move(file.toPath(), archive.toPath())
        return archive
    }

    suspend fun <T : Any> validateDownload(file: File, readPackage: (File) -> T?): Pair<File, T>? {
        val checkCancelled = coroutineContext::ensureActive
        if (!SplitApkPreparer.isSplitArchive(file, checkCancelled = checkCancelled)) {
            readPackage(file)?.let { return file to it }
            if (hasReadableOuterManifest(file, checkCancelled)) return null
        }
        checkCancelled()
        val archive = finishDownload(file, isSplitApk = true)
        val base = SplitApkInspector.extractRepresentativeApk(
            archive, requireNotNull(archive.parentFile), checkCancelled = checkCancelled
        ) ?: return null
        return try {
            readPackage(base.file)?.let { archive to it }
        } finally {
            base.cleanup()
        }
    }

    fun finishDownload(file: File, isSplitApk: Boolean): File {
        val target = file.resolveSibling(if (isSplitApk) "base.apks" else "base.apk")
        if (target != file) Files.move(file.toPath(), target.toPath())
        return target
    }

    fun export(files: List<Pair<String, File>>, output: OutputStream, asArchive: Boolean) {
        require(files.isNotEmpty())
        if (asArchive) {
            ZipOutputStream(output).use { zip ->
                files.forEach { (baseName, source) ->
                    zip.putNextEntry(ZipEntry("${baseName.replace('/', '_')}.${extension(source)}"))
                    source.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        } else {
            require(files.size == 1)
            files.single().second.inputStream().use { it.copyTo(output) }
        }
    }
}
