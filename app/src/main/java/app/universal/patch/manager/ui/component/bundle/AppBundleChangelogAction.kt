package app.universal.patch.manager.ui.component.bundle

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.universal.patch.manager.R
import app.universal.patch.manager.domain.bundles.AppliedChangelogSource
import app.universal.patch.manager.domain.bundles.changelogPages
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.ui.component.CheckedFilterChip
import app.universal.patch.manager.ui.component.settings.SettingsListItem

@Composable
internal fun AppBundleChangelogAction(
    applied: List<AppliedChangelogSource>,
    repository: PatchBundleRepository,
) {
    val pending by repository.manualUpdateInfo.collectAsStateWithLifecycle()
    val pages = applied.changelogPages(pending.keys)
    if (pages.isEmpty()) return

    var selectedUid by rememberSaveable { mutableStateOf<Int?>(null) }
    SettingsListItem(
        modifier = Modifier.clickable { selectedUid = pages.first().uid },
        headlineContent = stringResource(R.string.app_whats_new),
        supportingContent = pages.joinToString { it.displayTitle }
    )
    if (selectedUid == null) return
    val selected = pages.firstOrNull { it.uid == selectedUid } ?: pages.first()
    BundleChangelogDialog(
        src = selected,
        title = selected.displayTitle,
        forAvailableUpdate = selected.uid in pending,
        sourceSelector = {
            if (pages.size > 1) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    pages.forEach { source ->
                        CheckedFilterChip(
                            selected = source.uid == selected.uid,
                            onClick = { selectedUid = source.uid },
                            label = { Text(source.displayTitle) }
                        )
                    }
                }
            }
        },
        onDismissRequest = { selectedUid = null }
    )
}
