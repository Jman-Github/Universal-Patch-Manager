package app.universal.patch.manager.domain.bundles

import kotlinx.coroutines.runBlocking
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalBundlePublicationTest {
    private fun archive(): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("fixture"))
            zip.write(byteArrayOf(1, 2, 3))
        }
    }.toByteArray()

    private fun signed(bytes: ByteArray): ByteArray {
        val key = Ed25519PrivateKeyParameters(SecureRandom())
        val message = "MorpheSig1".toByteArray() + MessageDigest.getInstance("SHA-256").digest(bytes)
        val signature = Ed25519Signer().apply {
            init(true, key)
            update(message, 0, message.size)
        }.generateSignature()
        val encoder = Base64.getEncoder()
        val comment = "MorpheSig1 ${encoder.encodeToString(key.generatePublicKey().encoded)} ${encoder.encodeToString(signature)}".toByteArray()
        return bytes.copyOf(bytes.size - 2) + byteArrayOf(comment.size.toByte(), (comment.size ushr 8).toByte()) + comment
    }

    private fun withSource(block: (LocalPatchBundle, java.io.File) -> Unit) {
        val directory = Files.createTempDirectory("upm-signed-bundle").toFile()
        try {
            block(LocalPatchBundle("Test", 1, null, null, null, null, directory, true), directory)
        } finally {
            directory.walkTopDown().forEach { it.setWritable(true) }
            directory.deleteRecursively()
        }
    }

    @Test fun rejectedReplacementKeepsInstalledSignedBundle() = withSource { source, _ ->
        val original = signed(archive())
        runBlocking { source.replace(original.inputStream()) }
        for (invalid in listOf(archive(), signed(archive()), original.copyOf(16))) {
            assertThrows(Exception::class.java) { runBlocking { source.replace(invalid.inputStream()) } }
            assertArrayEquals(original, source.patchesJarFile.readBytes())
        }
    }

    // Android renames over the read-only installed bundle, which Windows refuses. Lifting the flag
    // lets a host run reach the same outcome, and only a signer check can refuse it from there.
    private fun LocalPatchBundle.allowHostReplace() = patchesJarFile.setWritable(true)

    @Test fun resetSignerTrustsAndPinsTheNextBundle() = withSource { source, _ ->
        runBlocking { source.replace(signed(archive()).inputStream()) }
        source.resetTrustedSigner()
        val replacement = signed(archive())
        source.allowHostReplace()
        runBlocking { source.replace(replacement.inputStream()) }
        assertArrayEquals(replacement, source.patchesJarFile.readBytes())
        // The new signer is pinned in turn
        source.allowHostReplace()
        assertThrows(SecurityException::class.java) { runBlocking { source.replace(signed(archive()).inputStream()) } }
        assertArrayEquals(replacement, source.patchesJarFile.readBytes())
    }

    @Test fun installedBundleFailingItsSignatureCanBeReplaced() = withSource { source, directory ->
        runBlocking { source.replace(signed(archive()).inputStream()) }
        // As installed before signers were pinned, then damaged inside its entry data
        directory.resolve("morphe-signing.key").delete()
        val installed = source.patchesJarFile.apply { setWritable(true) }
        installed.writeBytes(installed.readBytes().also { it[40] = (it[40] + 1).toByte() })
        val replacement = archive()
        runBlocking { source.replace(replacement.inputStream()) }
        assertArrayEquals(replacement, source.patchesJarFile.readBytes())
    }
}
