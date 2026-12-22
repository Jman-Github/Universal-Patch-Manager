package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.patcher.patch.ReseamBundleFormat
import app.universal.patch.manager.patcher.reseam.ReseamRuntimeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

class LocalPatchBundle(
    name: String,
    uid: Int,
    displayName: String?,
    createdAt: Long?,
    updatedAt: Long?,
    error: Throwable?,
    directory: File,
    enabled: Boolean
) : PatchBundleSource(name, uid, displayName, createdAt, updatedAt, error, directory, enabled) {
    private fun publishLocal(file: File) {
        if (ReseamBundleFormat.isBundle(file)) {
            // The runtime checks the signer beside the archive, not in the shared import cache.
            if (hasInstalled()) ReseamRuntimeBridge.loadMetadata(file.absolutePath)
        } else {
            require(!directory.resolve("reseam-signer").exists() && !ReseamBundleFormat.isCandidate(file)) {
                "Expected a signed Reseam bundle."
            }
            requireBundleDex(file, "Patch bundle")
        }
        publishBundle(file)
    }

    suspend fun replace(
        patches: InputStream,
        totalBytes: Long? = null,
        onProgress: ((bytesRead: Long, totalBytes: Long?) -> Unit)? = null
    ) {
        withContext(Dispatchers.IO) {
            val staging = stagingFile()
            try {
                staging.outputStream().use { outputStream ->
                    val buffer = ByteArray(256 * 1024)
                    var readTotal = 0L
                    while (true) {
                        val read = patches.read(buffer)
                        if (read == -1) break
                        outputStream.write(buffer, 0, read)
                        readTotal += read
                        onProgress?.invoke(readTotal, totalBytes)
                    }
                }
                publishLocal(staging)
            } finally {
                staging.delete()
            }
        }
    }

    suspend fun replaceFromTempFile(
        tempFile: File,
        totalBytes: Long? = null,
        onProgress: ((bytesRead: Long, totalBytes: Long?) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (tempFile.parentFile != directory && ReseamBundleFormat.isBundle(tempFile)) {
            return@withContext false // Copy into this source's staging directory first.
        }
        val length = tempFile.length()
        try {
            publishLocal(tempFile)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            return@withContext false
        }
        onProgress?.invoke(length, totalBytes)
        return@withContext true
    }

    override fun copy(
        error: Throwable?,
        name: String,
        displayName: String?,
        createdAt: Long?,
        updatedAt: Long?,
        enabled: Boolean
    ) = LocalPatchBundle(
        name,
        uid,
        displayName,
        createdAt,
        updatedAt,
        error,
        directory,
        enabled
    )
}
