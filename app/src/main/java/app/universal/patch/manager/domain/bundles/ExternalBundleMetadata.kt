package app.universal.patch.manager.domain.bundles

import app.universal.patch.manager.network.api.ExternalBundlesEndpoints
import app.universal.patch.manager.network.dto.ExternalBundleSnapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class NumericDiscoveryMigration(
    val uid: Int,
    val legacyEndpoint: String,
    val registryEndpoint: String
)

@Serializable
data class ExternalBundleMetadata(
    val bundleId: Int,
    val downloadUrl: String,
    val signatureDownloadUrl: String? = null,
    val version: String,
    val createdAt: String? = null,
    val description: String? = null,
    val ownerName: String? = null,
    val repoName: String? = null,
    val isPrerelease: Boolean? = null,
    val iconUrl: String? = null,
    val ownerAvatarUrl: String? = null,
    val sourceUrl: String? = null,
    val apiHost: String? = null,
    val fileHash: String? = null,
    // Keep the original serialized key for both catalog IDs and hostless repository paths.
    val numericMigration: NumericDiscoveryMigration? = null,
    // Only a new Discovery import owns a selection that has never been downloaded.
    val pendingDiscoveryEndpoint: String? = null,
    // Old sidecars have neither field. Only those need the legacy selection heuristic.
    val resolvedFromLookup: Boolean = false
)

/** Use identical persisted metadata for discovery imports and migrated API entries. */
internal fun ExternalBundleSnapshot.toExternalBundleMetadata(
    prerelease: Boolean? = isPrerelease,
    fallbackDownloadUrl: String? = null
) = ExternalBundleMetadata(
    bundleId = bundleId,
    downloadUrl = requireNotNull(downloadUrl?.trim()?.takeIf(String::isNotBlank)
        ?: fallbackDownloadUrl?.trim()?.takeIf(String::isNotBlank)) { "External bundle downloadUrl cannot be null or blank" },
    signatureDownloadUrl = signatureDownloadUrl,
    version = version.ifBlank { "unknown" },
    createdAt = createdAt.takeUnless(String::isBlank),
    description = description,
    ownerName = ownerName.takeIf(String::isNotBlank),
    repoName = repoName.takeIf(String::isNotBlank),
    isPrerelease = prerelease,
    iconUrl = iconUrl?.takeIf(String::isNotBlank),
    ownerAvatarUrl = ownerAvatarUrl?.takeIf(String::isNotBlank),
    sourceUrl = sourceUrl,
    apiHost = apiHost,
    fileHash = fileHash,
    resolvedFromLookup = true
)

object ExternalBundleMetadataStore {
    private const val FILE_NAME = "external_bundle.json"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // Bundle loading already reads this file. Profile resolution must not do I/O or wait on a writer.
    private val migrations = ConcurrentHashMap<File, NumericDiscoveryMigration>()

    internal fun migrationTarget(directory: File, uid: Int, saved: String): String? =
        migrations[directory]?.takeIf { it.uid == uid && it.legacyEndpoint == saved }?.registryEndpoint

    internal fun matchesMigration(directory: File, uid: Int, saved: String, current: String): Boolean =
        migrationTarget(directory, uid, saved) == current

    private fun remember(directory: File, migration: NumericDiscoveryMigration?) {
        if (migration == null) migrations.remove(directory) else migrations[directory] = migration
    }

    private fun ExternalBundleMetadata.validMigration(
        candidate: NumericDiscoveryMigration?, preservePathOrigin: Boolean = false
    ) = candidate?.takeIf {
        val legacy = legacyDiscoveryEndpoint(it.legacyEndpoint) ?: return@takeIf false
        if (apiHost != ExternalBundlesEndpoints.REGISTRY_HOST ||
            (legacy.bundleId == null && legacy.repositoryPath == null)) return@takeIf false
        // Rebuild from the recorded target. A missing or unrelated snapshot would otherwise
        // fall back to GitHub for a v1/v2 path and appear to confirm that repository.
        val target = registryBundleIconSource(it.registryEndpoint) ?: return@takeIf false
        val expected = discoveryRegistryMigration(legacy, target.sourceUrl, isPrerelease = isPrerelease)
        if (expected?.endpoint != it.registryEndpoint) return@takeIf false
        // A v1/v2 path records the original channel but not the host. Keep the verified
        // target across channel changes. Profiles still require the full live endpoint.
        if ((!preservePathOrigin || legacy.repositoryPath == null) && target.prerelease != isPrerelease) {
            return@takeIf false
        }
        // Registry snapshots can canonicalize the scheme, case or .git suffix. Only the
        // metadata comparison accepts these variants, never the saved or live endpoint.
        val source = sourceUrl?.trim()?.trimEnd('/') ?: return@takeIf false
        if (!source.startsWith("https://") && !source.startsWith("http://")) return@takeIf false
        fun repository(url: String) = url.substringAfter("://").removeSuffix(".git")
        repository(source).equals(repository(target.sourceUrl), ignoreCase = true)
    }

    @Synchronized
    fun read(directory: File): ExternalBundleMetadata? {
        val file = directory.resolve(FILE_NAME)
        val metadata = if (!file.exists()) null else runCatching {
            json.decodeFromString<ExternalBundleMetadata>(file.readText())
        }.getOrNull()
        val migration = metadata?.validMigration(metadata.numericMigration, preservePathOrigin = true)
        remember(directory, migration)
        return if (metadata?.numericMigration == migration) metadata else metadata?.copy(numericMigration = migration)
    }

    @Synchronized
    internal fun writeMigration(
        directory: File, metadata: ExternalBundleMetadata, uid: Int, legacyEndpoint: String, registryEndpoint: String
    ) {
        val migration = NumericDiscoveryMigration(uid, legacyEndpoint, registryEndpoint)
        require(metadata.validMigration(migration) != null) { "Discovery migration does not match registry metadata" }
        persist(directory, metadata, migration)
    }

    @Synchronized
    fun write(directory: File, metadata: ExternalBundleMetadata) {
        // Release snapshots replace metadata, including the release ID. A deleted bundle's
        // directory can be reused, so never inherit a migration without its file.
        val cached = migrations[directory]
        val previous = metadata.numericMigration ?: cached
        val migration = previous?.takeIf { directory.resolve(FILE_NAME).isFile }
        persist(directory, metadata, metadata.validMigration(migration, preservePathOrigin = migration == cached))
    }

    private fun persist(directory: File, metadata: ExternalBundleMetadata, migration: NumericDiscoveryMigration?) {
        val file = directory.resolve(FILE_NAME)
        val temporary = File.createTempFile("external-bundle-", ".tmp", directory)
        try {
            temporary.writeText(json.encodeToString(metadata.copy(numericMigration = migration)))
            Files.move(temporary.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            remember(directory, migration)
        } finally {
            temporary.delete()
        }
    }

    @Synchronized
    fun clear(directory: File) {
        migrations.remove(directory)
        runCatching { directory.resolve(FILE_NAME).delete() }
    }
}
