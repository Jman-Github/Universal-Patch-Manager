package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.patcher.patch.*
import kotlinx.collections.immutable.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** Only app-list previews live here. Execution always uses fresh runtime metadata. */
internal object PatchableAppCache {
    @Serializable private data class Package(val name: String, val versions: Set<String>?,
        val experimental: Set<String>?, val codes: Map<String, Set<Long>>?, val formFactor: String? = null)
    @Serializable private data class Patch(val name: String, val packages: List<Package>?)
    @Serializable private data class Snapshot(
        val schema: Int,
        val stamp: BundleFileStamp,
        val type: String,
        val patches: List<Patch>,
        val version: String? = null,
    )
    private const val SCHEMA = 2
    private val json = Json { ignoreUnknownKeys = true }
    private const val MAX_BYTES = 8 * 1024 * 1024
    private fun file(directory: File) = directory.resolve("patchable-apps.json")

    fun invalidate(directory: File) {
        runCatching { file(directory).delete() }
    }

    private fun readSnapshot(directory: File): Snapshot? = runCatching {
        val target = file(directory)
        if (target.length() !in 1..MAX_BYTES.toLong()) return null
        json.decodeFromString<Snapshot>(target.readText()).takeIf { it.schema == SCHEMA }
    }.getOrNull()

    fun read(
        directory: File,
        stamp: BundleFileStamp,
        uid: Int,
        name: String,
        enabled: Boolean,
    ): PatchBundleInfo.Global? = runCatching {
        val saved = readSnapshot(directory)?.takeIf { it.stamp == stamp } ?: return null
        PatchBundleInfo.Global(name, saved.version, uid, PatchBundleType.valueOf(saved.type), enabled,
            saved.patches.map { patch ->
                PatchInfo(patch.name, null, false, patch.packages?.map {
                    CompatiblePackage(it.name, it.versions?.toImmutableSet(), it.experimental?.toImmutableSet(),
                        it.codes?.mapValues { (_, codes) -> codes.toImmutableSet() }?.toImmutableMap(), it.formFactor)
                }?.toImmutableList(), null)
            })
    }.getOrNull()

    fun write(directory: File, stamp: BundleFileStamp, info: PatchBundleInfo.Global) {
        runCatching {
            val patches = info.patches.map { patch ->
                Patch(patch.name, patch.compatiblePackages?.map {
                    Package(it.packageName, it.versions, it.experimentalVersions, it.versionCodes, it.formFactor)
                })
            }
            val snapshot = Snapshot(SCHEMA, stamp, info.bundleType.name, patches, info.version)
            if (readSnapshot(directory) != snapshot) {
                writeBundleCacheFile(file(directory), json.encodeToString(snapshot), MAX_BYTES)
            }
        }
    }
}
