package app.universal.patch.manager.network.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

class RuntimePluginPayloadTest {
    private fun archive(vararg entries: Pair<String, ByteArray>): ByteArray =
        ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                entries.forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content)
                    zip.closeEntry()
                }
            }
        }.toByteArray()

    private fun withApk(bytes: ByteArray, block: (File) -> Unit) {
        val apk = Files.createTempFile("runtime-payload-", ".apk").toFile()
        try { apk.writeBytes(bytes); block(apk) } finally { apk.delete() }
    }

    @Test fun v21AcceptsItsNestedLegacyHostWithoutRequiringADuplicateAtTheApkRoot() {
        val legacy = archive("classes.dex" to byteArrayOf(1),
            "assets/jvm/revanced-legacy-patcher-core.jar" to byteArrayOf(2))
        withApk(archive("classes.dex" to byteArrayOf(1),
            "assets/jvm/revanced21-patcher-core.jar" to byteArrayOf(2),
            "assets/runtimes/revanced-legacy-runtime.jar" to legacy)) {
            validateRuntimePluginPayload(PatcherRuntimeKind.REVANCED_V21, it, listOf("x86_64"), jvmAbi = "x86_64")
        }
    }

    @Test fun legacyArchiveMustContainANonemptyNestedJvmHost() {
        val hostPath = "assets/jvm/revanced-legacy-patcher-core.jar"
        val invalidArchives = listOf(
            archive("classes.dex" to byteArrayOf(1)),
            archive("classes.dex" to byteArrayOf(1), hostPath to byteArrayOf()),
            byteArrayOf(1, 2, 3)
        )
        invalidArchives.forEach { legacy ->
            withApk(archive("classes.dex" to byteArrayOf(1),
                "assets/jvm/revanced21-patcher-core.jar" to byteArrayOf(2),
                "assets/runtimes/revanced-legacy-runtime.jar" to legacy)) {
                val error = assertThrows(IllegalArgumentException::class.java) {
                    validateRuntimePluginPayload(PatcherRuntimeKind.REVANCED_V21, it, listOf("x86_64"), jvmAbi = "x86_64")
                }
                assertTrue(error.message!!.contains(hostPath))
            }
        }
    }

    @Test fun legacyJvmHostAloneMustNotMarkTheArtRuntimeReady() {
        val host = "assets/jvm/revanced-legacy-patcher-core.jar" to byteArrayOf(1)
        for (entries in listOf(listOf(host), listOf(host, "classes.dex" to byteArrayOf()),
            listOf(host, "classes.dex" to byteArrayOf(1)))) {
            val legacy = archive(*entries.toTypedArray())
            withApk(archive("classes.dex" to byteArrayOf(1), "assets/jvm/revanced21-patcher-core.jar" to byteArrayOf(2),
                "assets/runtimes/revanced-legacy-runtime.jar" to legacy)) { apk ->
                fun validate() = validateRuntimePluginPayload(PatcherRuntimeKind.REVANCED_V21, apk, emptyList(), null)
                if (entries.any { it.first == "classes.dex" && it.second.isNotEmpty() }) validate()
                else assertTrue(assertThrows(IllegalArgumentException::class.java) { validate() }.message!!.contains("classes.dex"))
            }
        }
    }

    @Test fun missingLegacyArchiveReportsTheRuntimeAndMissingEntry() {
        withApk(archive("classes.dex" to byteArrayOf(1),
            "assets/jvm/revanced21-patcher-core.jar" to byteArrayOf(2))) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                validateRuntimePluginPayload(PatcherRuntimeKind.REVANCED_V21, it, listOf("x86_64"), jvmAbi = "x86_64")
            }
            assertTrue(error.message!!.contains("ReVanced v21"))
            assertTrue(error.message!!.contains("assets/runtimes/revanced-legacy-runtime.jar"))
        }
    }

    @Test fun customArtOnlyEnginesRemainUsableWithoutWeakeningCatalogOrReplacementChecks() {
        val dex = "classes.dex" to byteArrayOf(1)
        for ((kind, host) in listOf(
            PatcherRuntimeKind.MORPHE to "assets/jvm/upm-patcher-core.jar",
            PatcherRuntimeKind.REVANCED_V22 to "assets/jvm/revanced22-patcher-core.jar",
        )) {
            fun validate(file: File, active: File?) = validateRuntimePluginPayload(kind, file, emptyList(), null, active)
            withApk(archive(dex)) { art ->
                validate(art, art)
                assertThrows(IllegalArgumentException::class.java) { validate(art, null) }
                withApk(archive(dex)) { next -> validate(next, art) }
                withApk(archive(dex, host to byteArrayOf(1))) { both ->
                    validate(both, art)
                    assertThrows(IllegalArgumentException::class.java) { validate(art, both) }
                }
                for (broken in listOf(archive(dex, host to byteArrayOf()), archive("classes.dex" to byteArrayOf()))) {
                    withApk(broken) { candidate ->
                        assertThrows(IllegalArgumentException::class.java) { validate(candidate, art) }
                    }
                }
            }
        }
    }

    @Test fun truncatedCustomRuntimeCanBeRepairedButNotInstalledAsAReplacement() {
        val art = archive("classes.dex" to byteArrayOf(1))
        withApk(art.copyOf(art.size / 2)) { truncated ->
            withApk(art) { valid ->
                validateRuntimePluginPayload(PatcherRuntimeKind.MORPHE, valid, emptyList(), null, truncated)
                assertThrows(java.util.zip.ZipException::class.java) {
                    validateRuntimePluginPayload(PatcherRuntimeKind.MORPHE, truncated, emptyList(), null, valid)
                }
            }
        }
    }

    private fun validateCustomV21(candidate: File, active: File = candidate) =
        validateRuntimePluginPayload(PatcherRuntimeKind.REVANCED_V21, candidate, emptyList(), null, active)

    @Test fun onlyCustomV21CanImportReloadAndReplaceAnApkWithADexJarInsteadOfRootDex() {
        val dex = "classes.dex" to v21FixtureDex()
        val jar = "assets/main.jar" to archive("META-INF/MANIFEST.MF" to byteArrayOf(1), dex)
        withApk(archive(jar)) { apk ->
            validateCustomV21(apk, File(apk.parentFile, "${apk.name}.missing"))
            validateCustomV21(apk)
            withApk(archive(jar)) { next -> validateCustomV21(next, apk) }
            withApk(archive(jar.first to archive(dex, "classes2.dex" to dex.second))) { multidex ->
                validateCustomV21(multidex, apk)
            }
            for (kind in listOf(PatcherRuntimeKind.REVANCED_V22, PatcherRuntimeKind.MORPHE, PatcherRuntimeKind.RESEAM)) {
                val error = assertThrows(IllegalArgumentException::class.java) {
                    validateRuntimePluginPayload(kind, apk, emptyList(), null, apk)
                }
                assertTrue(error.message!!.contains("classes.dex"))
            }
        }
        val host = "assets/jvm/revanced21-patcher-core.jar" to byteArrayOf(2)
        val legacy = "assets/runtimes/revanced-legacy-runtime.jar" to
            archive(dex, "assets/jvm/revanced-legacy-patcher-core.jar" to byteArrayOf(3))
        withApk(archive(jar, host, legacy)) { catalog ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                validateRuntimePluginPayload(PatcherRuntimeKind.REVANCED_V21, catalog, emptyList(), null)
            }
            assertTrue(error.message!!.contains("classes.dex"))
        }
    }

    @Test fun customV21MustValidateTheClasspathTheLoaderActuallySelects() {
        val dex = v21FixtureDex()
        val main = "assets/main.jar"
        val jar = archive("classes.dex" to dex)
        withApk(archive(main to jar)) { active ->
            for (invalid in listOf(byteArrayOf(), dex, archive(), archive("main/classes.dex" to dex),
                archive("classes2.dex" to dex), archive("classes.dex/" to byteArrayOf()),
                archive("classes.dex" to byteArrayOf()), archive("classes.dex" to ByteArray(dex.size)),
                archive("classes.dex" to dex, "classes2.dex" to byteArrayOf(1)),
                archive("classes.dex" to dex.copyOf().apply { this[lastIndex] = 1 }), jar.copyOf(jar.size - 10))) {
                withApk(archive(main to invalid)) { broken ->
                    assertThrows(IllegalArgumentException::class.java) { validateCustomV21(broken) }
                    assertThrows(IllegalArgumentException::class.java) { validateCustomV21(broken, active) }
                }
            }
            for (shadow in listOf("classes.dex" to byteArrayOf(), "classes2.dex" to dex, "classes-other.dex" to dex)) {
                withApk(archive(main to jar, shadow)) { apk ->
                    assertThrows(IllegalArgumentException::class.java) { validateCustomV21(apk, active) }
                }
            }
            withApk(archive("classes.dex" to dex, main to byteArrayOf())) { direct ->
                validateCustomV21(direct, active)
                validateCustomV21(active, direct)
            }
        }
    }

    @Test fun artOnlyV21LoadsLegacyDexFromTheSelectedJarWithoutAnOuterCopy() {
        val dex = "classes.dex" to v21FixtureDex()
        val main = "assets/main.jar"
        val legacy = "assets/runtimes/revanced-legacy-runtime.jar"
        val host = "assets/jvm/revanced-legacy-patcher-core.jar"
        val art = archive(dex)
        val jvm = archive(dex, host to byteArrayOf(2))
        fun plugin(bytes: ByteArray) = archive(main to archive(dex, legacy to bytes))
        withApk(plugin(art)) { active ->
            validateCustomV21(active, File(active.parentFile, "${active.name}.missing"))
            validateCustomV21(active)
            withApk(plugin(art)) { next -> validateCustomV21(next, active) }
            withApk(archive(dex, legacy to art)) { direct ->
                validateCustomV21(active, direct)
                validateCustomV21(direct, active)
            }
            withApk(archive(dex, legacy to jvm)) { installed ->
                assertThrows(IllegalArgumentException::class.java) { validateCustomV21(active, installed) }
            }
            for (broken in listOf(archive(main to archive(dex)), plugin(archive()),
                plugin(archive("classes.dex" to byteArrayOf(1))), plugin(art.copyOf(art.size - 10)),
                plugin(archive(dex, host to byteArrayOf())), plugin(jvm),
                archive(main to archive(dex, legacy to art), legacy to jvm),
                archive(main to archive(dex, legacy to jvm, "assets/jvm/revanced21-patcher-core.jar" to byteArrayOf(1))))) {
                withApk(broken) { next ->
                    assertThrows(IllegalArgumentException::class.java) { validateCustomV21(next, active) }
                }
            }
        }
    }

    @Test fun customV21DexJarReplacementsMustRetainJvmAndLegacySupport() {
        val dex = "classes.dex" to v21FixtureDex()
        val main = "assets/main.jar"
        val host = "assets/jvm/revanced21-patcher-core.jar" to byteArrayOf(1)
        val legacy = "assets/runtimes/revanced-legacy-runtime.jar" to
            archive(dex, "assets/jvm/revanced-legacy-patcher-core.jar" to byteArrayOf(2))
        withApk(archive(main to archive(dex, host))) { jvm ->
            validateCustomV21(jvm)
            withApk(archive(dex, host)) { direct ->
                validateCustomV21(jvm, direct)
                validateCustomV21(direct, jvm)
            }
            for (candidate in listOf(archive(dex), archive(main to archive(dex)), archive(main to archive(dex), host),
                archive(main to archive(dex, host.first to byteArrayOf())), archive(main to archive(dex, host), legacy))) {
                withApk(candidate) { broken ->
                    assertThrows(IllegalArgumentException::class.java) { validateCustomV21(broken, jvm) }
                }
            }
            withApk(archive(main to archive(dex, host, legacy), legacy)) { full ->
                validateCustomV21(full, jvm)
                assertThrows(IllegalArgumentException::class.java) { validateCustomV21(jvm, full) }
            }
        }
    }

    @Test fun customV21DslDoesNotRequireLegacyButCannotLoseInstalledCapabilities() {
        val dex = "classes.dex" to byteArrayOf(1)
        val host = "assets/jvm/revanced21-patcher-core.jar" to byteArrayOf(2)
        val legacyHost = "assets/jvm/revanced-legacy-patcher-core.jar" to byteArrayOf(3)
        val legacy = "assets/runtimes/revanced-legacy-runtime.jar" to archive(dex, legacyHost)
        fun validate(file: File, active: File) = validateRuntimePluginPayload(
            PatcherRuntimeKind.REVANCED_V21, file, emptyList(), "x86_64", customArchive = active
        )
        withApk(archive(dex, host)) { dsl ->
            validate(dsl, dsl)
            withApk(archive(dex, host)) { next -> validate(next, dsl) }
            withApk(archive(dex)) { art ->
                validate(art, art)
                validate(dsl, art)
                assertThrows(IllegalArgumentException::class.java) { validate(art, dsl) }
            }
            withApk(archive(dex, host, legacy)) { full ->
                validate(full, dsl)
                assertThrows(IllegalArgumentException::class.java) { validate(dsl, full) }
            }
            for (broken in listOf(byteArrayOf(), byteArrayOf(1, 2), archive(legacyHost), archive(dex))) {
                withApk(archive(dex, host, legacy.first to broken)) { candidate ->
                    assertThrows(IllegalArgumentException::class.java) { validate(candidate, dsl) }
                }
            }
        }
        withApk(archive(dex, legacy)) { installed ->
            withApk(archive(dex, legacy.first to archive(dex))) { next ->
                assertThrows(IllegalArgumentException::class.java) { validate(next, installed) }
            }
        }
    }

    @Test fun customArtOnlyV21StillRequiresLegacyDexAndRejectsAnEmptyNestedHost() {
        val dex = "classes.dex" to byteArrayOf(1)
        val legacy = "assets/runtimes/revanced-legacy-runtime.jar"
        val host = "assets/jvm/revanced-legacy-patcher-core.jar"
        fun validate(file: File) = validateRuntimePluginPayload(PatcherRuntimeKind.REVANCED_V21,
            file, emptyList(), null, customArchive = file)
        withApk(archive(dex, legacy to archive(dex))) { validate(it) }
        for (broken in listOf(archive(), archive(dex, host to byteArrayOf()))) {
            withApk(archive(dex, legacy to broken)) {
                assertThrows(IllegalArgumentException::class.java) { validate(it) }
            }
        }
    }

    @Test fun emptyHostAndWrongNativeAbiAreRejected() {
        withApk(archive("classes.dex" to byteArrayOf(1),
            "assets/jvm/upm-patcher-core.jar" to byteArrayOf())) {
            assertThrows(IllegalArgumentException::class.java) {
                validateRuntimePluginPayload(PatcherRuntimeKind.MORPHE, it, emptyList(), jvmAbi = null)
            }
        }
        withApk(archive("classes.dex" to byteArrayOf(1),
            "lib/arm64-v8a/libreseam-sdk-native.so" to byteArrayOf(2))) {
            assertThrows(IllegalArgumentException::class.java) {
                validateRuntimePluginPayload(PatcherRuntimeKind.RESEAM, it, listOf("x86_64"), jvmAbi = "x86_64")
            }
        }
    }

    @Test fun sharedSupportMustMatchTheLauncherReleaseAndProcessAbi() {
        val tools = "assets/jvm/tools-patcher-core.jar" to byteArrayOf(1)
        val modules = "assets/jvm/modules.xz" to byteArrayOf(1)
        val image = "assets/$SHARED_JVM_IMAGE_DIRECTORY/arm64-v8a.zip.xz"
        for (candidate in listOf("assets/jvm/bionic-jdk-25.0.5.1-1/arm64-v8a.zip.xz" to byteArrayOf(1),
            "assets/jvm/bionic-jdk-25.0.5.1-2/arm64-v8a.zip.xz" to byteArrayOf(1),
            "assets/$SHARED_JVM_IMAGE_DIRECTORY/x86_64.zip.xz" to byteArrayOf(1), image to byteArrayOf())) {
            withApk(archive(tools, modules, candidate)) { apk ->
                val error = assertThrows(IllegalArgumentException::class.java) {
                    validateRuntimePluginPayload(PatcherRuntimeKind.SHARED_SUPPORT, apk, listOf("arm64-v8a"), jvmAbi = "arm64-v8a")
                }
                assertTrue(error.message!!.contains(image))
                validateRuntimePluginPayload(PatcherRuntimeKind.SHARED_SUPPORT, apk, listOf("x86", "armeabi-v7a"), sharedJvmAbi(File("/lib/x86")))
            }
        }
        withApk(archive(tools, modules, image to byteArrayOf(1))) {
            validateRuntimePluginPayload(PatcherRuntimeKind.SHARED_SUPPORT, it, listOf("arm64-v8a"), jvmAbi = "arm64-v8a")
        }
    }

    @Test fun nonBaseAbiCannotUseAnUnmodifiedArm64ModuleImage() {
        for (abi in listOf("armeabi-v7a", "x86_64")) {
            val delta = "assets/jvm/$abi.modules.delta.xz"
            val required = listOf("assets/jvm/tools-patcher-core.jar", "assets/jvm/modules.xz",
                "assets/$SHARED_JVM_IMAGE_DIRECTORY/$abi.zip.xz").map { it to byteArrayOf(1) }
            for (bytes in listOf(null, byteArrayOf(), byteArrayOf(1))) {
                withApk(archive(*(required + listOfNotNull(bytes?.let { delta to it })).toTypedArray())) { apk ->
                    fun validate() = validateRuntimePluginPayload(PatcherRuntimeKind.SHARED_SUPPORT, apk, listOf(abi), abi)
                    if (bytes == null || bytes.isEmpty()) {
                        assertTrue(assertThrows(IllegalArgumentException::class.java) { validate() }.message!!.contains(delta))
                    } else validate()
                }
            }
        }
    }

    @Test fun advertisedNativeBridgeAbiDoesNotSelectTheWrongJvmImage() {
        val tools = "assets/jvm/tools-patcher-core.jar" to byteArrayOf(1)
        val modules = "assets/jvm/modules.xz" to byteArrayOf(1)
        val advertised = listOf("x86_64", "arm64-v8a")
        withApk(archive(tools, modules, "assets/$SHARED_JVM_IMAGE_DIRECTORY/x86_64.zip.xz" to byteArrayOf(1),
            "assets/jvm/x86_64.modules.delta.xz" to byteArrayOf(1))) { apk ->
            fun validate(instructionSet: String) = validateRuntimePluginPayload(PatcherRuntimeKind.SHARED_SUPPORT,
                apk, advertised, sharedJvmAbi(File("/lib/$instructionSet")))
            validate("x86_64")
            val missing = assertThrows(IllegalArgumentException::class.java) { validate("arm64") }
            assertTrue(missing.message!!.contains("/arm64-v8a.zip.xz"))
        }
    }

    @Test fun actualBuiltPluginsPassTheSameChecksAsImports() {
        val root = System.getenv("RUNTIME_APK_ROOT")
        assumeNotNull(root)
        val modules = mapOf(
            PatcherRuntimeKind.MORPHE to "morphe-runtime/morphe-plugin.apk",
            PatcherRuntimeKind.RESEAM to "reseam-runtime/reseam-runtime.apk",
            PatcherRuntimeKind.REVANCED_V21 to "revanced.v21-runtime-plugin/revanced.v21-plugin.apk",
            PatcherRuntimeKind.REVANCED_V22 to "revanced.v22-runtime-plugin/revanced.v22-plugin.apk",
            PatcherRuntimeKind.SHARED_SUPPORT to "shared-support/shared-support-plugin.apk"
        )
        modules.forEach { (kind, path) ->
            val apk = File(root!!, path.substringBefore('/') + "/build/outputs/apk/release/" + path.substringAfter('/'))
            assertTrue("Missing fixture APK: $apk", apk.isFile)
            validateRuntimePluginPayload(kind, apk, listOf("x86_64", "arm64-v8a", "armeabi-v7a"), jvmAbi = "x86_64")
        }
        System.getenv("RUNTIME_V21_RELEASE_APK")?.let {
            validateRuntimePluginPayload(PatcherRuntimeKind.REVANCED_V21, File(it), listOf("x86_64"), jvmAbi = "x86_64")
        }
    }
}
