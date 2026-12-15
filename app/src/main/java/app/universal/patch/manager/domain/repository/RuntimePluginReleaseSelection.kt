package app.universal.patch.manager.domain.repository

import app.universal.patch.manager.network.dto.GitHubAsset
import app.universal.patch.manager.network.dto.GitHubRelease

/** Newest first across all pages. Keep only the best stable or prerelease asset per selector. */
internal class RuntimePluginAssetSelection(private val selector: (GitHubAsset) -> String?) {
    private val stable = linkedMapOf<String, Pair<GitHubRelease, GitHubAsset>>()
    private val preview = linkedMapOf<String, Pair<GitHubRelease, GitHubAsset>>()

    fun add(release: GitHubRelease) {
        if (release.draft) return
        for (asset in release.assets) {
            val key = selector(asset) ?: continue
            if (key in stable) continue
            if (release.prerelease) preview.putIfAbsent(key, release to asset) else {
                stable[key] = release to asset
                preview.remove(key)
            }
        }
    }

    fun assets() = stable.values + preview.values
}

// Manager APKs share releases with runtime plugins; skip both branding generations.
internal fun isRuntimePluginAssetName(name: String): Boolean =
    name.endsWith(".apk", ignoreCase = true) &&
        !name.equals("reseam-plugin.apk", ignoreCase = true) &&
        !name.contains("universal-revanced-manager", ignoreCase = true) &&
        !name.contains("universal-patch-manager", ignoreCase = true)
