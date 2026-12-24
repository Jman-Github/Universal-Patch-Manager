package app.universal.patch.manager.ui.screen

import app.universal.patch.manager.ui.component.DashboardFabClearance
import app.universal.patch.manager.ui.component.DashboardGrid
import app.universal.patch.manager.ui.component.design.horizontalScrollFade
import app.universal.patch.manager.ui.theme.withClassicCorner
import app.universal.patch.manager.ui.component.design.IconButton
import app.universal.patch.manager.ui.component.design.TextButton
import app.universal.patch.manager.ui.component.CollectionDialog
import app.universal.patch.manager.ui.component.minimalActionButtons
import android.content.pm.PackageInfo
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.SettingsBackupRestore
import androidx.compose.material.icons.outlined.Update
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.universal.patch.manager.data.room.apps.installed.InstallType
import app.universal.patch.manager.data.room.apps.installed.InstalledApp
import app.universal.patch.manager.domain.manager.DashboardListLayout
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.ui.component.AppIcon
import app.universal.patch.manager.ui.component.AppLabel
import app.universal.patch.manager.ui.component.LazyColumnWithScrollbar
import app.universal.patch.manager.ui.component.DASHBOARD_SCROLLBAR_THUMB_LENGTH
import app.universal.patch.manager.ui.component.ShimmerBox
import app.universal.patch.manager.ui.component.haptics.HapticCheckbox
import app.universal.patch.manager.ui.model.InstalledAppAction
import app.universal.patch.manager.ui.model.SavedAppActionKey
import app.universal.patch.manager.ui.viewmodel.InstalledAppsViewModel
import app.universal.patch.manager.ui.viewmodel.InstalledAppsViewModel.AppBundleSummary
import app.universal.patch.manager.util.consumeHorizontalScroll
import app.universal.patch.manager.util.relativeTime
import app.universal.patch.manager.util.savedAppBasePackage
import app.universal.patch.manager.util.supportsRootMount
import app.universal.patch.manager.R
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableCollectionItemScope
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import app.universal.patch.manager.ui.component.CenteredDialogTitle

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun InstalledAppsScreen(
    onAppClick: (InstalledApp) -> Unit,
    onAppAction: (InstalledApp, InstalledAppAction) -> Unit,
    viewModel: InstalledAppsViewModel = koinViewModel(),
    showOrderDialog: Boolean = false,
    onDismissOrderDialog: () -> Unit = {},
    searchQuery: String = ""
) {
    val context = LocalContext.current
    val prefs: PreferencesManager = koinInject()
    val installedApps by viewModel.apps.collectAsStateWithLifecycle(initialValue = null)
    val selectionActive = viewModel.selectedApps.isNotEmpty()
    val savedActionOrderPref by prefs.savedAppActionOrder.getAsState()
    val savedHiddenActionsPref by prefs.savedAppHiddenActions.getAsState()
    val showSavedAppBundleUpdateBadges by prefs.showSavedAppBundleUpdateBadges.getAsState()
    val appsLayout by prefs.appsTabLayout.getAsState()
    val savedActionOrderList = remember(savedActionOrderPref) {
        val parsed = savedActionOrderPref
            .split(',')
            .mapNotNull { SavedAppActionKey.fromStorageId(it.trim()) }
        SavedAppActionKey.ensureComplete(parsed)
    }
    val visibleSavedActionKeys = remember(savedActionOrderList, savedHiddenActionsPref) {
        savedActionOrderList.filterNot { it.storageId in savedHiddenActionsPref }
    }
    val timeTick by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            delay(60_000)
            value = System.currentTimeMillis()
        }
    }
    val normalizedQuery = searchQuery.trim().lowercase()
    val filteredApps = installedApps?.let { apps ->
        if (normalizedQuery.isBlank()) {
            apps
        } else {
            apps.filter { app ->
                val packageName = if (app.installType == InstallType.SAVED) {
                    app.originalPackageName.takeIf { it.isNotBlank() }
                        ?: savedAppBasePackage(app.currentPackageName)
                } else {
                    app.currentPackageName
                }
                val label = viewModel.appLabelMap[app.currentPackageName].orEmpty()
                val searchText = buildString {
                    append(packageName)
                    if (packageName != app.currentPackageName) {
                        append(' ')
                        append(app.currentPackageName)
                    }
                    if (label.isNotBlank()) {
                        append(' ')
                        append(label)
                    }
                }.lowercase()
                searchText.contains(normalizedQuery)
            }
        }
    }

    when {
        installedApps == null -> {
            // Loading skeletons follow the chosen layout, so the tab doesn't jump once apps arrive.
            if (appsLayout == DashboardListLayout.GRID) {
                DashboardGrid {
                    items(6) { InstalledAppCardPlaceholder(appsLayout) }
                }
            } else {
                LazyColumnWithScrollbar(
                    thumbLength = DASHBOARD_SCROLLBAR_THUMB_LENGTH,
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Top,
                    contentPadding = PaddingValues(
                        top = if (appsLayout == DashboardListLayout.COMPACT) 5.dp else 0.dp,
                        bottom = 12.dp
                    )
                ) {
                    items(if (appsLayout == DashboardListLayout.COMPACT) 8 else 4) {
                        InstalledAppCardPlaceholder(appsLayout)
                    }
                }
            }
        }

        installedApps!!.isEmpty() -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.no_patched_apps_found),
                    style = MaterialTheme.typography.titleLarge
                )
            }
        }

        filteredApps.isNullOrEmpty() && normalizedQuery.isNotBlank() -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.app_filter_no_results),
                    style = MaterialTheme.typography.titleLarge
                )
            }
        }

        else -> {
            val appEntry: @Composable (InstalledApp) -> Unit = { installedApp ->
                    val packageName = installedApp.currentPackageName
                    val packageInfo = viewModel.packageInfoMap[packageName]
                    val hasPackageInfo = viewModel.packageInfoMap.containsKey(packageName)
                    val supportsRootMount = installedApp.supportsRootMount(packageInfo?.packageName)
                    val isSaved = installedApp.installType == InstallType.SAVED ||
                        (installedApp.installType == InstallType.MOUNT && !supportsRootMount)
                    val isBundleMetaLoaded = !isSaved || packageName in viewModel.bundleSummaryLoaded
                    val showPlaceholder = !hasPackageInfo || !isBundleMetaLoaded
                    val isMissingInstall = packageName in viewModel.missingPackages
                    val isSelectable = true
                    val isSelected = packageName in viewModel.selectedApps
                    val isInstalledOnDevice = viewModel.installedOnDeviceMap[packageName] == true
                    val hasSavedCopy = viewModel.savedCopyMap[packageName] == true
                    val savedApkAbiLabel = viewModel.savedApkAbiLabelMap[packageName]
                    val isMounted = if (
                        installedApp.installType == InstallType.MOUNT && supportsRootMount
                    ) {
                        viewModel.mountedOnDeviceMap[packageName]
                            ?: (viewModel.installedOnDeviceMap[packageName] == true)
                    } else {
                        false
                    }
                    val bundleSummaries = viewModel.bundleSummaries[packageName].orEmpty()

                    if (showPlaceholder) {
                        InstalledAppCardPlaceholder(appsLayout)
                    } else {
                        InstalledAppCard(
                            layout = appsLayout,
                            installedApp = installedApp,
                            packageInfo = packageInfo,
                            appLabel = viewModel.appLabelMap[packageName],
                            customInstallerLabel = viewModel.customInstallerLabelMap[packageName],
                            isSelected = isSelected,
                            selectionActive = selectionActive,
                            isSelectable = isSelectable,
                            isMissingInstall = isMissingInstall,
                            isInstalledOnDevice = isInstalledOnDevice,
                            hasSavedCopy = hasSavedCopy,
                            savedApkAbiLabel = savedApkAbiLabel,
                            isMounted = isMounted,
                            isPlayStoreInstallerSource =
                                viewModel.playStoreInstallerSourceMap[packageName] == true,
                            supportsRootMount = supportsRootMount,
                            bundleSummaries = bundleSummaries,
                            showBundleUpdateBadges = showSavedAppBundleUpdateBadges,
                            timeTick = timeTick,
                            savedActionKeys = visibleSavedActionKeys,
                            onClick = {
                                when {
                                    selectionActive -> viewModel.toggleSelection(installedApp)
                                    else -> onAppClick(installedApp)
                                }
                            },
                            onLongClick = {
                                viewModel.toggleSelection(installedApp)
                            },
                            onSelectionChange = { checked ->
                                viewModel.setSelection(installedApp, checked)
                            },
                            onAppAction = onAppAction
                        )
                    }
            }
            if (appsLayout == DashboardListLayout.GRID) {
                DashboardGrid {
                    gridItems(
                        filteredApps.orEmpty(),
                        key = { it.currentPackageName }
                    ) { installedApp -> appEntry(installedApp) }
                }
            } else {
                LazyColumnWithScrollbar(
                    thumbLength = DASHBOARD_SCROLLBAR_THUMB_LENGTH,
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Top,
                    // Room for the floating action buttons, so the last card can scroll clear of them.
                    contentPadding = PaddingValues(
                        top = if (appsLayout == DashboardListLayout.COMPACT) 5.dp else 0.dp,
                        bottom = DashboardFabClearance
                    )
                ) {
                    items(
                        filteredApps.orEmpty(),
                        key = { it.currentPackageName }
                    ) { installedApp -> appEntry(installedApp) }
                }
            }
        }
    }

    if (showOrderDialog && installedApps != null) {
        AppsOrderDialog(
            apps = installedApps.orEmpty(),
            appInfoMap = viewModel.packageInfoMap,
            appLabelMap = viewModel.appLabelMap,
            playStoreInstallerSourceMap = viewModel.playStoreInstallerSourceMap,
            onDismissRequest = onDismissOrderDialog,
            onConfirm = { ordered ->
                viewModel.reorderApps(ordered.map { it.currentPackageName })
                onDismissOrderDialog()
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InstalledAppCard(
    layout: DashboardListLayout,
    installedApp: InstalledApp,
    packageInfo: PackageInfo?,
    appLabel: String?,
    customInstallerLabel: String?,
    isSelected: Boolean,
    selectionActive: Boolean,
    isSelectable: Boolean,
    isMissingInstall: Boolean,
    isInstalledOnDevice: Boolean,
    hasSavedCopy: Boolean,
    savedApkAbiLabel: String?,
    isMounted: Boolean,
    isPlayStoreInstallerSource: Boolean,
    supportsRootMount: Boolean,
    bundleSummaries: List<InstalledAppsViewModel.AppBundleSummary>,
    showBundleUpdateBadges: Boolean,
    timeTick: Long,
    savedActionKeys: List<SavedAppActionKey>,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onSelectionChange: (Boolean) -> Unit,
    onAppAction: (InstalledApp, InstalledAppAction) -> Unit
) {
    val context = LocalContext.current
    val isSaved = installedApp.installType == InstallType.SAVED ||
        (installedApp.installType == InstallType.MOUNT && !supportsRootMount)
    val displayInstallType = when {
        isSaved && installedApp.installType == InstallType.MOUNT -> InstallType.SAVED
        installedApp.installType == InstallType.MOUNT && isPlayStoreInstallerSource ->
            InstallType.ROOT_PLAY_STORE
        else -> installedApp.installType
    }
    val displayPackageName = if (isSaved) {
        installedApp.originalPackageName.takeIf { it.isNotBlank() }
            ?: savedAppBasePackage(installedApp.currentPackageName)
    } else {
        installedApp.currentPackageName
    }
    val cardShape = MaterialTheme.shapes.large.withClassicCorner(18.dp)
    val elevation = if (isSelected) 6.dp else 2.dp
    val cardBase = MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp)
    val headerBase = MaterialTheme.colorScheme.surfaceColorAtElevation(4.dp)
    val cardBackground = cardBase
    val headerBackground = headerBase
    val formattedVersion = installedApp.version
        .takeIf { it.isNotBlank() }
        ?.let(::formatVersion)
    val detailLine = listOfNotNull(
        formattedVersion,
        savedApkAbiLabel?.takeIf { hasSavedCopy }
    ).joinToString(" • ")
    val savedAtText = installedApp.createdAt
        .takeIf { it > 0 && (isSaved || hasSavedCopy) }
        ?.let { createdAt ->
            val tick = timeTick
            stringResource(R.string.saved_app_created_at, createdAt.relativeTime(context))
        }

    val patchCount = if (showBundleUpdateBadges) bundleSummaries.count { it.hasAppPatchUpdate } else 0
    val bundleCount = if (showBundleUpdateBadges) {
        bundleSummaries.count { it.hasUpdate && !it.hasAppPatchUpdate }
    } else 0
    val patchChanges = if (patchCount > 0) {
        pluralStringResource(R.plurals.saved_app_patch_changes, patchCount, patchCount)
    } else null
    val bundleUpdates = if (bundleCount > 0) {
        pluralStringResource(R.plurals.saved_app_bundle_update_badge_quantity, bundleCount, bundleCount)
    } else null

    if (layout != DashboardListLayout.CARDS) {
        val summary = InstalledAppSummary(
            packageInfo = packageInfo,
            appLabel = appLabel,
            displayPackageName = displayPackageName,
            version = formattedVersion,
            bundleLine = when (bundleSummaries.size) {
                0 -> null
                1 -> bundleSummaries.first().title
                else -> pluralStringResource(
                    R.plurals.saved_app_patch_bundles_applied_quantity,
                    bundleSummaries.size,
                    bundleSummaries.size
                )
            },
            installTypeLabel = if (displayInstallType == InstallType.CUSTOM) {
                customInstallerLabel ?: stringResource(displayInstallType.stringResource)
            } else {
                stringResource(displayInstallType.stringResource)
            },
            isMissingInstall = isMissingInstall,
            patchChanges = patchChanges,
            bundleUpdates = bundleUpdates
        )
        InstalledAppSummaryEntry(
            layout = layout,
            summary = summary,
            elevation = elevation,
            color = cardBackground,
            isSelected = isSelected,
            selectionActive = selectionActive,
            isSelectable = isSelectable,
            onSelectionChange = onSelectionChange,
            onClick = onClick,
            onLongClick = onLongClick
        )
        return
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(cardShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            ),
        shape = cardShape,
        tonalElevation = elevation,
        color = cardBackground
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(headerBackground)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (selectionActive) {
                    HapticCheckbox(
                        checked = isSelected,
                        onCheckedChange = if (isSelectable) onSelectionChange else null,
                        enabled = isSelectable
                    )
                }
                AppIcon(
                    packageInfo = packageInfo,
                    packageName = displayPackageName,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp)
                )
                val titleScrollState = rememberScrollState()
                AppLabel(
                    packageInfo = packageInfo,
                    labelOverride = appLabel,
                    style = MaterialTheme.typography.titleMedium,
                    defaultText = displayPackageName,
                    modifier = Modifier
                        .weight(1f)
                        .consumeHorizontalScroll(titleScrollState)
                )
                val scrollInstallerLabel = displayInstallType == InstallType.CUSTOM
                AppMetaPill(
                    text = if (displayInstallType == InstallType.CUSTOM) {
                        customInstallerLabel
                            ?: stringResource(displayInstallType.stringResource)
                    } else {
                        stringResource(displayInstallType.stringResource)
                    },
                    modifier = if (scrollInstallerLabel) {
                        Modifier.widthIn(max = if (selectionActive) 112.dp else 160.dp)
                    } else {
                        Modifier
                    },
                    horizontallyScrollable = scrollInstallerLabel
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = displayPackageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (detailLine.isNotBlank()) {
                    Text(
                        text = detailLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (!savedAtText.isNullOrBlank()) {
                    Text(
                        text = savedAtText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (bundleSummaries.isNotEmpty() || isMissingInstall) {
                    val bundleLine = if (bundleSummaries.isEmpty()) {
                        ""
                    } else if (bundleSummaries.size == 1) {
                        val summary = bundleSummaries.first()
                        val versionText = summary.version?.let(::formatVersion)
                        listOfNotNull(summary.title, versionText).joinToString(" • ")
                    } else {
                        pluralStringResource(
                            R.plurals.saved_app_patch_bundles_applied_quantity,
                            bundleSummaries.size,
                            bundleSummaries.size
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = bundleLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        if (isMissingInstall) {
                            StatusChip(
                                text = stringResource(R.string.patches_missing),
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
                if (patchChanges != null) {
                    AppMetaPill(
                        text = patchChanges,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                if (bundleUpdates != null) {
                    Text(
                        text = bundleUpdates,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val hasPatchContext = installedApp.selectionPayload != null || bundleSummaries.isNotEmpty()
                if (hasPatchContext && savedActionKeys.isNotEmpty()) {
                    val actionScrollState = rememberScrollState()
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .horizontalScrollFade(actionScrollState)
                                .widthIn(min = maxWidth)
                                .consumeHorizontalScroll(actionScrollState),
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            savedActionKeys.forEach { key ->
                                when (key) {
                                    SavedAppActionKey.OPEN -> AppActionPill(
                                        text = stringResource(R.string.open_app),
                                        icon = Icons.AutoMirrored.Outlined.OpenInNew,
                                        enabled = isInstalledOnDevice,
                                        onClick = { onAppAction(installedApp, InstalledAppAction.OPEN) }
                                    )
                                    SavedAppActionKey.EXPORT -> AppActionPill(
                                        text = stringResource(R.string.export),
                                        icon = Icons.Outlined.Save,
                                        onClick = { onAppAction(installedApp, InstalledAppAction.EXPORT) }
                                    )
                                    SavedAppActionKey.INSTALL_UPDATE -> {
                                        if (
                                            installedApp.installType == InstallType.MOUNT &&
                                            supportsRootMount
                                        ) {
                                            val mountLabel = if (isMounted) {
                                                stringResource(R.string.root_mount_use_stock)
                                            } else {
                                                stringResource(R.string.mount)
                                            }
                                            AppActionPill(
                                                text = mountLabel,
                                                icon = if (isMounted) {
                                                    Icons.Outlined.Circle
                                                } else {
                                                    Icons.Outlined.SettingsBackupRestore
                                                },
                                                onClick = {
                                                    onAppAction(
                                                        installedApp,
                                                        if (isMounted) {
                                                            InstalledAppAction.UNINSTALL
                                                        } else {
                                                            InstalledAppAction.INSTALL_OR_UPDATE
                                                        }
                                                    )
                                                }
                                            )
                                        } else {
                                            val installLabel = if (isInstalledOnDevice) {
                                                stringResource(R.string.update_saved_app)
                                            } else {
                                                stringResource(R.string.install_saved_app)
                                            }
                                            AppActionPill(
                                                text = installLabel,
                                                icon = Icons.Outlined.InstallMobile,
                                                onClick = { onAppAction(installedApp, InstalledAppAction.INSTALL_OR_UPDATE) },
                                                onLongClick = if (isInstalledOnDevice) {
                                                    { onAppAction(installedApp, InstalledAppAction.UNINSTALL) }
                                                } else null
                                            )
                                        }
                                    }
                                    SavedAppActionKey.REPAIR_ROOT_MOUNT -> {
                                        if (
                                            installedApp.installType == InstallType.MOUNT &&
                                            supportsRootMount
                                        ) {
                                            AppActionPill(
                                                text = stringResource(R.string.root_mount_repair),
                                                icon = Icons.Outlined.SettingsBackupRestore,
                                                onClick = {
                                                    onAppAction(
                                                        installedApp,
                                                        InstalledAppAction.REPAIR_ROOT_MOUNT
                                                    )
                                                }
                                            )
                                        }
                                    }
                                    SavedAppActionKey.EXPORT_ROOT_MOUNT_DIAGNOSTICS -> {
                                        if (
                                            installedApp.installType == InstallType.MOUNT &&
                                            supportsRootMount
                                        ) {
                                            AppActionPill(
                                                text = stringResource(
                                                    R.string.root_mount_export_diagnostics
                                                ),
                                                icon = Icons.Outlined.Save,
                                                onClick = {
                                                    onAppAction(
                                                        installedApp,
                                                        InstalledAppAction.EXPORT_ROOT_MOUNT_DIAGNOSTICS
                                                    )
                                                }
                                            )
                                        }
                                    }
                                    SavedAppActionKey.DELETE -> AppActionPill(
                                        text = stringResource(R.string.delete),
                                        icon = Icons.Outlined.Delete,
                                        onClick = { onAppAction(installedApp, InstalledAppAction.DELETE) }
                                    )
                                    SavedAppActionKey.REPATCH -> AppActionPill(
                                        text = stringResource(R.string.repatch),
                                        icon = Icons.Outlined.Update,
                                        onClick = { onAppAction(installedApp, InstalledAppAction.REPATCH) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** What the compact row and grid tile show for an app. */
private class InstalledAppSummary(
    val packageInfo: PackageInfo?,
    val appLabel: String?,
    val displayPackageName: String,
    val version: String?,
    val bundleLine: String?,
    val installTypeLabel: String,
    val isMissingInstall: Boolean,
    val patchChanges: String?,
    val bundleUpdates: String?
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InstalledAppSummaryEntry(
    layout: DashboardListLayout,
    summary: InstalledAppSummary,
    elevation: androidx.compose.ui.unit.Dp,
    color: Color,
    isSelected: Boolean,
    selectionActive: Boolean,
    isSelectable: Boolean,
    onSelectionChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val status: @Composable () -> Unit = {
        if (summary.isMissingInstall || summary.patchChanges != null || summary.bundleUpdates != null) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (summary.isMissingInstall) {
                    Icon(
                        Icons.Outlined.ErrorOutline,
                        contentDescription = stringResource(R.string.patches_missing),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }
                summary.patchChanges?.let {
                    Icon(
                        Icons.Outlined.Update,
                        contentDescription = it,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                summary.bundleUpdates?.let {
                    Icon(
                        Icons.Outlined.Layers,
                        contentDescription = it,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
    val checkbox: @Composable () -> Unit = {
        HapticCheckbox(
            checked = isSelected,
            onCheckedChange = if (isSelectable) onSelectionChange else null,
            enabled = isSelectable
        )
    }
    if (layout == DashboardListLayout.GRID) {
        val shape = MaterialTheme.shapes.large.withClassicCorner(18.dp)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick),
            shape = shape,
            tonalElevation = elevation,
            color = color
        ) {
            Box {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AppIcon(
                        packageInfo = summary.packageInfo,
                        packageName = summary.displayPackageName,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp)
                    )
                    AppLabel(
                        packageInfo = summary.packageInfo,
                        labelOverride = summary.appLabel,
                        style = MaterialTheme.typography.titleSmall,
                        defaultText = summary.displayPackageName,
                        centered = true,
                        // Two title lines and a version line on every tile keep each grid row even.
                        maxLines = 2,
                        minLines = 2
                    )
                    Text(
                        text = summary.version.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (selectionActive) {
                    // Pulled into the corner so the checkbox square stays off the centered icon
                    // on the narrowest tiles, level with the status icon opposite.
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .offset(x = (-6).dp, y = (-6).dp)
                    ) { checkbox() }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                ) { status() }
            }
        }
        return
    }
    val shape = MaterialTheme.shapes.medium.withClassicCorner(14.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp)
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = shape,
        tonalElevation = elevation,
        color = color
    ) {
        Row(
            modifier = Modifier.padding(
                start = if (selectionActive) 4.dp else 12.dp,
                end = 12.dp,
                top = 10.dp,
                bottom = 10.dp
            ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectionActive) checkbox()
            AppIcon(
                packageInfo = summary.packageInfo,
                packageName = summary.displayPackageName,
                contentDescription = null,
                modifier = Modifier.size(32.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                AppLabel(
                    packageInfo = summary.packageInfo,
                    labelOverride = summary.appLabel,
                    style = MaterialTheme.typography.titleSmall,
                    defaultText = summary.displayPackageName,
                    maxLines = 1
                )
                val detail = listOfNotNull(summary.version, summary.bundleLine).joinToString(" • ")
                if (detail.isNotBlank()) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            status()
            AppMetaPill(
                text = summary.installTypeLabel,
                modifier = Modifier.widthIn(max = 112.dp),
                // Not scrollable: that would capture list and tab swipes starting on the pill.
                // App info shows the full label.
                ellipsize = true
            )
        }
    }
}

@Composable
private fun InstalledAppCardPlaceholder(layout: DashboardListLayout = DashboardListLayout.CARDS) {
    if (layout == DashboardListLayout.GRID) {
        ShimmerBox(
            modifier = Modifier
                .fillMaxWidth()
                .height(144.dp),
            shape = MaterialTheme.shapes.large.withClassicCorner(18.dp)
        )
        return
    }
    if (layout == DashboardListLayout.COMPACT) {
        ShimmerBox(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 3.dp)
                .height(56.dp),
            shape = MaterialTheme.shapes.medium.withClassicCorner(14.dp)
        )
        return
    }
    val cardShape = MaterialTheme.shapes.large.withClassicCorner(16.dp)
    val elevation = 2.dp
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(cardShape),
        shape = cardShape,
        tonalElevation = elevation,
        color = MaterialTheme.colorScheme.surfaceColorAtElevation(elevation)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ShimmerBox(
                modifier = Modifier.size(48.dp),
                shape = MaterialTheme.shapes.medium.withClassicCorner(12.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ShimmerBox(modifier = Modifier.width(180.dp).height(18.dp))
                ShimmerBox(modifier = Modifier.width(140.dp).height(12.dp))
                ShimmerBox(modifier = Modifier.width(120.dp).height(12.dp))
            }
        }
    }
}

private fun formatVersion(raw: String): String =
    if (raw.startsWith("v", ignoreCase = true)) raw else "v$raw"

@Composable
private fun StatusChip(
    text: String,
    containerColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onSecondaryContainer
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor,
        contentColor = contentColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun AppMetaPill(
    text: String,
    modifier: Modifier = Modifier,
    horizontallyScrollable: Boolean = false,
    containerColor: Color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.9f),
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    /** One line cut with an ellipsis, leaving drags to the list and pager. */
    ellipsize: Boolean = false
) {
    val scrollState = rememberScrollState()
    val singleLine = horizontallyScrollable || ellipsize
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        tonalElevation = 0.dp,
        color = containerColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            modifier = Modifier
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .then(
                    if (horizontallyScrollable) {
                        Modifier.consumeHorizontalScroll(scrollState)
                    } else {
                        Modifier
                    }
                ),
            maxLines = if (singleLine) 1 else Int.MAX_VALUE,
            softWrap = !singleLine,
            overflow = when {
                horizontallyScrollable -> TextOverflow.Clip
                ellipsize -> TextOverflow.Ellipsis
                else -> TextOverflow.Visible
            }
        )
    }
}

@Composable
private fun AppActionPill(
    text: String,
    icon: ImageVector,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    val interactionSource = remember { MutableInteractionSource() }
    val background = MaterialTheme.colorScheme.surface.copy(alpha = if (enabled) 0.9f else 0.5f)
    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.6f)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(background)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = text,
                tint = contentColor,
                modifier = Modifier.size(14.dp)
            )
            if (!minimalActionButtons("saved")) Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = contentColor,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun AppsOrderDialog(
    apps: List<InstalledApp>,
    appInfoMap: Map<String, PackageInfo?>,
    appLabelMap: Map<String, String>,
    playStoreInstallerSourceMap: Map<String, Boolean>,
    onDismissRequest: () -> Unit,
    onConfirm: (List<InstalledApp>) -> Unit
) {
    val workingOrder = remember(apps) { apps.toMutableStateList() }
    val lazyListState = rememberLazyListState()
    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        workingOrder.add(to.index, workingOrder.removeAt(from.index))
    }

    CollectionDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            TextButton(onClick = { onConfirm(workingOrder.toList()) }, enabled = workingOrder.isNotEmpty()) {
                Text(text = stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(R.string.cancel))
            }
        },
        title = { CenteredDialogTitle(text = stringResource(R.string.apps_reorder_title)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.apps_reorder_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LazyColumnWithScrollbar(
                    thumbLength = app.universal.patch.manager.ui.component.DASHBOARD_SCROLLBAR_THUMB_LENGTH,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    reserveScrollbarSpace = true,
                    state = lazyListState
                ) {
                    itemsIndexed(workingOrder, key = { _, app -> app.currentPackageName }) { index, app ->
                        val interactionSource = remember { MutableInteractionSource() }
                        ReorderableItem(reorderableState, key = app.currentPackageName) { _ ->
                            AppsOrderRow(
                                index = index,
                                app = app,
                                packageInfo = appInfoMap[app.currentPackageName],
                                appLabel = appLabelMap[app.currentPackageName],
                                isPlayStoreInstallerSource =
                                    playStoreInstallerSourceMap[app.currentPackageName] == true,
                                interactionSource = interactionSource
                            )
                        }
                    }
                }
            }
        }
    )
}

@Composable
private fun ReorderableCollectionItemScope.AppsOrderRow(
    index: Int,
    app: InstalledApp,
    packageInfo: PackageInfo?,
    appLabel: String?,
    isPlayStoreInstallerSource: Boolean,
    interactionSource: MutableInteractionSource
) {
    val displayPackageName = if (app.installType == InstallType.SAVED) {
        app.originalPackageName.takeIf { it.isNotBlank() }
            ?: savedAppBasePackage(app.currentPackageName)
    } else {
        app.currentPackageName
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = (index + 1).toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Column(modifier = Modifier.weight(1f)) {
            AppLabel(
                packageInfo = packageInfo,
                labelOverride = appLabel,
                style = MaterialTheme.typography.bodyLarge,
                defaultText = displayPackageName
            )
            val displayInstallType = if (
                app.installType == InstallType.MOUNT && isPlayStoreInstallerSource
            ) {
                InstallType.ROOT_PLAY_STORE
            } else {
                app.installType
            }
            val installTypeLabel = stringResource(displayInstallType.stringResource)
            Text(
                text = installTypeLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        IconButton(
            onClick = {},
            interactionSource = interactionSource,
            modifier = Modifier.draggableHandle()
        ) {
            Icon(
                imageVector = Icons.Filled.DragHandle,
                contentDescription = stringResource(R.string.drag_handle)
            )
        }
    }
}

