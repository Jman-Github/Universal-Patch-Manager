package app.universal.patch.manager.ui.screen

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.universal.patch.manager.R
import app.universal.patch.manager.domain.installer.root.RootDowngradeTarget
import app.universal.patch.manager.ui.component.ConfirmDialog

@Composable
internal fun RootDowngradeDialog(
    target: RootDowngradeTarget,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val fallback = target.fallbackStock != null
    ConfirmDialog(
        title = stringResource(
            if (fallback) R.string.root_mount_downgrade_title else R.string.root_stock_downgrade_title
        ),
        description = if (fallback) {
            target.installed.packageName + "\n\n" + stringResource(R.string.root_mount_downgrade_confirmation)
        } else {
            stringResource(
                R.string.root_stock_downgrade_message,
                target.installed.packageName,
                target.installedVersion,
                target.stockVersion
            )
        },
        icon = Icons.Outlined.Warning,
        confirmLabelRes = R.string.continue_,
        onDismiss = onDismiss,
        onConfirm = onConfirm
    )
}
