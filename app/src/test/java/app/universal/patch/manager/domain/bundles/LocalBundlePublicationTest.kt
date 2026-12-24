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
    private fun archive(entry: String = "classes.dex", emptySecondary: Boolean = false): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry(entry))
            zip.write(byteArrayOf(1, 2, 3))
            if (emptySecondary) zip.putNextEntry(ZipEntry("classes2.dex"))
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

    private fun rejectIncomplete(candidate: ByteArray, direct: Boolean) = withSource { source, directory ->
        val original = archive()
        runBlocking { source.replace(original.inputStream()) }
        source.allowHostReplace()
        val temp = directory.resolve("candidate.tmp").apply { writeBytes(candidate) }
        assertThrows(java.io.IOException::class.java) {
            runBlocking {
                if (direct) source.replaceFromTempFile(temp) else source.replace(candidate.inputStream())
            }
        }
        assertArrayEquals(original, source.patchesJarFile.readBytes())
        assertArrayEquals(candidate, temp.readBytes())
    }

    @Test fun streamRejectsMissingDex() = rejectIncomplete(archive("patch.class"), false)
    @Test fun tempRejectsMissingDex() = rejectIncomplete(archive("patch.class"), true)
    @Test fun streamRejectsEmptySecondaryDex() = rejectIncomplete(archive(emptySecondary = true), false)
    @Test fun tempRejectsEmptySecondaryDex() = rejectIncomplete(archive(emptySecondary = true), true)

    @Test fun pinnedReseamCannotBeReplacedWithDex() = withSource { source, directory ->
        val original = archive("manifest.toml")
        source.patchesJarFile.writeBytes(original)
        directory.resolve("reseam-signer").writeText("signer")
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { source.replace(archive().inputStream()) }
        }
        assertArrayEquals(original, source.patchesJarFile.readBytes())
    }

    @Test fun validTempArchiveReplacesOldBundle() = withSource { source, directory ->
        runBlocking { source.replace(archive().inputStream()) }
        source.allowHostReplace()
        val replacement = archive("classes.DEX")
        val temp = directory.resolve("replacement.tmp").apply { writeBytes(replacement) }
        check(runBlocking { source.replaceFromTempFile(temp) })
        assertArrayEquals(replacement, source.patchesJarFile.readBytes())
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
