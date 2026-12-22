package app.universal.patch.manager.ui.viewmodel

import app.universal.patch.manager.data.platform.SharedApkFiles
import app.universal.patch.manager.domain.storage.CacheCleanupGuard
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class ApkArchitectureCheckTest {
    private fun File.writeLibrary(abi: String) {
        ZipOutputStream(outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("lib/$abi/libsample.so"))
            zip.write(1)
        }
    }

    @Test
    fun sharedOwnerResolvesUnderGuardAndKeepsItsOwnDecision() = runBlocking {
        val root = createTempDirectory("shared-abi").toFile()
        try {
            val owners = root.resolve("owners").apply { mkdir() }
            val source = root.resolve("foreign.apk").apply { writeLibrary("x86") }
            val owner = owners.resolve("durable.apk")
            SharedApkFiles.copy(source, owner, listOf(owners))
            val blob = SharedApkFiles.resolve(owner)
            assertNotEquals(owner, blob)
            val reference = object : File(owner.path) {
                override fun length(): Long {
                    assertTrue("unguarded reference lookup", CacheCleanupGuard.isCacheInUse)
                    return super.length()
                }
            }
            val check = ApkArchitectureCheck(root, listOf("arm64-v8a"))
            withTimeout(5000) {
                for (accept in listOf(false, true)) {
                    val pick = async { check.confirm(reference) }
                    while (!pick.isCompleted && check.warning.value == null) yield()
                    assertFalse("foreign shared APK approved without a warning", pick.isCompleted)
                    val warning = requireNotNull(check.warning.value)
                    assertEquals(listOf("x86"), warning.apk)
                    assertEquals(listOf("arm64-v8a"), warning.device)
                    assertFalse(CacheCleanupGuard.isCacheInUse)
                    warning.decision.complete(accept)
                    assertEquals(accept, pick.await())
                    assertNull(check.warning.value)
                    assertEquals(blob, SharedApkFiles.resolve(owner))
                    assertArrayEquals(source.readBytes(), blob.readBytes())
                }
                assertTrue(ApkArchitectureCheck(root, listOf("x86")).confirm(owner))
            }
        } finally { root.deleteRecursively() }
    }

    @Test
    fun brokenSharedReferencesAreNotOrdinaryUnknownApks() = runBlocking {
        val root = createTempDirectory("broken-abi").toFile()
        try {
            val owners = root.resolve("owners").apply { mkdir() }
            val source = root.resolve("unknown.apk").apply { writeText("unknown") }
            val check = ApkArchitectureCheck(root, listOf("arm64-v8a"))
            assertTrue(check.confirm(source))
            val owner = owners.resolve("picked.apk")
            SharedApkFiles.copy(source, owner, listOf(owners))
            val blob = SharedApkFiles.resolve(owner)
            assertNotEquals(owner, blob)
            assertTrue(blob.delete())
            assertFalse("missing blob", check.confirm(owner))
            owner.writeText(owner.readText().replace(blob.canonicalPath, source.canonicalPath))
            assertFalse("invalid pool path", check.confirm(owner))
            assertNull(check.warning.value)
            assertFalse(CacheCleanupGuard.isCacheInUse)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun splitScanExcludesCleanupButPromptDoesNot() = runBlocking {
        val root = createTempDirectory("abi-cleanup").toFile()
        try {
            val base = root.resolve("base.apk").apply { writeLibrary("x86") }
            val archive = root.resolve("foreign.apks")
            ZipOutputStream(archive.outputStream()).use { zip ->
                for (name in listOf("base.apk", "config.x86.apk")) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(base.readBytes())
                }
            }
            val workspace = root.resolve("cache").apply { mkdirs() }
            val cache = object : File(workspace.path) {
                var attempted = false
                override fun toPath() = super.toPath().also {
                    attempted = true
                    CacheCleanupGuard.runIfIdle { workspace.renameTo(root.resolve("detached")) }
                }
            }
            val check = ApkArchitectureCheck(cache, listOf("arm64-v8a"))
            withTimeout(5000) {
                val pick = async { check.confirm(archive) }
                while (!pick.isCompleted && check.warning.value == null) yield()
                assertTrue(cache.attempted)
                assertFalse("cleanup bypassed foreign split warning", pick.isCompleted)
                val warning = requireNotNull(check.warning.value)
                assertEquals(listOf("x86"), warning.apk)
                assertEquals(true, CacheCleanupGuard.runIfIdle { workspace.listFiles()!!.isEmpty() })
                warning.decision.complete(false)
                assertFalse(pick.await())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun compatiblePickSupersedesSlowForeignSplitBeforeWarning() = runBlocking {
        val directory = createTempDirectory("abi-race").toFile()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val foreign = File(directory, "foreign.apk").apply { writeLibrary("x86") }
            val compatible = File(directory, "compatible.apk").apply { writeLibrary("arm64-v8a") }
            val archive = File(directory, "foreign.apks")
            ZipOutputStream(archive.outputStream()).use { zip ->
                for (entry in listOf("base.apk", "config.x86.apk")) {
                    zip.putNextEntry(ZipEntry(entry))
                    zip.write(foreign.readBytes())
                }
            }
            val slow = object : File(archive.path) {
                override fun exists(): Boolean {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return super.exists()
                }
            }
            val check = ApkArchitectureCheck(directory, listOf("arm64-v8a"))
            withTimeout(10000) {
                val first = async(start = CoroutineStart.UNDISPATCHED) { check.confirm(slow) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(check.confirm(compatible))
                release.countDown()
                while (!first.isCompleted && check.warning.value == null) yield()
                assertNull("stale warning", check.warning.value)
                assertFalse(first.await())
                assertFalse(directory.listFiles()!!.any { it.name.startsWith("split-abis-") })

                val retry = async { check.confirm(archive) }
                val warning = check.warning.filterNotNull().first()
                assertEquals(listOf("x86"), warning.apk)
                warning.decision.complete(true)
                assertTrue(retry.await())
            }
        } finally {
            release.countDown()
            directory.deleteRecursively()
        }
    }

    @Test
    fun replacingVisibleWarningDoesNotDropSecondForeignPick() = runBlocking {
        val directory = createTempDirectory("abi-replace").toFile()
        try {
            val file = File(directory, "input.apk").apply { writeLibrary("x86") }
            val check = ApkArchitectureCheck(directory, listOf("arm64-v8a"))
            withTimeout(5000) {
                val first = async { check.confirm(file) }
                val stale = check.warning.filterNotNull().first()
                val second = async { check.confirm(file) }
                while (!second.isCompleted && check.warning.value === stale) yield()
                assertFalse("second pick dropped", second.isCompleted)
                assertFalse(stale.decision.complete(true))
                assertFalse(first.await())
                val latest = check.warning.filterNotNull().first()
                assertNotSame(stale, latest)
                latest.decision.complete(true)
                assertTrue(second.await())
                assertNull(check.warning.value)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun cancellingDiscoveryStopsBeforeSplitExtraction() = runBlocking {
        val directory = createTempDirectory("abi-cancel").toFile()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val base = File(directory, "base.apk").apply { writeLibrary("x86") }
            val slow = object : File(directory, "input.apks") {
                override fun exists(): Boolean {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return super.exists()
                }
            }
            ZipOutputStream(slow.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("base.apk"))
                zip.write(base.readBytes())
            }
            val cache = object : File(directory.path) {
                var opened = false
                override fun toPath() = super.toPath().also { opened = true }
            }
            val check = ApkArchitectureCheck(cache, listOf("arm64-v8a"))
            val pick = async(start = CoroutineStart.UNDISPATCHED) { check.confirm(slow) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            pick.cancel()
            release.countDown()
            pick.join()
            assertTrue(pick.isCancelled)
            assertFalse("opened split workspace after cancellation", cache.opened)
            assertNull(check.warning.value)
        } finally {
            release.countDown()
            directory.deleteRecursively()
        }
    }

    @Test
    fun cancelContinueAndStaleClicksApplyOnlyToTheirOwnPick() = runBlocking {
        val directory = createTempDirectory("abi-picker").toFile()
        try {
            val file = File(directory, "input.apk")
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("lib/x86/libsample.so"))
                zip.write(1)
            }
            val check = ApkArchitectureCheck(directory, listOf("arm64-v8a"))
            withTimeout(5000) {
                val first = async { check.confirm(file) }
                val dismissed = check.warning.filterNotNull().first()
                assertEquals(listOf("x86"), dismissed.apk)
                assertEquals(listOf("arm64-v8a"), dismissed.device)
                assertFalse(first.isCompleted)
                dismissed.decision.complete(false)
                assertFalse(first.await())
                assertNull(check.warning.value)

                val second = async { check.confirm(file) }
                val accepted = check.warning.filterNotNull().first()
                assertFalse(dismissed.decision.complete(true))
                assertFalse(second.isCompleted)
                accepted.decision.complete(true)
                assertTrue(second.await())
                assertNull(check.warning.value)

                val cancelled = async { check.confirm(file) }
                check.warning.filterNotNull().first()
                cancelled.cancelAndJoin()
                assertNull(check.warning.value)
                assertTrue(ApkArchitectureCheck(directory, listOf("x86")).confirm(file))
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
