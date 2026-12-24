package app.universal.patch.manager.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.universal.patch.manager.ui.component.design.FilledTonalButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.universal.patch.manager.R
import app.universal.patch.manager.domain.installer.SessionInstaller
import app.universal.patch.manager.ui.component.design.TextButton
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import org.koin.compose.koinInject

/** Shared by patch results, batch installs and tools, even if the user navigated away. */
@Composable
internal fun PendingInstallDialog(installer: SessionInstaller = koinInject()) {
    val registry = installer.confirmations
    val pending by registry.pending.collectAsStateWithLifecycle()
    val first = pending.values.firstOrNull() ?: return
    var selectedId by remember(first) { mutableIntStateOf(first.id) }
    val prompt = pending[selectedId] ?: first
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var visible by remember(first) { mutableStateOf(false) }
    var reopenCount by remember(first) { mutableIntStateOf(0) }
    var offerHelp by remember(first, reopenCount) { mutableStateOf(false) }
    LaunchedEffect(lifecycle, first, reopenCount) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Silence alone cannot distinguish a lost prompt from a slow accepted install.
            delay(10_000L)
            offerHelp = true
            try {
                awaitCancellation()
            } finally {
                offerHelp = false
                visible = false
            }
        }
    }
    if (!offerHelp) return
    if (!visible) {
        Box(Modifier.fillMaxSize().navigationBarsPadding().padding(bottom = 80.dp), Alignment.BottomCenter) {
            FilledTonalButton(onClick = { visible = true }) {
                Text(stringResource(R.string.install_confirmation_help))
            }
        }
        return
    }
    val hide = { visible = false }
    AlertDialog(
        onDismissRequest = hide,
        title = { CenteredDialogTitle(stringResource(R.string.install_confirmation_pending)) },
        text = {
            Column {
                val target = prompt.packageName
                Text(if (target == null) stringResource(R.string.install_confirmation_no_package)
                    else stringResource(R.string.install_confirmation_explanation, target))
                if (pending.size > 1) {
                    val ids = pending.keys.toList()
                    val index = ids.indexOf(prompt.id)
                    TextButton(onClick = { selectedId = ids[(index + 1) % ids.size] }) {
                        Text(stringResource(R.string.install_confirmation_next, index + 1, ids.size))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                visible = false
                reopenCount++
                registry.reopen(prompt)
            }) { Text(stringResource(R.string.install_confirmation_open)) }
        },
        dismissButton = {
            TextButton(onClick = { registry.cancel(prompt) }) { Text(stringResource(R.string.install_confirmation_cancel)) }
            TextButton(onClick = hide) { Text(stringResource(R.string.dismiss)) }
        }
    )
}
