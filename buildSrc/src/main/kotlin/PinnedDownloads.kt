/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

// Code adapted from Morphe Manager; see third-party/NOTICE.txt.
// https://github.com/MorpheApp/morphe-manager/pull/1474

import org.gradle.api.GradleException
import org.gradle.api.logging.Logger
import java.io.File
import java.net.URI
import java.security.MessageDigest

/**
 * The file at [url], downloaded once into [cache] and checked against [sha256] every time it is
 * used. Builds of the runtime rarely change, so they are kept between builds.
 */
internal fun downloadPinned(url: String, sha256: String, cache: File, logger: Logger): File {
    val expected = sha256.lowercase()
    // Named after the hash, keeping the extension the archive is read by
    val cached = cache.resolve(expected + archiveExtension(url))
    if (cached.exists() && cached.sha256() == expected) return cached

    cached.parentFile.mkdirs()
    val partial = File.createTempFile(expected, ".part", cached.parentFile)
    try {
        logger.lifecycle("Downloading $url")
        val connection = URI(url).toURL().openConnection().apply {
            connectTimeout = 30_000
            readTimeout = 60_000
        }
        connection.getInputStream().use { input -> partial.outputStream().use { input.copyTo(it) } }
        val actual = partial.sha256()
        if (actual != expected) throw GradleException("$url has SHA-256 $actual instead of $expected")
        java.nio.file.Files.move(partial.toPath(), cached.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    } finally {
        partial.delete()
    }
    return cached
}

private fun archiveExtension(url: String): String {
    val name = url.substringAfterLast('/')
    return listOf(".tar.xz", ".tar.gz").firstOrNull { name.endsWith(it) } ?: ""
}

private fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
