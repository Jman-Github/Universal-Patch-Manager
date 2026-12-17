package app.universal.patch.manager.domain.installer

import app.universal.patch.manager.patcher.split.SplitApkFiles
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import app.universal.patch.manager.patcher.split.SplitManifestInspector
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** Stop large session writes between chunks, before the caller syncs or commits the session. */
internal suspend fun InputStream.copyInstallPayloadTo(output: OutputStream) {
    val context = currentCoroutineContext()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        context.ensureActive()
        val count = read(buffer)
        context.ensureActive()
        if (count < 0) return
        output.write(buffer, 0, count)
    }
}

/** Keep extracted APKs alive until the installer has completed or been cancelled. */
internal suspend fun <T> withInstallApkFiles(
    source: File,
    cacheDirectory: File,
    install: suspend (List<File>) -> T
): T = withContext(Dispatchers.IO) {
    if (!SplitApkPreparer.isSplitArchive(source)) return@withContext install(listOf(source))
    val directory = Files.createTempDirectory(cacheDirectory.toPath(), "split-install-").toFile()
    try {
        val checkCancelled = { coroutineContext.ensureActive() }
        val files = runInterruptible {
            val entries = SplitApkPreparer.splitApkEntryNames(source, checkCancelled = checkCancelled)
            SplitApkFiles.extract(source, directory, entries)
            SplitManifestInspector.directoryOrder(directory, checkCancelled).map(directory::resolve)
        }
        install(files)
    } finally {
        directory.deleteRecursively()
    }
}
