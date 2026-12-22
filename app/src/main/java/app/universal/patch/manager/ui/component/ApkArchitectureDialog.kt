package app.universal.patch.manager.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.universal.patch.manager.R
import app.universal.patch.manager.ui.viewmodel.ApkArchitectureCheck

@Composable
internal fun ApkArchitectureDialog(warning: ApkArchitectureCheck.Warning) {
    SafeguardDialog(
        title = R.string.apk_architecture_title,
        body = stringResource(
            R.string.apk_architecture_message,
            warning.apk.joinToString(),
            warning.device.joinToString()
        ),
        onConfirm = { warning.decision.complete(true) },
        confirmText = R.string.continue_,
        onDismiss = { warning.decision.complete(false) }
    )
}
