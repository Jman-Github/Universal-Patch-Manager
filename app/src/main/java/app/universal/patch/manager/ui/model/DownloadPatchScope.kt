package app.universal.patch.manager.ui.model

import android.os.Parcelable
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchBundleInfo.Extensions.selectsPackageRename
import app.universal.patch.manager.patcher.patch.forEditedBuilds
import app.universal.patch.manager.patcher.patch.hasRequiredValue
import app.universal.patch.manager.util.Options
import app.universal.patch.manager.util.PatchSelection
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable

/** A download has no manifest when the picker saves it. Explicit imports have no scope. */
@Parcelize
@Serializable
data class DownloadPatchScope(
    val editedBuilds: Map<Int, Set<String>> = emptyMap(),
    val followsDefaults: Boolean = false,
    val allowUniversal: Boolean = true,
    val limitDefaultsToRequestedBundles: Boolean = false,
) : Parcelable {
    internal inline fun resolve(
        requested: PatchSelection,
        scoped: Map<Int, PatchBundleInfo.Scoped>,
        defaults: () -> PatchSelection,
    ): PatchSelection = resolveForRun(requested, scoped, defaults).selection

    internal inline fun resolveForRun(
        requested: PatchSelection,
        scoped: Map<Int, PatchBundleInfo.Scoped>,
        defaults: () -> PatchSelection,
    ): ResolvedPatchSelection {
        // A default list may include differently named phone and TV patches. Never add
        // unrelated patches just because the catalog changed during the download.
        if (followsDefaults) {
            val active = requested.mapValues { (uid, keys) ->
                keys - scoped[uid]?.otherBuildPatches.orEmpty()
            }.filterValues { it.isNotEmpty() }
            return ResolvedPatchSelection(active, usedDefaults = true)
        }
        requested.forEditedBuilds(scoped.values, editedBuilds)?.let {
            return ResolvedPatchSelection(it, usedDefaults = false)
        }
        // A batch retry can remap the recommended source. Use the request's current bundle IDs.
        val fallback = if (limitDefaultsToRequestedBundles) {
            defaults().filterKeys { uid -> !requested[uid].isNullOrEmpty() }
        } else defaults()
        return ResolvedPatchSelection(fallback, usedDefaults = true)
    }
}

internal data class ResolvedPatchSelection(val selection: PatchSelection, val usedDefaults: Boolean)

// A reset can select a rename patch by default. Only a custom rename owns a deferred picker write.
internal fun PatchSelection.shouldDeferRenameSelection(
    requested: Boolean, usedDefaults: Boolean, scoped: Map<Int, PatchBundleInfo.Scoped>,
): Boolean = requested && !usedDefaults && scoped.values.selectsPackageRename(this)

/** A named target can become universal on this APK. Filter before installer rules, but
 * keep the original alias ambiguity and any explicit version override from the picker. */
internal fun PatchBundleInfo.Scoped.forPreflight(
    allowUniversal: Boolean,
    downloadScope: DownloadPatchScope?,
    checkDownloadedVersion: Boolean = false,
): PatchBundleInfo.Scoped {
    val visible = if (universal.isEmpty() || (allowUniversal && downloadScope?.allowUniversal != false)) this
        else copy(patches = patches.filter { it.compatiblePackages != null }, universal = emptyList())
    if (!checkDownloadedVersion || formFactor == null || incompatible.isEmpty()) return visible
    val rows = visible.forSelection()
    return rows.copy(patches = rows.compatible + rows.universal, incompatible = emptyList())
}

internal fun PatchSelection.missingDownloadOptions(
    bundles: Map<Int, PatchBundleInfo.Scoped>, options: Options,
): List<String> = buildList {
    for ((uid, ids) in this@missingDownloadOptions) {
        val bundle = bundles[uid] ?: continue
        for (id in ids) {
            val patch = bundle.storedPatchIndex[id] ?: continue
            val values = options[uid]?.get(patch.name).orEmpty()
            if (patch.options.orEmpty().any { !it.hasRequiredValue(values) }) add(patch.displayName)
        }
    }
}
