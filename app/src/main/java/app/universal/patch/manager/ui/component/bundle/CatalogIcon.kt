package app.universal.patch.manager.ui.component.bundle

import app.universal.patch.manager.ui.component.design.FilledTonalButton
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Source
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.universal.patch.manager.R
import androidx.compose.ui.res.stringResource
import app.universal.patch.manager.network.dto.PackageNode
import app.universal.patch.manager.domain.repository.AppNameRepository
import coil3.compose.AsyncImage
import org.koin.compose.koinInject
import app.universal.patch.manager.ui.component.settings.ExpressiveSettingsCard

/** Coil's shared loader retains successful images in memory and on disk. */
@Composable
fun CatalogIcon(
    iconUrl: String?,
    fallbackUrl: String? = null,
    description: String? = null,
    modifier: Modifier = Modifier.size(40.dp),
    isOfficial: Boolean = false,
    onLoaded: (() -> Unit)? = null,
    onUnavailable: ((Throwable) -> Unit)? = null,
) {
    var model by remember(iconUrl, fallbackUrl) {
        mutableStateOf(iconUrl?.takeIf { it.isNotBlank() } ?: fallbackUrl)
    }
    var imageLoaded by remember(iconUrl, fallbackUrl) { mutableStateOf(false) }
    val shape = CircleShape
    Box(modifier.clip(shape)) {
        Surface(shape = shape, color = if (isOfficial) Color(0xFF1B1B1B) else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxSize()) {
            if (!isOfficial && !imageLoaded) Icon(Icons.Outlined.Source, contentDescription = null, modifier = Modifier.padding(8.dp))
        }
        if (!model.isNullOrBlank()) {
            AsyncImage(model = model, contentDescription = description,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
                onSuccess = { imageLoaded = true; onLoaded?.invoke() },
                onError = { state ->
                    imageLoaded = false
                    model = fallbackUrl?.takeIf { it.isNotBlank() && it != model }
                    if (model == null) onUnavailable?.invoke(state.result.throwable)
                })
        }
    }
}

@Composable
internal fun CatalogAppIcon(
    packageName: String?,
    label: String?,
    iconUrl: String?,
    modifier: Modifier = Modifier.size(40.dp)
) {
    val repository = koinInject<AppNameRepository>()
    var loaded by remember(packageName, iconUrl) { mutableStateOf(false) }
    if (packageName != null) {
        LaunchedEffect(packageName, label, iconUrl, loaded) {
            repository.rememberCatalogApp(packageName, label, iconUrl.takeIf { loaded })
        }
    }
    CatalogIcon(iconUrl, description = label ?: packageName, modifier = modifier,
        onLoaded = { loaded = true }, onUnavailable = { loaded = false })
}

@Composable
fun CatalogAppItem(app: PackageNode, onClick: () -> Unit) {
    ExpressiveSettingsCard(
        modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CatalogAppIcon(app.name, app.appName, app.iconUrl)
                Column(modifier = Modifier.weight(1f)) {
                    Text(app.appName?.takeIf { it.isNotBlank() } ?: app.name.orEmpty(),
                        style = MaterialTheme.typography.titleMedium)
                    Text(app.name.orEmpty(), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            FilledTonalButton(onClick = onClick) {
                Text(stringResource(R.string.catalog_view_bundles))
            }
        }
    }
}
