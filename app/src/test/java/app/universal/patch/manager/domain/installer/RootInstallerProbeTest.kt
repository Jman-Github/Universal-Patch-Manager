package app.universal.patch.manager.domain.installer

import app.universal.patch.manager.domain.installer.root.RootCommandResult
import app.universal.patch.manager.domain.installer.root.RootShellGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RootInstallerProbeTest {
    @Test fun invalidMountLinksFailBeforeTheBindCommand() = fixture {
        val command = inRootMountNamespace("echo started").replace("/system/bin/sh", "sh")
        for (link in listOf("/proc/self/ns/mnt", "/proc/1/ns/mnt")) {
            for (broken in listOf("echo 'mnt:[bad]'", "echo 'mnt:[1'", "return 1", ":")) {
                setup = "readlink() { if [ \"\$1\" = $link ]; then $broken; else echo 'mnt:[1]'; fi; }\n" +
                    "nsenter() { echo unexpected; return 1; }"
                val result = run(command)
                assertTrue(result.stdout.isEmpty(), "$link $broken: $result")
                assertEquals(44, result.status, "$link $broken")
            }
        }
    }

    @Test fun namespaceWrapperPreservesTheStartedCommandStatus() = fixture {
        setup = "readlink() { echo 'mnt:[1]'; }\nnsenter() { echo unexpected; return 1; }"
        for (status in listOf(0, 1, 43)) {
            val command = inRootMountNamespace("echo started; exit $status").replace("/system/bin/sh", "sh")
            val result = run(command)
            assertEquals(listOf("started"), result.stdout)
            assertEquals(status, result.status)
        }
    }

    @Test fun installedRequiresCompletedObservation() = fixture {
        for (result in inconclusive) {
            reply = result
            assertFailsWith<IllegalStateException>(result.toString()) { installed() }
        }
    }

    @Test fun mountedRequiresCompletedObservation() = fixture {
        for (result in inconclusive) {
            reply = result
            assertFailsWith<IllegalStateException>(result.toString()) { mounted() }
        }
    }

    @Test fun inaccessibleOrPartialDirectoryScanCannotProveAbsence() = fixture {
        for (failure in listOf("return 1", "echo \"\$1\"; return 1", ":", "echo unexpected")) {
            setup = "find() { $failure; }"
            assertFailsWith<IllegalStateException>(failure) { installed() }
        }
    }

    @Test fun legacyLookupFailureSurvivesAnEmptyModuleDirectory() = fixture {
        File(dir, "adb/revanced/com.example.app").mkdirs()
        setup = "find() { case \"\$1\" in */revanced/*) return 1 ;; *) command find \"\$@\" ;; esac; }"
        assertFailsWith<IllegalStateException> { installed() }
    }

    @Test fun currentOrLegacyEvidenceConfirmsInstallation() = fixture {
        assertFalse(installed())
        module.mkdirs()
        assertTrue(installed())
        assertTrue(module.delete())
        val legacy = File(dir, "adb/revanced/com.example.app")
        legacy.mkdirs()
        assertFalse(installed())
        File(legacy, "com.example.app.apk").createNewFile()
        assertTrue(installed())
    }

    @Test fun targetReadFailureIsNotStock() = fixture {
        for (failure in listOf("return 1", "echo 7:1; return 1", ":", "echo unknown", "echo 7:1; echo 7:2")) {
            setup = "stat() { $failure; }"
            assertFailsWith<IllegalStateException>(failure) { mounted() }
        }
    }

    @Test fun sourceReadFailureIsNotAnInodeComparison() = fixture {
        module.mkdirs()
        File(module, "com.example.app.apk").createNewFile()
        setup = "stat() { echo 7:1; [ \"\$3\" = ./base.apk ]; }"
        assertFailsWith<IllegalStateException> { mounted() }
    }

    @Test fun failedOrMalformedMountTableCannotProveStock() = fixture {
        setup = "awk() { echo no; return 1; }"
        assertFailsWith<IllegalStateException> { mounted() }
        setup = ""
        for (table in listOf("", "bad", "${mountInfo.readText()}truncated\n")) {
            mountInfo.writeText(table)
            assertFailsWith<IllegalStateException> { mounted() }
        }
    }

    @Test fun stockAndBindObservationsRemainDistinct() = fixture {
        module.mkdirs()
        File(module, "com.example.app.apk").createNewFile()
        assertFalse(mounted())
        setup = "stat() { echo 7:1; }"
        assertTrue(mounted())
        setup = ""
        mountInfo.appendText("2 1 0:1 ./adb/modules/com.example.app-revanced/com.example.app.apk\\040(deleted) ./base.apk rw - ext4 disk rw\n")
        assertTrue(mounted())
    }

    @Test fun foreignLayerCoversPayloadEvenWithRelativeAlias() = fixture {
        module.mkdirs()
        File(module, "com.example.app.apk").createNewFile()
        setup = "stat() { if [ \"\$3\" = ./base.apk ]; then echo 7:1; else echo 7:2; fi; }"
        val payload = "/adb/modules/com.example.app-revanced/com.example.app.apk"
        val lower = "17 1 0:1 $payload ./base.apk rw - ext4 disk rw\n"
        val upper = "3 17 0:1 /foreign.apk ./base.apk rw - ext4 disk rw\n"
        val root = mountInfo.readText()
        for (layers in listOf(lower + upper, upper + lower)) {
            mountInfo.writeText(root + layers)
            assertFalse(mounted(), "Covered payload must not offer Use stock")
        }
    }

    @Test fun deletedSourceOnlyCountsWhenVisible() = fixture {
        val payload = "./adb/modules/com.example.app-revanced/com.example.app.apk\\040(deleted)"
        val root = mountInfo.readText()
        mountInfo.writeText(root + "2 1 0:1 / ./base.apk rw - ext4 $payload rw\n")
        assertTrue(mounted())
        mountInfo.appendText("3 2 0:1 /foreign.apk ./base.apk rw - ext4 disk rw\n")
        assertFalse(mounted(), "Covered deleted source must not offer Use stock")
    }

    @Test fun visibleDeletedPayloadAboveStockShadowIsStillMounted() = fixture {
        val dir = "/adb/modules/com.example.app-revanced"
        mountInfo.appendText("2 9 0:1 $dir/com.example.app.apk\\040(deleted) ./base.apk rw - ext4 disk rw\n")
        mountInfo.appendText("9 1 0:1 $dir/com.example.app-stock.apk ./base.apk rw - ext4 disk rw\n")
        assertTrue(mounted())
    }

    @Test fun escapedBindTargetMatchesOnlyItsVisibleLayer() = fixture {
        val target = "./app owner's dir/base.apk"
        File(dir, target).apply { parentFile.mkdirs(); createNewFile() }
        val encoded = "./app\\040owner's\\040dir/base.apk"
        val payload = "./adb/modules/com.example.app-revanced/com.example.app.apk\\040(deleted)"
        val probe = RootAppProbe(this)
        mountInfo.appendText("2 1 0:1 $payload $encoded rw - ext4 disk rw\n")
        assertTrue(probe.isMounted("com.example.app", target), "Visible deleted bind on escaped path")
        assertFalse(mounted(), "A different base must remain stock")
        mountInfo.appendText("3 2 0:1 /foreign.apk $encoded rw - ext4 disk rw\n")
        assertFalse(probe.isMounted("com.example.app", target), "Covered bind on escaped path")
    }

    @Test fun ambiguousTargetLayersCannotEstablishVisibility() = fixture {
        val payload = "/adb/modules/com.example.app-revanced/com.example.app.apk"
        val root = mountInfo.readText()
        for (other in listOf("2 1", "3 1")) {
            mountInfo.writeText(root + "2 1 0:1 $payload ./base.apk rw - ext4 disk rw\n" +
                "$other 0:1 /foreign.apk ./base.apk rw - ext4 disk rw\n")
            assertFailsWith<IllegalStateException>(other) { mounted() }
        }
    }

    @Test fun redirectOwnershipTakesPrecedenceOverBindChecks() = fixture {
        setup = "stat() { return 1; }"
        rules = listOf("./base.apk -> /data/adb/modules/com.example.app-revanced/com.example.app.apk [UID: 0-4294967295 excl 1000]")
        assertTrue(mounted())
        rules = listOf("./base.apk -> /other.apk")
        assertFalse(mounted())
    }

    @Test fun cancellationPropagates() = fixture {
        cancel = true
        assertFailsWith<CancellationException> { installed() }
        assertFailsWith<CancellationException> { mounted() }
    }

    private val inconclusive = listOf(
        RootCommandResult(1, emptyList(), emptyList()),
        RootCommandResult(-1, emptyList(), emptyList()),
        RootCommandResult(1, listOf("no"), emptyList()),
        RootCommandResult(0, emptyList(), emptyList()),
        RootCommandResult(0, listOf("unknown"), emptyList()),
        RootCommandResult(0, listOf("yes", "no"), emptyList()),
        RootCommandResult(0, listOf("no"), listOf("denied"))
    )

    private fun fixture(test: suspend Fixture.() -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("root-app-probe").toFile()
        try {
            Fixture(dir).test()
        } finally {
            dir.deleteRecursively()
        }
    }

    private class Fixture(val dir: File) : RootShellGateway {
        private val probe = RootAppProbe(this)
        val module = File(dir, "adb/modules/com.example.app-revanced")
        val mountInfo = File(dir, "mountinfo")
        var setup = ""
        var rules = emptyList<String>()
        var reply: RootCommandResult? = null
        var cancel = false

        init {
            module.parentFile.mkdirs()
            File(dir, "base.apk").createNewFile()
            mountInfo.writeText("1 0 0:1 / / rw - rootfs rootfs rw\n")
        }

        suspend fun installed() = probe.isInstalled("com.example.app")
        suspend fun mounted() = probe.isMounted("com.example.app", "./base.apk")

        override suspend fun runIsolatedBounded(command: String, timeoutSeconds: Long, operation: String) =
            when (operation) {
                "NoMount probe" -> RootCommandResult(0, listOf("/data/adb/ksu/bin/nm 22"), emptyList())
                "NoMount rule check" -> RootCommandResult(0, rules, emptyList())
                else -> error("Unexpected operation: $operation")
            }

        override suspend fun run(command: String): RootCommandResult {
            if (cancel) throw CancellationException("cancelled")
            reply?.let { return it }
            val local = command.replace("/data/adb", "./adb").replace("/proc/self/mountinfo", "./mountinfo")
            val bash = System.getenv("URV_TEST_SHELL")
                ?: File("C:/Program Files/Git/bin/bash.exe").takeIf { it.isFile }?.path ?: "bash"
            val process = ProcessBuilder(bash, "--posix", "-s").directory(dir).start()
            process.outputStream.bufferedWriter().use { it.write("$setup\n$local\n") }
            val stdout = process.inputStream.bufferedReader().readLines()
            val stderr = process.errorStream.bufferedReader().readLines()
            return RootCommandResult(process.waitFor(), stdout, stderr)
        }
    }
}
