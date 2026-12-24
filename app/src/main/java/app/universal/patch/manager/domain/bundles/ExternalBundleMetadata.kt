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
    // Keep the original serialized key for all legacy Discovery endpoint forms.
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
    internal const val FILE_NAME = "external_bundle.json"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // Bundle loading already reads this file. Profile resolution must not do I/O or wait on a writer.
    private val migrations = ConcurrentHashMap<File, NumericDiscoveryMigration>()

    // A missing sidecar can mean either first publication or an endpoint edit.
    // Invalidate every live writer for that directory when the endpoint is cleared.
    private val owners = mutableMapOf<File, Any>()

    @Synchronized
    internal fun owner(directory: File): Any = owners.getOrPut(directory) { Any() }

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
        if (apiHost != ExternalBundlesEndpoints.REGISTRY_HOST) return@takeIf false
        // Rebuild from the recorded target. A missing or unrelated snapshot would otherwise
        // fall back to GitHub for a v1/v2 path and appear to confirm that repository.
        val target = registryBundleIconSource(it.registryEndpoint) ?: return@takeIf false
        val expected = discoveryRegistryMigration(legacy, target.sourceUrl, isPrerelease = isPrerelease)
        if (expected?.endpoint != it.registryEndpoint) return@takeIf false
        // A v1/v2 path records the original channel but not the host. Keep the verified
        // target across channel changes. Profiles still require the full live endpoint.
        val retainedPath = preservePathOrigin && legacy.repositoryPath != null
        // Without a registry release, the named endpoint above proves the target
        // channel. The sidecar still describes the old artifact, not that target.
        val unresolvedRelease = bundleId == 0 && legacy.bundleId == null
        if (!retainedPath && !unresolvedRelease && target.prerelease != isPrerelease) return@takeIf false
        // Only compare aliases after verifying the exact migration endpoint above.
        sameDiscoveryRepository(sourceUrl, target.sourceUrl)
    }

    // A pinned legacy GraphQL source can stay a JsonPatchBundle while keeping its
    // Discovery sidecar. Accept only a sidecar whose provenance and migration still
    // connect to this exact source UID and endpoint.
    internal fun retainsLegacySelection(
        directory: File,
        uid: Int,
        endpoint: String,
        saved: ExternalBundleMetadata?
    ): Boolean {
        if (saved == null) return false
        val migration = saved.numericMigration
        if (migration != null) {
            if (migration.uid != uid) return false
            if (saved.validMigration(migration, preservePathOrigin = true) == null) return false
            val legacy = legacyDiscoveryEndpoint(migration.legacyEndpoint) ?: return false
            if (endpoint != migration.legacyEndpoint && endpoint != migration.registryEndpoint) return false
            return matchesMigration(directory, uid, migration.legacyEndpoint, migration.registryEndpoint)
        }
        val legacy = legacyDiscoveryEndpoint(endpoint) ?: return false
        val host = saved.apiHost?.trim()?.takeIf { it.isNotEmpty() }
        if (host != null && !host.equals(ExternalBundlesEndpoints.REGISTRY_HOST, true) &&
            !host.equals(legacy.host, true)) return false
        val repository = legacy.sourceUrl
        if (repository != null) {
            if (!sameDiscoveryRepository(saved.sourceUrl, repository)) return false
        } else {
            val bundleId = legacy.bundleId ?: return false
            if (saved.bundleId != 0 && saved.bundleId != bundleId) return false
            if (numericDiscoverySource(saved.sourceUrl, saved.ownerName, saved.repoName) == null) return false
        }
        if (legacy.prerelease != null && saved.isPrerelease != legacy.prerelease) return false
        return true
    }

    @Synchronized
    fun read(directory: File): ExternalBundleMetadata? {
        val file = directory.resolve(FILE_NAME)
        val text = if (file.exists()) runCatching { file.readText() }.getOrNull() else null
        val metadata = text?.let { runCatching { json.decodeFromString<ExternalBundleMetadata>(it) }.getOrNull() }
        // An offline migration has an origin but no release. Keep it in the same atomic
        // file so selection rollback and endpoint edits cover both representations.
        val migration = if (metadata != null) metadata.validMigration(metadata.numericMigration, preservePathOrigin = true)
        else text?.let { runCatching { Json.decodeFromString<NumericDiscoveryMigration>(it) }.getOrNull() }
            ?.takeIf { it.isNamedMigration() }
        remember(directory, migration)
        return if (metadata?.numericMigration == migration) metadata else metadata?.copy(numericMigration = migration)
    }

    // Icons can finish independently of release lookup. Compare the rest of the
    // sidecar under the writer lock and keep any newer icon fields on success.
    internal fun sameSelection(a: ExternalBundleMetadata?, b: ExternalBundleMetadata?): Boolean =
        a?.copy(iconUrl = b?.iconUrl, ownerAvatarUrl = b?.ownerAvatarUrl) == b

    internal fun mergeIcons(
        value: ExternalBundleMetadata, expected: ExternalBundleMetadata?, current: ExternalBundleMetadata?
    ) = if (current == null) value else value.copy(
        iconUrl = if (current.iconUrl != expected?.iconUrl) current.iconUrl else value.iconUrl,
        ownerAvatarUrl = if (current.ownerAvatarUrl != expected?.ownerAvatarUrl) current.ownerAvatarUrl else value.ownerAvatarUrl
    )

    @Synchronized
    internal fun updateIcons(
        directory: File, expected: ExternalBundleMetadata, iconUrl: String?, ownerAvatarUrl: String?
    ) {
        // The lookup can span migration, a new release or removal. Never restore its old sidecar.
        if (read(directory) != expected) return
        write(directory, expected.copy(
            iconUrl = iconUrl?.trim()?.takeIf(String::isNotBlank) ?: expected.iconUrl?.trim()?.takeIf(String::isNotBlank),
            ownerAvatarUrl = ownerAvatarUrl?.trim()?.takeIf(String::isNotBlank) ?: expected.ownerAvatarUrl?.trim()?.takeIf(String::isNotBlank)
        ))
    }

    private fun NumericDiscoveryMigration.isNamedMigration(): Boolean =
        legacyDiscoveryEndpoint(legacyEndpoint)?.let { discoveryRegistryMigration(it) }?.endpoint == registryEndpoint

    @Synchronized
    internal fun writeMigration(
        directory: File, metadata: ExternalBundleMetadata?, uid: Int, legacyEndpoint: String, registryEndpoint: String
    ) {
        val migration = NumericDiscoveryMigration(uid, legacyEndpoint, registryEndpoint)
        if (metadata == null) {
            require(migration.isNamedMigration()) { "Discovery migration needs a verified named endpoint" }
        } else require(metadata.validMigration(migration) != null) { "Discovery migration does not match registry metadata" }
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

    private fun persist(directory: File, metadata: ExternalBundleMetadata?, migration: NumericDiscoveryMigration?) {
        val file = directory.resolve(FILE_NAME)
        val temporary = File.createTempFile("external-bundle-", ".tmp", directory)
        try {
            val contents = if (metadata == null) json.encodeToString(requireNotNull(migration))
                else json.encodeToString(metadata.copy(numericMigration = migration))
            temporary.writeText(contents)
            Files.move(temporary.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            remember(directory, migration)
        } finally {
            temporary.delete()
        }
    }

    @Synchronized
    fun clear(directory: File) {
        Files.deleteIfExists(directory.resolve(FILE_NAME).toPath())
        owners.remove(directory)
        migrations.remove(directory)
    }
}
