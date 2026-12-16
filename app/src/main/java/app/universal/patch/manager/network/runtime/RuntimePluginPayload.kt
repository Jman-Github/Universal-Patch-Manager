package app.universal.patch.manager.network.runtime

import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Adler32
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipException

// A launcher and an image from different OpenJDK releases are not interchangeable.
internal const val SHARED_JVM_IMAGE_DIRECTORY = "jvm/bionic-jdk-25.0.5.1-3"

// Since protocol 2 the arm64 module image ships whole; each other JVM needs its own delta.
internal fun sharedJvmModuleDeltaAsset(abi: String): String? =
    if (abi == "arm64-v8a") null else "jvm/$abi.modules.delta.xz"

internal fun sharedJvmImageAssets(abi: String): List<String> =
    listOfNotNull("$SHARED_JVM_IMAGE_DIRECTORY/$abi.zip.xz", sharedJvmModuleDeltaAsset(abi))

private const val V21_DEX_JAR = "assets/main.jar"
private const val MAX_V21_ENTRY_BYTES = 512L * 1024 * 1024
private val v21DexName = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")
private val dexMagic = Regex("dex\\n[0-9]{3}\\x00")

// Match Revanced21RuntimeAssets.hasDexEntry, including empty or secondary DEX entries.
// In those cases the loader selects the APK and never opens the fallback JAR.
private fun ZipFile.usesV21DexJar() = getEntry(V21_DEX_JAR) != null && entries().asSequence().none {
    it.name.startsWith("classes") && it.name.endsWith(".dex")
}

// ZipFile checks the central directory, but an entry may still be truncated or have a bad CRC.
private inline fun ZipFile.readV21Entry(entry: ZipEntry, consume: (ByteArray, Int) -> Unit) {
    require(!entry.isDirectory && entry.size in 1L..MAX_V21_ENTRY_BYTES) { "Invalid v21 payload: ${entry.name}" }
    val crc = CRC32()
    var size = 0L
    getInputStream(entry).use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            require(size <= entry.size) { "Oversized v21 payload: ${entry.name}" }
            crc.update(buffer, 0, count)
            consume(buffer, count)
        }
    }
    require(size == entry.size && crc.value == entry.crc) { "Corrupt v21 payload: ${entry.name}" }
}

private fun ZipFile.validateV21Dex(dex: ZipEntry, path: String) {
    val header = ByteArray(44)
    val checksum = Adler32()
    var offset = 0
    readV21Entry(dex) { buffer, count ->
        if (offset < header.size) buffer.copyInto(header, offset, 0, minOf(count, header.size - offset))
        // DEX checksums cover everything after the eight-byte magic and four-byte checksum.
        val start = (12 - offset).coerceIn(0, count)
        checksum.update(buffer, start, count - start)
        offset += count
    }
    val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    require(dex.size >= 112 && dexMagic.matches(header.decodeToString(0, 8)) &&
        fields.getInt(32).toLong() == dex.size && fields.getInt(36).toLong() in 112L..dex.size &&
        fields.getInt(40) == 0x12345678 && fields.getInt(8) == checksum.value.toInt()) {
        "Invalid ${dex.name} inside $path"
    }
}

private inline fun File.withRuntimeClassPath(customV21: Boolean, block: (ZipFile, ZipFile) -> Unit) {
    ZipFile(this).use { apk ->
        if (!customV21 || !apk.usesV21DexJar()) return block(apk, apk)
        apk.withV21DexJar(V21_DEX_JAR) { jar -> block(apk, jar) }
    }
}

private inline fun ZipFile.withV21DexJar(path: String, block: (ZipFile) -> Unit) {
    // ZipInputStream alone would accept a JAR cut off before its central directory.
    val temporary = File.createTempFile("upm-v21-", ".jar")
    try {
        val archive = requireNotNull(entries().asSequence().singleOrNull { it.name == path }) {
            "ReVanced v21 needs a single $path"
        }
        temporary.outputStream().use { output ->
            readV21Entry(archive) { buffer, count -> output.write(buffer, 0, count) }
        }
        ZipFile(temporary).use { jar ->
            val dexNames = mutableSetOf<String>()
            for (entry in jar.entries().asSequence()) {
                if (!v21DexName.matches(entry.name)) continue
                require(dexNames.add(entry.name)) { "Duplicate ${entry.name} inside $path" }
                jar.validateV21Dex(entry, path)
            }
            require("classes.dex" in dexNames) { "Missing classes.dex inside $path" }
            block(jar)
        }
    } catch (error: ZipException) {
        throw IllegalArgumentException("Invalid ReVanced v21 $path", error)
    } catch (error: EOFException) {
        throw IllegalArgumentException("Truncated ReVanced v21 $path", error)
    } finally {
        temporary.delete()
    }
}

// Only the old archive can be corrupt during repair. Never suppress errors opening the candidate.
private fun File.hasInstalledPayload(path: String, nestedPath: String? = null): Boolean = try {
    ZipFile(this).use { zip ->
        if (path == V21_DEX_JAR && !zip.usesV21DexJar()) return@use false
        val entry = zip.getEntry(path) ?: return@use false
        if (nestedPath == null) return@use true
        ZipInputStream(zip.getInputStream(entry).buffered()).use { nested ->
            generateSequence { nested.nextEntry }.any { it.name == nestedPath }
        }
    }
} catch (_: ZipException) {
    false
} catch (_: EOFException) {
    false
}

/** The v21 legacy JVM host is nested in its legacy runtime archive, not the APK root. */
fun validateRuntimePluginPayload(
    kind: PatcherRuntimeKind, file: File, processAbis: List<String>, jvmAbi: String?,
    customArchive: File? = null,
) {
    val customV21 = customArchive != null && kind == PatcherRuntimeKind.REVANCED_V21
    file.withRuntimeClassPath(customV21) { apk, zip ->
        val engineHost = when (kind) {
            PatcherRuntimeKind.MORPHE -> "assets/jvm/upm-patcher-core.jar"
            PatcherRuntimeKind.REVANCED_V21 -> "assets/jvm/revanced21-patcher-core.jar"
            PatcherRuntimeKind.REVANCED_V22 -> "assets/jvm/revanced22-patcher-core.jar"
            PatcherRuntimeKind.RESEAM, PatcherRuntimeKind.SHARED_SUPPORT -> null
        }
        // A custom engine can support ART alone or v21 DSL without legacy patches. Validate
        // every advertised capability and never let a staged update silently remove one.
        val installed = customArchive?.takeIf { it != file && it.exists() }
        fun requiredPayload(path: String) = customArchive == null || zip.getEntry(path) != null ||
            (apk !== zip && apk.getEntry(path) != null) || installed?.hasInstalledPayload(path) == true ||
            customV21 && installed?.hasInstalledPayload(V21_DEX_JAR, path) == true
        val artOnly = engineHost != null && !requiredPayload(engineHost)
        val legacyArchive = "assets/runtimes/revanced-legacy-runtime.jar"
        val checkLegacy = kind == PatcherRuntimeKind.REVANCED_V21 && requiredPayload(legacyArchive)
        val required = buildList {
            if (kind == PatcherRuntimeKind.SHARED_SUPPORT) {
                add("assets/jvm/tools-patcher-core.jar")
                add("assets/jvm/modules.xz")
            } else {
                add("classes.dex")
                if (engineHost != null && !artOnly) add(engineHost)
                if (checkLegacy) add(legacyArchive)
            }
        }
        val missing = required.filter { path ->
            zip.getEntry(path)?.let { !it.isDirectory && it.size > 0 } != true
        }
        require(missing.isEmpty()) {
            "${kind.displayName} runtime is missing required payloads: ${missing.joinToString()}"
        }
        if (kind == PatcherRuntimeKind.SHARED_SUPPORT) {
            // Devices without a bundled JVM may still use the plugin for ART tools.
            if (jvmAbi != null) {
                for (asset in sharedJvmImageAssets(jvmAbi)) {
                    require((zip.getEntry("assets/$asset")?.size ?: 0L) > 0L) {
                        "Shared Support does not match this manager's JVM: missing or empty assets/$asset"
                    }
                }
            }
        }
        if (checkLegacy) {
            val legacyHost = "assets/jvm/revanced-legacy-patcher-core.jar"
            val requiresHost = !artOnly || installed?.hasInstalledPayload(legacyArchive, legacyHost) == true
            // ART reads the selected classpath. Only the legacy JVM launcher needs a copy in the APK.
            if (apk !== zip) {
                val outer = apk.getEntry(legacyArchive)
                val inner = requireNotNull(zip.getEntry(legacyArchive))
                zip.withV21DexJar(legacyArchive) { legacy ->
                    val host = legacy.getEntry(legacyHost)
                    if (requiresHost || host != null) {
                        require(host != null && !host.isDirectory && host.size > 0) {
                            "ReVanced v21 needs a nonempty $legacyHost inside $legacyArchive"
                        }
                    }
                    if (outer != null || host != null) {
                        require(outer != null && outer.size == inner.size && outer.crc == inner.crc) {
                            "ReVanced v21 needs the same $legacyArchive in the APK and $V21_DEX_JAR"
                        }
                    }
                }
                return@withRuntimeClassPath
            }
            val missingLegacy = linkedSetOf("classes.dex", legacyHost)
            var hasLegacyHost = false
            try {
                ZipInputStream(zip.getInputStream(zip.getEntry(legacyArchive)).buffered()).use { nested ->
                    while (missingLegacy.isNotEmpty()) {
                        val entry = nested.nextEntry ?: break
                        if (entry.name == legacyHost) hasLegacyHost = true
                        // Streamed entries may not have a known size until they have been read.
                        if (entry.name in missingLegacy && !entry.isDirectory && nested.read() != -1) {
                            missingLegacy.remove(entry.name)
                        }
                    }
                }
            } catch (error: ZipException) {
                throw IllegalArgumentException("Invalid ReVanced v21 legacy archive: $legacyArchive", error)
            }
            if (!requiresHost && !hasLegacyHost) {
                missingLegacy.remove(legacyHost)
            }
            require(missingLegacy.isEmpty()) {
                "ReVanced v21 legacy runtime is missing nonempty payloads inside $legacyArchive: " + missingLegacy.joinToString()
            }
        }
        if (kind == PatcherRuntimeKind.RESEAM) {
            require(processAbis.any { zip.getEntry("lib/$it/libreseam-sdk-native.so")?.size?.let { size -> size > 0 } == true }) {
                "Reseam has no native library for this process"
            }
        }
    }
}
