package app.universal.patch.manager.ui.component.patcher

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.universal.patch.manager.R
import app.universal.patch.manager.patcher.logger.PatchRunWarnings

@Composable
internal fun PatchWarningNotice(appName: String, warnings: PatchRunWarnings, reportLog: () -> List<String>) {
    if (warnings.count == 0) return
    var open by rememberSaveable(appName, warnings) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        Text(stringResource(R.string.patch_warning_report_label, warnings.count))
    }
    if (!open) return
    val lines = remember(appName, warnings) { reportLog() }
    val logScroll = rememberLazyListState(initialFirstVisibleItemIndex = lines.lastIndex.coerceAtLeast(0))
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.patch_warning_report_title, appName)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(pluralStringResource(R.plurals.patch_warning_report_count, warnings.count, warnings.count),
                    style = MaterialTheme.typography.titleSmall)
                if (warnings.details.size < warnings.count) {
                    Text(stringResource(R.string.patch_warning_report_limited, warnings.details.size, warnings.count))
                }
                LazyColumn(modifier = Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    itemsIndexed(warnings.details) { index, warning ->
                        Text("${warnings.count - warnings.details.size + index + 1}. $warning", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (lines.isNotEmpty()) {
                    Text(stringResource(R.string.patcher_log_dialog_title), style = MaterialTheme.typography.titleSmall)
                    LazyColumn(state = logScroll, modifier = Modifier.weight(1f, fill = false)) {
                        items(lines.size) { index -> Text(lines[index], style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.close)) } }
    )
}
