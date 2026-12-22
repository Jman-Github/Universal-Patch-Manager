package app.universal.patch.manager.ui.component.bundle

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.universal.patch.manager.R
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.domain.batch.batchOriginalPackageName
import app.universal.patch.manager.domain.bundles.AppliedChangelogSource
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.bundles.RemotePatchBundle
import app.universal.patch.manager.domain.bundles.bundleEndpointIdentity
import app.universal.patch.manager.domain.bundles.changelogPages
import app.universal.patch.manager.domain.bundles.changelogVersion
import app.universal.patch.manager.domain.repository.AppNameRepository
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.patcher.patch.PatchBundleInfo
import app.universal.patch.manager.patcher.patch.PatchInfo
import app.universal.patch.manager.ui.component.AppliedPatchBundleUi
import app.universal.patch.manager.ui.component.CheckedFilterChip
import app.universal.patch.manager.ui.component.settings.SettingsListItem
import org.koin.compose.koinInject
import java.io.Serializable
import java.security.MessageDigest

// Save only the selection, not the endpoint or evidence from the previous build.
internal class ChangelogSelection(app: InstalledApp, source: RemotePatchBundle) : Serializable {
    val uid = source.uid
    private val install = app.installKey()
    private val origin = source.originDigest()

    private fun InstalledApp.installKey() = listOf(
        currentPackageName, originalPackageName, version, installType.name, createdAt.toString(), repatchSourcePath
    )

    private fun RemotePatchBundle.originDigest() = MessageDigest.getInstance("SHA-256")
        .digest(bundleEndpointIdentity(endpoint).encodeToByteArray())

    fun retained(app: InstalledApp, applied: List<AppliedChangelogSource>?): ChangelogSelection? {
        if (install != app.installKey()) return null
        if (applied == null) return this // The replacement details are still loading.
        val page = applied.singleOrNull { it.source.uid == uid } ?: return null
        return takeIf { origin.contentEquals(page.source.originDigest()) }
    }
}

@Composable
internal fun AppBundleChangelogAction(
    applied: List<AppliedChangelogSource>?,
    bundleSources: List<PatchBundleSource>,
    repository: PatchBundleRepository,
    app: InstalledApp,
    appLabel: String?,
    bundleInfo: Map<Int, PatchBundleInfo.Global>,
    appliedBundles: List<AppliedPatchBundleUi>,
) {
    var selection by rememberSaveable { mutableStateOf<ChangelogSelection?>(null) }
    val retained = remember(selection, app, applied) { selection?.retained(app, applied) }
    if (selection != null && retained == null) SideEffect { selection = null }

    val pending by repository.manualUpdateInfo.collectAsStateWithLifecycle()
    val pages = applied.orEmpty().changelogPages(pending.keys)
    if (pages.isNotEmpty()) SettingsListItem(
        modifier = Modifier.clickable { selection = ChangelogSelection(app, pages.first()) },
        headlineContent = stringResource(R.string.app_whats_new),
        supportingContent = pages.joinToString { it.displayTitle }
    )
    if (retained == null) return
    // Version recovery briefly removes details. Keep the fetch mounted only while
    // the selected install and its live source are unchanged. Never save this page.
    val liveSource = bundleSources.singleOrNull { it.uid == retained.uid } as? RemotePatchBundle
    val revision = remember(liveSource) { liveSource?.changelogRevisionKey() }
    var previous by remember(retained, revision) { mutableStateOf<AppliedChangelogSource?>(null) }
    val page = applied?.first { it.source.uid == retained.uid }
        ?: previous?.copy(source = liveSource ?: return) ?: return
    if (applied != null) SideEffect { previous = page }
    val selected = page.source
    val labels by koinInject<AppNameRepository>().names.collectAsStateWithLifecycle()
    val packageName = batchOriginalPackageName(app)
    val currentPackageName = app.currentPackageName
    val version = app.version
    val versionCode = app.versionCode
    val subject = remember(
        page, bundleInfo, packageName, currentPackageName, version, versionCode, appLabel, labels, appliedBundles
    ) {
        page.updateSubject(
            packageName, currentPackageName, version, versionCode, appLabel, labels, bundleInfo, appliedBundles
        )
    }
    BundleChangelogDialog(
        src = selected,
        subject = subject,
        detailsLoading = applied == null,
        appliedVersion = page.appliedVersion,
        installedBundleVersion = selected.changelogVersion(bundleInfo[selected.uid]?.version),
        title = selected.displayTitle,
        forAvailableUpdate = selected.uid in pending,
        availableUpdateIdentity = pending[selected.uid]?.notificationIdentity,
        sourceSelector = {
            if (pages.size > 1) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    pages.forEach { source ->
                        CheckedFilterChip(
                            selected = source.uid == selected.uid,
                            onClick = { selection = ChangelogSelection(app, source) },
                            label = { Text(source.displayTitle) }
                        )
                    }
                }
            }
        },
        onDismissRequest = { selection = null }
    )
}

internal fun AppliedChangelogSource.changelogPatchNames(
    packageName: String,
    bundleInfo: Map<Int, PatchBundleInfo.Global>,
    appliedBundles: List<AppliedPatchBundleUi>,
    version: String?,
    versionCode: Long?,
): Set<String> = buildSet {
    addAll(recordedLabels.keys)
    val info = bundleInfo[source.uid]
    val scoped = info?.takeIf { it.uid == source.uid }?.forPackage(packageName, version, versionCode)
    // Details can display an incompatible variant when that is all the bundle has.
    // Its title does not identify a patch on this build.
    val compatible = scoped?.compatible.orEmpty().toHashSet()
    fun PatchInfo.supported() = compatiblePackages == null || this in compatible
    val fallbacks = mutableMapOf<String, String>()
    val expectedKeys = recordedLabels.mapTo(mutableSetOf()) { (key, archived) ->
        // Archive labels can come from another build or a reused UID. They are
        // fallbacks for unresolved keys, never aliases for a resolved patch.
        val patch = scoped?.changelogPatch(key)
        if (patch != null && patch.supported()) {
            add(patch.name)
            add(patch.displayName)
        } else {
            archived.singleOrNull()?.let { fallbacks[key] = it }
        }
        patch?.name ?: key
    }

    // Export looks up keys without package scope, so even this bundle can supply
    // another app's title. A reused UID can also point to a different bundle.
    if (fallbacks.isNotEmpty()) {
        for (bundle in bundleInfo.values) {
            for (patch in bundle.patches) {
                val title = patch.displayName.trim()
                fallbacks.remove(patch.name, title)
                for (id in patch.formerMorpheIds) fallbacks.remove(id, title)
                patch.legacyMorpheName?.let { fallbacks.remove(it, title) }
            }
            if (fallbacks.isEmpty()) break
        }
        addAll(fallbacks.values)
    }

    // Installed app details merges applied-only keys into the resolved live row.
    // A displaced or incomplete row at the same numeric slot cannot establish ownership.
    val row = appliedBundles.singleOrNull { it.uid == source.uid && it.rowKey == "bundle:${source.uid}" }
        ?: return@buildSet
    val displayed = row.patchInfos.mapTo(mutableSetOf()) { it.name }
    displayed.addAll(row.fallbackNames)
    if (!displayed.containsAll(expectedKeys) || !row.appliedByKey.keys.containsAll(recordedLabels.keys)) return@buildSet
    if (row.appliedByKey.isEmpty() && recordedLabels.isEmpty()) {
        addAll(displayed)
        for (patch in row.patchInfos) if (patch.supported()) add(patch.displayName)
        return@buildSet
    }
    // Compare selection keys before resolving aliases. A former ID can share a
    // display row with an independently selected current ID.
    for ((raw, patch) in row.appliedByKey) {
        val key = raw.trim()
        if (key in recordedLabels || (patch?.name ?: raw) !in displayed) continue
        add(key)
        if (patch != null && patch.supported()) {
            add(patch.name)
            add(patch.displayName)
        }
    }
}

// Match InstalledAppPatchDetails.appliedPatch: only a unique universal canonical
// name can use the case-insensitive fallback. Aliases must match exactly.
private fun PatchBundleInfo.Scoped.changelogPatch(key: String): PatchInfo? {
    storedPatchIndex[key]?.let { return it }
    if (key in ambiguousMorpheNames) return null
    return forSelection().patches.singleOrNull { it.name.trim().equals(key, ignoreCase = true) }
        ?.takeIf { it.compatiblePackages == null }
}
