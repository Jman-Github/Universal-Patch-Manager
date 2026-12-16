package app.universal.patch.manager.patcher.runtime

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class JvmAotCacheTest {
    @Test fun separatesRuntimeHostAndHeapChangesAndBoundsOldCaches() {
        val root = createTempDirectory("aot-test").toFile()
        try {
            val first = JvmAotCache(root, File("runtime1"), File("host1"), 1536)
            first.prepare()
            assertNotEquals(first.cache, JvmAotCache(root, File("runtime2"), File("host1"), 1536).cache)
            assertNotEquals(first.cache, JvmAotCache(root, File("runtime1"), File("host2"), 1536).cache)
            assertNotEquals(first.cache, JvmAotCache(root, File("runtime1"), File("host1"), 1024).cache)
            repeat(12) { JvmAotCache(root, File("runtime$it"), File("host$it"), 1536).prepare() }
            assertTrue(root.listFiles()!!.size <= 8)
        } finally { root.deleteRecursively() }
    }
    @Test fun stopsAfterThreeFailuresAndClearingCacheAllowsRetry() {
        val root = createTempDirectory("aot-test").toFile()
        try {
            val entry = JvmAotCache(root, File("runtime"), File("host"), 1536)
            entry.prepare()
            repeat(3) { assertTrue(entry.canRecord()); entry.failed(Exception("failed\nreason")) }
            assertFalse(entry.canRecord())
            entry.configuration.writeText("partial")
            entry.staging.writeText("partial")
            entry.discardRecording()
            assertFalse(entry.configuration.exists())
            assertFalse(entry.staging.exists())
            root.deleteRecursively()
            entry.prepare()
            assertTrue(entry.canRecord())
        } finally { root.deleteRecursively() }
    }
}
