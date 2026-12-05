package app.universal.patch.manager.domain.repository

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable

@Serializable
internal data class BundleFileStamp(val size: Long, val lastModified: Long) {
    companion object {
        fun read(file: File): BundleFileStamp? = runCatching {
            file.length().takeIf { it > 0L }?.let { BundleFileStamp(it, file.lastModified()) }
        }.getOrNull()
    }
}

internal fun writeBundleCacheFile(target: File, value: String, maxBytes: Int) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    if (bytes.size > maxBytes) {
        target.delete()
        return
    }
    val staging = File.createTempFile("bundle-cache-", ".tmp", target.parentFile)
    try {
        staging.writeBytes(bytes)
        Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        staging.delete()
    }
}
