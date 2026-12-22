package app.universal.patch.manager.domain.bundles

import kotlinx.serialization.Serializable
import app.universal.patch.manager.network.dto.ReVancedAsset
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class RepositoryBundleSettings(
    val usePrereleases: Boolean = false,
    val useLatest: Boolean = false,
    val useSpecificVersion: Boolean = false,
    val selectedVersion: ReVancedAsset? = null,
) {
    val releaseChannel: RepositoryBundleReleaseChannel
        get() = when {
            useLatest -> RepositoryBundleReleaseChannel.LATEST
            usePrereleases -> RepositoryBundleReleaseChannel.PRERELEASE
            else -> RepositoryBundleReleaseChannel.RELEASE
        }

    /** Only the original API source used a global channel preference. */
    fun forLegacyOfficialMigration(apiSource: Boolean, legacyPrereleases: Boolean) =
        if (apiSource) copy(usePrereleases = legacyPrereleases, useLatest = false) else this

    fun withVersionSelection(enabled: Boolean, asset: ReVancedAsset? = null) = copy(
        useSpecificVersion = enabled,
        selectedVersion = asset ?: selectedVersion
    )

    fun withImportedSelection(
        prereleases: Boolean?,
        latest: Boolean?,
        pinned: Boolean?,
        selected: ReVancedAsset?
    ): RepositoryBundleSettings {
        val channelSpecified = prereleases != null || latest != null
        return copy(
            usePrereleases = prereleases ?: usePrereleases,
            useLatest = if (channelSpecified) latest == true else useLatest,
            useSpecificVersion = pinned ?: useSpecificVersion,
            selectedVersion = if (pinned != null) selected else selectedVersion
        )
    }

    companion object {
        fun forReleaseChannel(channel: RepositoryBundleReleaseChannel) = RepositoryBundleSettings(
            usePrereleases = channel == RepositoryBundleReleaseChannel.PRERELEASE,
            useLatest = channel == RepositoryBundleReleaseChannel.LATEST,
        )
    }
}

enum class RepositoryBundleReleaseChannel {
    RELEASE,
    PRERELEASE,
    LATEST,
}

object RepositoryBundleSettingsStore {
    internal const val FILE_NAME = "repository_bundle_settings.json"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun read(directory: File): RepositoryBundleSettings = runCatching {
        json.decodeFromString<RepositoryBundleSettings>(directory.resolve(FILE_NAME).readText())
    }.getOrDefault(RepositoryBundleSettings())

    @Synchronized
    fun write(directory: File, settings: RepositoryBundleSettings) {
        directory.resolve(FILE_NAME).writeText(json.encodeToString(settings))
    }

    // Publish settings before replacing the installed archive. Keep the exact
    // previous bytes (including unknown fields) if metadata or verification fails.
    @Synchronized
    internal fun withSelection(directory: File, settings: RepositoryBundleSettings, publish: () -> Unit) {
        val file = directory.resolve(FILE_NAME)
        val previous = if (file.isFile) file.readBytes() else null
        fun replace(bytes: ByteArray) {
            val temporary = File.createTempFile("repository-settings-", ".tmp", directory)
            try {
                temporary.writeBytes(bytes)
                Files.move(temporary.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temporary.delete()
            }
        }
        replace(json.encodeToString(settings).encodeToByteArray())
        try {
            publish()
        } catch (error: Throwable) {
            if (previous == null) Files.deleteIfExists(file.toPath()) else replace(previous)
            throw error
        }
    }

    @Synchronized
    fun clear(directory: File) {
        runCatching { directory.resolve(FILE_NAME).delete() }
    }
}
