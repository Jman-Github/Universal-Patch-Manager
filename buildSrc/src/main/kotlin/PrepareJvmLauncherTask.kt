/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

// Adapted from https://github.com/MorpheApp/morphe-manager/pull/1565

import org.gradle.api.DefaultTask
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.tukaani.xz.XZInputStream
import javax.inject.Inject

/** Publishes the launcher in the manager APK so Android installs it as executable code. */
@CacheableTask
abstract class PrepareJvmLauncherTask : DefaultTask() {
    @get:Input
    abstract val url: Property<String>

    @get:Input
    abstract val sha256: Property<String>

    @get:Input
    abstract val abi: Property<String>

    @get:Internal
    abstract val downloadCache: DirectoryProperty

    @get:OutputDirectory
    abstract val nativeLibraries: DirectoryProperty

    @get:Inject
    abstract val archives: ArchiveOperations

    @get:Inject
    abstract val fileSystem: FileSystemOperations

    @TaskAction
    fun prepare() {
        val download = downloadPinned(url.get(), sha256.get(), downloadCache.get().asFile, logger)
        val tar = temporaryDir.resolve("openjdk.tar")
        try {
            XZInputStream(download.inputStream().buffered()).use { input ->
                tar.outputStream().buffered().use { input.copyTo(it) }
            }
            val output = nativeLibraries.get().asFile
            fileSystem.sync {
                from(archives.tarTree(tar)) {
                    include("*/bin/java")
                    eachFile { path = "${abi.get()}/libjava_exec.so" }
                    includeEmptyDirs = false
                }
                into(output)
            }
            check(output.resolve("${abi.get()}/libjava_exec.so").length() > 0L) {
                "The OpenJDK archive has no launcher for ${abi.get()}"
            }
        } finally {
            tar.delete()
        }
    }
}
