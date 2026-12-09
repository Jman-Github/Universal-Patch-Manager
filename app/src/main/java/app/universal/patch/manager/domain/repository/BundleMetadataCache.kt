package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.patcher.host.RuntimeProtocol
import app.universal.patch.manager.patcher.patch.BundleMetadata
import app.universal.patch.manager.patcher.patch.PatchBundleType
import app.universal.patch.manager.patcher.patch.bundleMetadataEntries
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Cached UI metadata. Workers still load patches from the selected archives at execution time. */
internal object BundleMetadataCache {
    @Serializable
    data class RuntimeIdentity(
        val kind: String,
        val id: String,
        val version: String,
        val path: String,
        val size: Long,
        val lastModified: Long,
        val sha256: String,
    )

    @Serializable
    data class Key(
        val sha256: String,
        val managerVersion: Int,
        val androidVersion: Int,
        val language: String,
        val runtimes: List<RuntimeIdentity>,
        val declaredType: String?,
        val revancedPatcher: String,
        val reseamSigner: String?,
    )

    @Serializable
    private data class Snapshot(
        val schema: Int,
        val key: Key,
        val type: String,
        val catalogName: String?,
        val payload: JsonElement,
        val checksum: String,
    )

    private const val SCHEMA = 1
    private const val MAX_BYTES = 16 * 1024 * 1024
    private val json = Json
    private fun file(directory: File) = directory.resolve("patch-metadata.json")

    fun invalidate(directory: File) {
        runCatching { file(directory).delete() }
    }

    fun hasSnapshot(directory: File): Boolean = runCatching {
        file(directory).length() in 1..MAX_BYTES.toLong()
    }.getOrDefault(false)

    fun read(directory: File, key: Key): BundleMetadata? = runCatching {
        val target = file(directory)
        if (target.length() !in 1..MAX_BYTES.toLong()) return null
        val snapshot = json.decodeFromString<Snapshot>(target.readText())
        if (snapshot.schema != SCHEMA || snapshot.key != key) return null
        val type = PatchBundleType.valueOf(snapshot.type)
        if (key.declaredType != null && key.declaredType != snapshot.type) return null
        if (type == PatchBundleType.RESEAM && (key.reseamSigner == null || snapshot.catalogName == null)) return null
        if (checksum(snapshot.payload, type, snapshot.catalogName) != snapshot.checksum) return null
        BundleMetadata(type, bundleMetadataEntries(RuntimeProtocol.decode(snapshot.payload)), snapshot.catalogName)
    }.getOrNull()

    fun write(directory: File, key: Key, metadata: BundleMetadata) {
        if (metadata.type == PatchBundleType.RESEAM && (key.reseamSigner == null || metadata.catalogName == null)) return
        runCatching {
            // RuntimeProtocol preserves numeric types. If a runtime returned a value that
            // cannot round-trip (e.g. a map with non-string keys), keep the live-load path.
            val payload = RuntimeProtocol.encode(metadata.entries)
            if (RuntimeProtocol.decode(payload) != metadata.entries) return
            val snapshot = Snapshot(
                SCHEMA, key, metadata.type.name, metadata.catalogName, payload,
                checksum(payload, metadata.type, metadata.catalogName)
            )
            writeBundleCacheFile(file(directory), json.encodeToString(snapshot), MAX_BYTES)
        }
    }

    private fun checksum(payload: JsonElement, type: PatchBundleType, catalogName: String?): String =
        MessageDigest.getInstance("SHA-256")
            .digest(RuntimeProtocol.encode(listOf(type.name, catalogName, payload)).toString().toByteArray())
            .fold(StringBuilder(64)) { result, byte ->
                val value = byte.toInt() and 0xff
                result.append("0123456789abcdef"[value ushr 4]).append("0123456789abcdef"[value and 15])
            }.toString()
}
