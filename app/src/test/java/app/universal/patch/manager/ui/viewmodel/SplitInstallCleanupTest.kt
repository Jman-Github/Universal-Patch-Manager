package app.universal.patch.manager.ui.viewmodel

import android.content.pm.PackageInstaller
import app.universal.patch.manager.domain.installer.completeFromSessionFinished
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SplitInstallCleanupTest {
    @Test
    fun pickerCopiesWithTheSameNameBelongOnlyToTheirAttempt() = runBlocking {
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            val first = root.resolve("first").apply { mkdir() }
            val other = root.resolve("other").apply { mkdir() }
            val original = root.resolve("bundle.apks").apply { writeText("original") }
            val otherInput = stageSplitInstallInput(other, original.name, {}) { original.inputStream() }
            for (cancelled in listOf(false, true)) {
                var checks = 0
                try {
                    val error = runCatching {
                        stageSplitInstallInput(first, original.name, {
                            if (cancelled && ++checks == 2) throw kotlinx.coroutines.CancellationException("cancelled copy")
                        }) {
                            object : java.io.ByteArrayInputStream(ByteArray(DEFAULT_BUFFER_SIZE * 2)) {
                                override fun read(b: ByteArray, off: Int, len: Int): Int {
                                    if (!cancelled && pos > 0) throw java.io.IOException("provider disconnected")
                                    return super.read(b, off, len)
                                }
                            }
                        }
                    }.exceptionOrNull()
                    kotlin.test.assertTrue(if (cancelled) error is kotlinx.coroutines.CancellationException else error is java.io.IOException)
                    assertEquals(DEFAULT_BUFFER_SIZE.toLong(), first.listFiles()!!.single().length())
                } finally { finishSplitInstall({ first.deleteRecursively() }, {}) }
                assertEquals("original", otherInput.readText())
                assertEquals("original", original.readText())
                kotlin.test.assertFalse(first.exists())
                first.mkdir()
            }
        } finally { root.deleteRecursively() }
        Unit
    }

    @Test
    fun providerDisplayNameDoesNotBecomeTheStagedFilename() {
        val workspace = kotlin.io.path.createTempDirectory().toFile()
        try {
            val bytes = java.io.ByteArrayOutputStream().also { out ->
                java.util.zip.ZipOutputStream(out).use { zip ->
                    zip.putNextEntry(java.util.zip.ZipEntry("splits/base-master.apk"))
                    zip.write(1); zip.closeEntry()
                }
            }.toByteArray()
            for (name in listOf("a".repeat(250) + ".apks", "Downloaded application", null)) {
                val staged = stageSplitInstallInput(workspace, name, {}) { bytes.inputStream() }
                kotlin.test.assertTrue(app.universal.patch.manager.patcher.split.SplitApkPreparer.isSplitArchive(staged))
                assertEquals(workspace, staged.parentFile)
                kotlin.test.assertTrue(staged.delete())
            }
            val ordinary = java.io.ByteArrayOutputStream().also { out ->
                java.util.zip.ZipOutputStream(out).use { zip ->
                    for (entry in listOf("AndroidManifest.xml", "splits/base-master.apk")) {
                        zip.putNextEntry(java.util.zip.ZipEntry(entry)); zip.write(1); zip.closeEntry()
                    }
                }
            }.toByteArray()
            val staged = stageSplitInstallInput(workspace, null, {}) { ordinary.inputStream() }
            kotlin.test.assertFalse(app.universal.patch.manager.patcher.split.SplitApkPreparer.isSplitArchive(staged))
        } finally { workspace.deleteRecursively() }
    }

    @Test
    fun openAppUsesOnlyAnArchiveNameThatMatchesInstalledApks() {
        val target = "org.example.my_app"
        for (extension in listOf("apks", "apkm", "XAPK", "zip", "apk")) {
            assertEquals(target, verifiedSplitPackageFromName("folder/${target}_42.$extension") { it == target })
            assertEquals(target, verifiedSplitPackageFromName("$target.$extension") { it == target })
        }
        kotlin.test.assertNull(verifiedSplitPackageFromName("org.other.app.apks") { false })
        kotlin.test.assertNull(verifiedSplitPackageFromName("$target.apks") { throw SecurityException("package invisible") })
        kotlin.test.assertNull(verifiedSplitPackageFromName("not a package.apks") { error("unusable name") })
    }

    @Test
    fun `system rejection cancels both split tools while an install conflict stays a failure`() {
        val aborted = InstallOutcome(android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED, "User rejected permissions")
        assertFailsWith<kotlinx.coroutines.CancellationException> { aborted.requireInstalled(false) { "unknown" } }
        aborted.requireInstalled(true) { error("verified APKs should not fail") }
        val conflict = InstallOutcome(android.content.pm.PackageInstaller.STATUS_FAILURE_CONFLICT, "signature mismatch")
        assertEquals("signature mismatch", assertFailsWith<java.io.IOException> {
            conflict.requireInstalled(false) { "unknown" }
        }.message)
    }

    @Test
    fun `signature split installer preserves delayed rejection and accepts callback-only success`() = runBlocking {
        val success = InstallOutcome(PackageInstaller.STATUS_SUCCESS, null)
        val result = CompletableDeferred<InstallOutcome>()
        val failure = InstallOutcome(PackageInstaller.STATUS_FAILURE, null)
        result.completeFromSessionFinished(false, success, failure, this)
        val conflict = InstallOutcome(PackageInstaller.STATUS_FAILURE_CONFLICT, "signature mismatch")
        kotlin.test.assertTrue(result.complete(conflict))
        assertEquals(conflict, result.await())

        val callbackOnly = CompletableDeferred<InstallOutcome>()
        callbackOnly.completeFromSessionFinished(true, success, failure, this)
        kotlin.test.assertTrue(callbackOnly.isCompleted)
        assertEquals(success, callbackOnly.await())
    }

    @Test
    fun `cancelled install finishes cleanup before releasing retry`() = runBlocking {
        val events = mutableListOf<String>()
        val install = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                finishSplitInstall({ events += "cleaned" }, { events += "retry" })
            }
        }
        install.cancelAndJoin()
        assertEquals(listOf("cleaned", "retry"), events)
    }

    @Test
    fun `cleanup failure still releases the attempt`() = runBlocking {
        var releases = 0
        assertFailsWith<IllegalStateException> {
            finishSplitInstall({ error("cleanup failed") }, { releases++ })
        }
        assertEquals(1, releases)
    }
}
