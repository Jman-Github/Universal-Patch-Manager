package app.universal.patch.manager.ui.screen.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.universal.patch.manager.R
import app.universal.patch.manager.domain.manager.GitLabBundleCredentials
import app.universal.patch.manager.domain.manager.validGitLabToken
import app.universal.patch.manager.network.service.DEFAULT_GITLAB_ORIGIN
import app.universal.patch.manager.network.service.gitLabOrigin
import app.universal.patch.manager.ui.component.settings.ExpressiveSettingsConfigurableItem
import app.universal.patch.manager.util.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.io.IOException

@Composable
internal fun GitLabBundleTokenItem(modifier: Modifier, scope: CoroutineScope) {
    val credentials: GitLabBundleCredentials = koinInject()
    val configuredOrigin by credentials.configuredOrigin.collectAsStateWithLifecycle(initialValue = null)
    var editing by remember { mutableStateOf(false) }
    var updating by remember { mutableStateOf(false) }
    val context = LocalContext.current.applicationContext

    fun updateToken(write: suspend () -> Unit) {
        if (updating) return
        updating = true
        scope.launch {
            try {
                write()
                editing = false
            } catch (_: IOException) {
                context.toast(context.getString(R.string.gitlab_bundle_token_update_failed))
            } finally {
                updating = false
            }
        }
    }

    ExpressiveSettingsConfigurableItem(
        modifier = modifier,
        headlineContent = stringResource(R.string.gitlab_bundle_token),
        supportingContent = configuredOrigin?.let { stringResource(R.string.gitlab_bundle_token_configured, it) }
            ?: stringResource(R.string.gitlab_bundle_token_description),
        secondaryActionLabel = stringResource(R.string.reset),
        onSecondaryAction = { updateToken { credentials.clear() } },
        secondaryActionEnabled = !updating && configuredOrigin != null,
        primaryActionEnabled = !updating,
        primaryActionLabel = stringResource(R.string.edit),
        onPrimaryAction = { editing = true }
    )
    if (!editing) return
    var origin by remember { mutableStateOf(configuredOrigin ?: DEFAULT_GITLAB_ORIGIN) }
    // Never display an existing credential, save it in instance state, or reuse it for a new host.
    var token by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!updating) editing = false },
        title = { Text(stringResource(R.string.gitlab_bundle_token)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.gitlab_bundle_token_help))
                OutlinedTextField(value = origin, onValueChange = { origin = it }, enabled = !updating, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.gitlab_bundle_origin)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(value = token, onValueChange = { token = it }, enabled = !updating, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.gitlab_bundle_token)) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            }
        },
        confirmButton = {
            TextButton(enabled = !updating && gitLabOrigin(origin) != null && validGitLabToken(token), onClick = {
                val host = origin; val secret = token
                updateToken { credentials.set(host, secret) }
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(enabled = !updating, onClick = { editing = false }) { Text(stringResource(R.string.cancel)) } }
    )
}
