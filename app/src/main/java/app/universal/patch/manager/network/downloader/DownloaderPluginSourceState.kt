package app.universal.patch.manager.network.downloader

import kotlinx.serialization.Serializable

@Serializable
data class DownloaderPluginSourceEntry(
    val id: String,
    val repoUrl: String,
    val assetSelector: String,
    val autoUpdate: Boolean = true,
    val latest: Boolean = false,
    val prerelease: Boolean = false,
    val versionKey: String? = null,
    val trustedSignatureHex: String? = null,
    val trustedAsHelperApp: Boolean = false,
    val pendingRestore: PendingDownloaderRestore? = null
)

// A deferred download can check the backup's signer without trusting it to run code.
@Serializable
data class PendingDownloaderRestore(
    val expectedSignatureHex: String? = null,
    val expectHelper: Boolean = false,
    // Kept locally until a release can prove a different filename is a unique rename.
    val approvedFilename: String? = null,
    // Older rows only recorded the filename. Never infer its tag from the requested release.
    val approvedVersionKey: String? = null,
    // A usable local APK keeps its installed key until a sibling is confirmed.
    val requestedVersionKey: String? = null,
    // Set locally after a frozen sibling has been verified in separate storage.
    val retainedSiblingId: String? = null,
    // Settings of the requested selection while a working sibling keeps its own policy.
    val requestedAutoUpdate: Boolean? = null,
    val requestedLatest: Boolean? = null,
    val requestedPrerelease: Boolean? = null
)

data class DownloaderPluginSourceState(
    val entry: DownloaderPluginSourceEntry,
    val name: String,
    val version: String?,
    val repoUrl: String,
    val state: State
) {
    sealed interface State {
        data class Loaded(
            val plugins: List<LoadedDownloaderPlugin>
        ) : State

        data class Untrusted(
            val packageName: String,
            val signature: String,
            val helperApp: Boolean = false
        ) : State

        data class HelperApp(
            val packageName: String,
            val installed: Boolean,
            val installedVersion: String?,
            val installedSignerTrusted: Boolean
        ) : State

        data object Missing : State

        data class Failed(
            val throwable: Throwable
        ) : State
    }
}
